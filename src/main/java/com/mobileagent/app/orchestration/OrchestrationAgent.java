package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.orchestration.bridge.OrchestrationStateBridge;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.router.domain.DomainRouter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.*;

/**
 * 编排Agent — 多意图编排的入口点
 *
 * <p>实现 {@link DomainHandler}，作为L0域路由的目标之一。
 * 管理编排生命周期的四种状态转换：
 * <ul>
 *   <li>新编排：PLANNING → 调用 StateGraph 生成计划并执行</li>
 *   <li>恢复编排：WAITING_USER → 分类后恢复 StateGraph</li>
 *   <li>挂起编排：SUSPENDED → 用户意图切换，启动新编排</li>
 *   <li>执行中：EXECUTING → 用户输入入队等待</li>
 * </ul>
 *
 * <h3>Phase 2A/2B/2C/2D Enhancement</h3>
 * <ul>
 *   <li>WAITING_USER分支增加输入分类（ANSWER / NEW_INTENT / NEW_INTENT_WITH_CONDITION / CANCEL）</li>
 *   <li>打岔：insertStepAndResume() — 插入新步骤，保持中断步骤状态</li>
 *   <li>条件性回答：设置ConditionalAnswer到被中断步骤</li>
 *   <li>取消：handleCancellation() — 取消当前步骤+询问剩余</li>
 *   <li>AUTO_RESUME：条件性回答评估通过时自动恢复</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationAgent implements DomainHandler {

    private final CompiledGraph orchestrationGraph;
    private final OrchestrationStateService stateService;
    private final OrchestrationRelevance relevance;
    private final OrchestrationStateBridge stateBridge;
    private final Map<String, String> domainToAgentMap;
    private final Map<String, String> agentOutputKeyMap;  // agentName → outputKey
    private final StepResultSinkRegistry sinkRegistry;
    private final OrchestrationProperties orchestrationProperties;
    private final DomainRouter domainRouter;

    public OrchestrationAgent(CompiledGraph orchestrationGraph,
                               OrchestrationStateService stateService,
                               OrchestrationRelevance relevance,
                               OrchestrationStateBridge stateBridge,
                               Map<String, String> domainToAgentMap,
                               OrchestrationProperties orchestrationProperties,
                               StepResultSinkRegistry sinkRegistry,
                               DomainRouter domainRouter) {
        this.orchestrationGraph = orchestrationGraph;
        this.stateService = stateService;
        this.relevance = relevance;
        this.stateBridge = stateBridge;
        this.domainToAgentMap = domainToAgentMap;
        this.sinkRegistry = sinkRegistry;
        this.orchestrationProperties = orchestrationProperties;
        this.domainRouter = domainRouter;

        // Build agentName → outputKey map from orchestration properties
        Map<String, String> outputKeyMap = new LinkedHashMap<>();
        for (OrchestrationProperties.AgentDefinition def : orchestrationProperties.getAgents()) {
            if (def.getOutputKey() != null) {
                outputKeyMap.put(def.getName(), def.getOutputKey());
            }
        }
        this.agentOutputKeyMap = outputKeyMap;
    }

    // ==================== DomainHandler 实现 ====================

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        OrchestrationStateService.OrchestrationState state = stateService.getOrCheckExpired(sessionId);

        // EXECUTING: 当前步骤正在执行，将用户输入入队等待
        if (state != null && state.getStatus() == OrchestrationStatus.EXECUTING) {
            stateService.enqueuePendingInput(sessionId, userInput);
            log.info("[OrchestrationAgent.handle] Session={} EXECUTING, enqueued pending input", sessionId);
            return Flux.just(StreamChunk.chunk("ORCHESTRATION",
                "收到您的消息，当前步骤完成后将处理。"));
        }

        // WAITING_USER: 恢复编排 — 先分类再决定如何恢复
        if (state != null && state.getStatus() == OrchestrationStatus.WAITING_USER) {
            log.info("[OrchestrationAgent.handle] Session={} WAITING_USER, classifying input", sessionId);
            return handleWaitingUser(sessionId, userInput, state);
        }

        // SUSPENDED: 挂起的编排，用户输入是新意图，启动新编排
        if (state != null && state.getStatus() == OrchestrationStatus.SUSPENDED) {
            log.info("[OrchestrationAgent.handle] Session={} SUSPENDED, starting new orchestration", sessionId);
            return startOrchestration(sessionId, userInput);
        }

        // 无状态或已过期：启动新编排
        return startOrchestration(sessionId, userInput);
    }

    @Override
    public String getDomainName() {
        return "编排";
    }

    // ==================== WAITING_USER 分类处理 ====================

    /**
     * WAITING_USER 状态下的处理 — classifyInput后结果写入图状态，由图内路由消费
     *
     * <p>分类结果通过 INPUT_CLASSIFICATION 等状态键传入图，waitUserNode后的条件路由读取并分流：
     * <ul>
     *   <li>ANSWER → executeStepNode → agent（正常恢复）</li>
     *   <li>NEW_INTENT → planNode（打岔，重新规划）</li>
     *   <li>NEW_INTENT_WITH_CONDITION → planNode（打岔 + 条件性回答）</li>
     *   <li>CANCEL → conditionCheckNode（取消当前步骤）</li>
     *   <li>CANCEL_ALL → conditionCheckNode（取消全部）</li>
     * </ul>
     */
    private Flux<StreamChunk> handleWaitingUser(String sessionId, String userInput,
                                                   OrchestrationStateService.OrchestrationState extState) {
        String waitingQuestion = extState.getWaitingQuestion();

        // Classify input
        OrchestrationRelevance.ClassificationResult classification =
            relevance.classifyInput(userInput, waitingQuestion);

        log.info("[OrchestrationAgent.handleWaitingUser] Classification: type={}, newIntent='{}', condition='{}'",
            classification.getType(), classification.getNewIntent(), classification.getCondition());

        String graphThreadId = extState.getGraphThreadId();
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            log.warn("[OrchestrationAgent] No graphThreadId in WAITING_USER, falling back to startOrchestration");
            return startOrchestration(sessionId, userInput);
        }

        // Build resume data — inject classification results + user input into graph state
        Map<String, Object> resumeData = new LinkedHashMap<>();
        resumeData.put("messages", List.of(new UserMessage(userInput)));
        resumeData.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        resumeData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        resumeData.put(OrchestrationStateKeys.INPUT_CLASSIFICATION, classification.getType().name());
        resumeData.put(OrchestrationStateKeys.INPUT_NEW_INTENT,
            classification.getNewIntent() != null ? classification.getNewIntent() : "");
        resumeData.put(OrchestrationStateKeys.INPUT_CONDITION,
            classification.getCondition() != null ? classification.getCondition() : "");
        resumeData.put(OrchestrationStateKeys.INPUT_ANSWER_IF_MET,
            classification.getAnswerIfMet() != null ? classification.getAnswerIfMet() : "");

        // For NEW_INTENT / NEW_INTENT_WITH_CONDITION, set replan signals + ORCH_STATUS=REPLANNING
        if (classification.getType() == OrchestrationRelevance.InputClassification.NEW_INTENT
                || classification.getType() == OrchestrationRelevance.InputClassification.NEW_INTENT_WITH_CONDITION) {
            resumeData.put(OrchestrationStateKeys.ORCH_STATUS, "REPLANNING");
            resumeData.put("orch_plan", ""); // clear plan to force planNode to re-plan

            // L1上下文领养由StepPreparator在step执行时按domain做，这里不需要enrich
            // 但replan时必须把原始请求上下文传给PlannerAgent，否则丢失原始意图（如"给我妈"）
            String newIntentText = classification.getNewIntent() != null ? classification.getNewIntent() : userInput;

            // 读取原始请求，拼入replan输入
            String originalRequest = "";
            try {
                RunnableConfig cfg = RunnableConfig.builder().threadId(graphThreadId).build();
                var snap = orchestrationGraph.getState(cfg);
                if (snap != null && snap.state() != null) {
                    originalRequest = snap.state().value(OrchestrationStateKeys.ORIGINAL_REQUEST, "");
                }
            } catch (Exception e) {
                log.debug("[OrchestrationAgent] Failed to read ORIGINAL_REQUEST for replan: {}", e.getMessage());
            }

            String replanInput;
            if (originalRequest != null && !originalRequest.isEmpty() && !originalRequest.equals(newIntentText)) {
                replanInput = "原始请求: " + originalRequest + "\n新请求: " + newIntentText;
            } else {
                replanInput = newIntentText;
            }

            resumeData.put("messages", List.of(new UserMessage(replanInput)));
            resumeData.put(OrchestrationStateKeys.LATEST_USER_INPUT, replanInput);

            try {
                RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
                var snapshot = orchestrationGraph.getState(config);
                if (snapshot != null && snapshot.state() != null) {
                    OverAllState graphState = snapshot.state();
                    int currentIdx = (int) graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
                    List<?> steps = (List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(List.of());
                    if (currentIdx >= 0 && currentIdx < steps.size() && steps.get(currentIdx) instanceof OrchestrationStep step) {
                        int newLevel = step.getLevel() + 1;
                        resumeData.put(OrchestrationStateKeys.REPLAN_LEVEL, newLevel);
                        resumeData.put(OrchestrationStateKeys.REPLAN_INTERRUPTED_STEP_ID, step.getStepId());
                        // ConditionalAnswer only for NEW_INTENT_WITH_CONDITION
                        if (classification.getType() == OrchestrationRelevance.InputClassification.NEW_INTENT_WITH_CONDITION
                                && classification.getCondition() != null) {
                            ConditionalAnswer ca = new ConditionalAnswer();
                            ca.setCondition(classification.getCondition());
                            ca.setAnswerIfMet(classification.getAnswerIfMet());
                            ca.setCancelIfNotMet(classification.isCancelIfNotMet());
                            resumeData.put(OrchestrationStateKeys.REPLAN_CONDITIONAL_ANSWER, ca);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[OrchestrationAgent.handleWaitingUser] Failed to set replan signals: {}", e.getMessage());
            }
        }

        // Update external state
        extState.setStatus(OrchestrationStatus.EXECUTING);
        extState.setLatestUserInput(userInput);
        stateService.saveState(sessionId, extState);

        RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();

        // Re-register sink for this threadId (was unregistered after previous interrupt completed)
        // Same pattern as startOrchestration() — L2 streaming chunks flow through sink → SSE
        if (sinkRegistry.getSink(graphThreadId) == null) {
            sinkRegistry.register(graphThreadId);
        }

        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(resumeData, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
                log.info("[OrchestrationAgent] Graph stream completed (resume), sink completed for threadId={}", graphThreadId);
            })
            .doOnError(e -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
            });

        return Flux.merge(graphFlux, sinkRegistry.getFlux(graphThreadId))
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, graphThreadId);
                sinkRegistry.unregister(graphThreadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    /**
     * Build ConditionalAnswer from classification result.
     * The dependsOnStepId will be set after the new step is created.
     */
    private ConditionalAnswer buildConditionalAnswer(
            OrchestrationRelevance.ClassificationResult classification,
            OrchestrationStateService.OrchestrationState extState) {
        ConditionalAnswer ca = new ConditionalAnswer();
        ca.setCondition(classification.getCondition());
        ca.setAnswerIfMet(classification.getAnswerIfMet());
        ca.setCancelIfNotMet(classification.isCancelIfNotMet());
        // dependsOnStepId will be set in insertStepAndResume after new stepId is generated
        return ca;
    }

    // ==================== 打岔：插入新步骤 ====================

    /**
     * 插入新步骤并恢复编排图
     *
     * <p>流程：
     * <ol>
     *   <li>保留当前中断步骤状态（INTERRUPTED, waitingQuestion, L2线程）</li>
     *   <li>创建新步骤（level = 当前中断步骤level + 1）</li>
     *   <li>如果有ConditionalAnswer，设置到被中断步骤上</li>
     *   <li>修改编排图状态 → resume</li>
     * </ol>
     */
    private Flux<StreamChunk> insertStepAndResume(String sessionId, String userInput,
                                                    OrchestrationStateService.OrchestrationState extState,
                                                    OrchestrationRelevance.ClassificationResult classification,
                                                    ConditionalAnswer conditionalAnswer) {
        String graphThreadId = extState.getGraphThreadId();
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            log.warn("[OrchestrationAgent] No graphThreadId, falling back to startOrchestration");
            return startOrchestration(sessionId, userInput);
        }

        try {
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot == null || snapshot.state() == null) {
                log.warn("[OrchestrationAgent] Cannot read graph state for insertStep, falling back to resume");
                return resumeOrchestrationAfterInterrupt(sessionId, userInput, extState);
            }
            OverAllState graphState = snapshot.state();

            // 1. Get current steps
            @SuppressWarnings("unchecked")
            List<Object> stepsMutable = new ArrayList<>((List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(List.of()));

            // 2. Find current INTERRUPTED step
            int currentIdx = (int) graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            OrchestrationStep interruptedStep = null;
            if (currentIdx >= 0 && currentIdx < stepsMutable.size()) {
                Object obj = stepsMutable.get(currentIdx);
                if (obj instanceof OrchestrationStep step) {
                    interruptedStep = step;
                    // Save waitingQuestion to the step itself
                    String wq = (String) graphState.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");
                    if (wq != null && !wq.isEmpty()) {
                        step.setWaitingQuestion(wq);
                    }
                    step.setStatus(StepStatus.INTERRUPTED);
                    log.info("[OrchestrationAgent.insertStepAndResume] Preserved INTERRUPTED step: stepId={}, waitingQuestion={}",
                        step.getStepId(), step.getWaitingQuestion());
                }
            }

            // 3. Re-plan the interruption via planNode — PlannerAgent decides how many steps
            //    the interruption intent produces (could be 1 or multiple).
            //    Set a replan signal so START routing goes to planNode instead of executeStepNode.
            int newLevel = (interruptedStep != null) ? interruptedStep.getLevel() + 1 : 2;

            // 4. Set ConditionalAnswer on the interrupted step (if present)
            //    newStepId will be assigned after planNode produces the steps
            if (conditionalAnswer != null && interruptedStep != null) {
                // dependsOnStepId will be set in StepPreparator when it merges planned steps
                interruptedStep.setConditionalAnswer(conditionalAnswer);
                log.info("[OrchestrationAgent.insertStepAndResume] Set ConditionalAnswer on stepId={}: condition={}, answerIfMet={}",
                    interruptedStep.getStepId(), conditionalAnswer.getCondition(), conditionalAnswer.getAnswerIfMet());
            }

            // 5. Update graph state — clear orch_plan so planNode re-plans, set replan signal
            Map<String, Object> updateData = new LinkedHashMap<>();
            updateData.put(OrchestrationStateKeys.STEPS, stepsMutable); // keep INTERRUPTED steps
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, currentIdx); // stay on interrupted step index
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.ORCH_STATUS, "REPLANNING");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, classification.getNewIntent());
            updateData.put("messages", List.of(new UserMessage(classification.getNewIntent()))); // planNode reads messages
            updateData.put("orch_plan", ""); // clear plan to force planNode to re-plan
            updateData.put(OrchestrationStateKeys.REPLAN_LEVEL, newLevel);
            updateData.put(OrchestrationStateKeys.REPLAN_INTERRUPTED_STEP_ID, interruptedStep != null ? interruptedStep.getStepId() : "");
            updateData.put(OrchestrationStateKeys.REPLAN_CONDITIONAL_ANSWER, conditionalAnswer);

            orchestrationGraph.updateState(config, updateData, null);
            log.info("[OrchestrationAgent.insertStepAndResume] Set REPLANNING signal: newLevel={}, interruptedStepId={}, newIntent={}",
                newLevel, interruptedStep != null ? interruptedStep.getStepId() : "null", classification.getNewIntent());

            // 6. Update external state
            extState.setStatus(OrchestrationStatus.EXECUTING);
            extState.setLatestUserInput(classification.getNewIntent());
            stateService.saveState(sessionId, extState);

            // 7. Re-register sink (was unregistered after previous interrupt)
            if (sinkRegistry.getSink(graphThreadId) == null) {
                sinkRegistry.register(graphThreadId);
            }

            // 8. Resume graph — same sink-bridge pattern as startOrchestration/handleWaitingUser
            Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream((Map<String, Object>) null, config)
                .mapNotNull(response -> handleGraphResponse(response, sessionId))
                .doOnComplete(() -> {
                    Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                    if (sink != null) sink.tryEmitComplete();
                    log.info("[OrchestrationAgent] Graph stream completed (insertStep), sink completed for threadId={}", graphThreadId);
                })
                .doOnError(e -> {
                    Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                    if (sink != null) sink.tryEmitComplete();
                });

            return Flux.merge(graphFlux, sinkRegistry.getFlux(graphThreadId))
                .concatWith(Flux.defer(() -> {
                    StreamChunk finalChunk = extractFinalResult(sessionId, graphThreadId);
                    sinkRegistry.unregister(graphThreadId);
                    return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
                }));

        } catch (Exception e) {
            log.error("[OrchestrationAgent.insertStepAndResume] Failed, falling back to resume: {}", e.getMessage(), e);
            return resumeOrchestrationAfterInterrupt(sessionId, userInput, extState);
        }
    }

    /**
     * Generate a unique stepId for dynamically inserted steps.
     * Format: "s-ins-" + hex suffix
     */
    private String generateInsertedStepId() {
        return "s-ins-" + Integer.toHexString((int)(System.nanoTime() & 0xFFFFFF));
    }

    // ==================== 取消处理 ====================

    /**
     * 处理取消意图
     *
     * @param cancelAll true=取消所有步骤, false=取消当前步骤并询问剩余
     */
    private Flux<StreamChunk> handleCancellation(String sessionId,
                                                   OrchestrationStateService.OrchestrationState extState,
                                                   boolean cancelAll) {
        String graphThreadId = extState.getGraphThreadId();
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            return Flux.just(StreamChunk.complete("ORCHESTRATION", "已取消。"));
        }

        try {
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot == null || snapshot.state() == null) {
                return Flux.just(StreamChunk.complete("ORCHESTRATION", "已取消。"));
            }
            OverAllState graphState = snapshot.state();

            @SuppressWarnings("unchecked")
            List<Object> stepsMutable = new ArrayList<>((List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(List.of()));

            int currentIdx = (int) graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            int cancelledCount = 0;
            int remainingCount = 0;
            List<String> remainingDescriptions = new ArrayList<>();

            for (int i = 0; i < stepsMutable.size(); i++) {
                Object obj = stepsMutable.get(i);
                if (!(obj instanceof OrchestrationStep step)) continue;

                if (cancelAll) {
                    // Cancel all non-completed steps
                    if (step.getStatus() != StepStatus.COMPLETED && step.getStatus() != StepStatus.SKIPPED) {
                        step.setStatus(StepStatus.CANCELLED);
                        step.setCancelReason("用户主动取消");
                        cancelledCount++;
                    }
                } else if (i == currentIdx) {
                    // Cancel only the current step
                    step.setStatus(StepStatus.CANCELLED);
                    step.setCancelReason("用户主动取消");
                    cancelledCount++;
                } else if (step.getStatus() == StepStatus.PENDING || step.getStatus() == StepStatus.INTERRUPTED) {
                    remainingCount++;
                    remainingDescriptions.add(step.getDescription());
                }
            }

            if (cancelAll || remainingCount == 0) {
                // All cancelled → update state and return DONE
                Map<String, Object> updateData = new LinkedHashMap<>();
                updateData.put(OrchestrationStateKeys.STEPS, stepsMutable);
                updateData.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
                updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
                orchestrationGraph.updateState(config, updateData, null);

                extState.setStatus(OrchestrationStatus.DONE);
                stateService.saveState(sessionId, extState);

                String msg = cancelAll ? "已取消所有任务。" : "已取消当前任务，没有其他待执行任务。";
                return Flux.just(StreamChunk.complete("ORCHESTRATION", msg));
            } else {
                // Cancel current, ask about remaining
                Map<String, Object> updateData = new LinkedHashMap<>();
                updateData.put(OrchestrationStateKeys.STEPS, stepsMutable);
                updateData.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
                updateData.put(OrchestrationStateKeys.WAITING_QUESTION,
                    "还有" + remainingCount + "个任务未完成（" + String.join("、", remainingDescriptions) + "），是否也要取消？");
                orchestrationGraph.updateState(config, updateData, null);

                extState.setStatus(OrchestrationStatus.WAITING_USER);
                extState.setWaitingQuestion("还有" + remainingCount + "个任务未完成，是否也要取消？");
                stateService.saveState(sessionId, extState);

                return Flux.just(StreamChunk.interrupted("ORCHESTRATION",
                    "好的，已取消当前步骤。还有" + remainingCount + "个任务（" + String.join("、", remainingDescriptions) + "）未完成，是否也要取消？"));
            }
        } catch (Exception e) {
            log.error("[OrchestrationAgent.handleCancellation] Failed: {}", e.getMessage(), e);
            return Flux.just(StreamChunk.complete("ORCHESTRATION", "已取消。"));
        }
    }

    // ==================== 编排生命周期 ====================

    /**
     * 恢复中断的编排 — 用同一个 graphThreadId resume，图从 waitUserNode 继续
     */
    private Flux<StreamChunk> resumeOrchestrationAfterInterrupt(String sessionId, String userInput,
                                                                   OrchestrationStateService.OrchestrationState extState) {
        log.info("[OrchestrationAgent.resumeOrchestrationAfterInterrupt] Session={}, userInput={}", sessionId, userInput);

        String graphThreadId = extState.getGraphThreadId();
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            log.warn("[OrchestrationAgent] No graphThreadId saved, falling back to startOrchestration");
            return startOrchestration(sessionId, userInput);
        }

        // 构建恢复数据 — 用户回答作为新 message 注入
        Map<String, Object> resumeData = new LinkedHashMap<>();
        resumeData.put("messages", List.of(new UserMessage(userInput)));
        resumeData.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        // 清除 WAITING_QUESTION（已处理）
        resumeData.put(OrchestrationStateKeys.WAITING_QUESTION, "");

        // 更新外部状态
        extState.setStatus(OrchestrationStatus.EXECUTING);
        extState.setLatestUserInput(userInput);
        stateService.saveState(sessionId, extState);

        RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();

        // Ensure sink is registered for this threadId (may already exist from startOrchestration)
        if (sinkRegistry.getSink(graphThreadId) == null) {
            sinkRegistry.register(graphThreadId);
        }

        // Main graph stream — when it completes, also complete the sink to unblock merge
        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(resumeData, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
                log.info("[OrchestrationAgent] Graph stream completed (resume), sink completed for threadId={}", graphThreadId);
            })
            .doOnError(e -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
            });

        return Flux.merge(graphFlux, sinkRegistry.getFlux(graphThreadId))
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, graphThreadId);
                sinkRegistry.unregister(graphThreadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    /**
     * 启动新编排 — 创建状态、构建输入、调用 StateGraph
     *
     * <p>L1上下文领养流程（adopt-l1-context=true时）：
     * <ol>
     *   <li>scan: 遍历 DomainServiceRegistry → handler.collectL1Context()</li>
     *   <li>classify: 用 DomainRouter.findDomainsInInput() 判定继承/不继承</li>
     *   <li>enrich: 继承的上下文拼入 PlannerAgent 的 ORIGINAL_REQUEST</li>
     *   <li>release: 只释放继承的L1资源，不继承的保留（用户可resume）</li>
     * </ol>
     */
    private Flux<StreamChunk> startOrchestration(String sessionId, String userInput) {
        log.info("[OrchestrationAgent.startOrchestration] Session={}, input={}", sessionId, userInput);

        // === L1 Context Adoption: now handled by StepPreparator per-step ===
        // StepPreparator collects L1 context for each step's domain, enriches rewrittenInput,
        // and releases L1 resources — no need for OrchestrationAgent-level adoption.

        // 创建外部状态视图
        OrchestrationStateService.OrchestrationState state = new OrchestrationStateService.OrchestrationState();
        state.setStatus(OrchestrationStatus.PLANNING);
        state.setOriginalRequest(userInput);          // 原始请求（用于展示）
        state.setLatestUserInput(userInput);
        stateService.saveState(sessionId, state);

        // 构建 StateGraph 输入 — userInput 给 PlannerAgent（只做初步规划，改写由StepPreparator领养时做）
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("messages", List.of(new UserMessage(userInput)));
        inputs.put(OrchestrationStateKeys.ORIGINAL_REQUEST, userInput);
        inputs.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        inputs.put(OrchestrationStateKeys.ORCH_STATUS, "PLANNING");
        inputs.put(OrchestrationStateKeys.SESSION_ID, sessionId);

        // 每次新编排用唯一 threadId
        String threadId = sessionId + "-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("[OrchestrationAgent.startOrchestration] Using fresh threadId={}", threadId);

        state.setGraphThreadId(threadId);
        stateService.saveState(sessionId, state);

        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        // Register sink for L2 streaming chunks
        Sinks.Many<StreamChunk> sink = sinkRegistry.register(threadId);

        // Main graph stream — when it completes, also complete the sink to unblock mergeWith
        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(inputs, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                sink.tryEmitComplete();
                log.info("[OrchestrationAgent] Graph stream completed, sink completed for threadId={}", threadId);
            })
            .doOnError(e -> {
                sink.tryEmitComplete();
            });

        return Flux.merge(graphFlux, sinkRegistry.getFlux(threadId))
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, threadId);
                sinkRegistry.unregister(threadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    // ==================== GraphResponse 处理 ====================

    private StreamChunk handleGraphResponse(GraphResponse<NodeOutput> response, String sessionId) {
        try {
            // Only sync state on node completions — do NOT produce artificial CHUNK events.
            // Real CHUNK output comes exclusively from L2 subgraph streaming via sink bridging.
            // Non-streamable L2 results appear in the final COMPLETE summary.
            Object rawValue = null;
            if (response.getOutput() != null && !response.getOutput().isCompletedExceptionally()) {
                rawValue = response.getOutput().join();
            } else if (response.resultValue().isPresent()) {
                rawValue = response.resultValue().get();
            }

            if (rawValue instanceof NodeOutput nodeOutput && !nodeOutput.isEND()) {
                syncState(sessionId);
                log.info("[OrchestrationAgent] Graph node completed: {}", nodeOutput.node());
            }
            return null;
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.handleGraphResponse] Error", e);
            return null;
        }
    }

    /**
     * Extract the just-completed step's result from graph state.
     * Called when conditionCheckNode completes — at this point, the current step's
     * result is available in the graph state (e.g. transfer_result, wealth_result).
     */
    private String extractCompletedStepResult(String sessionId) {
        try {
            OrchestrationStateService.OrchestrationState extState =
                stateService.getOrCheckExpired(sessionId);
            if (extState == null || extState.getGraphThreadId() == null) return null;

            RunnableConfig config = RunnableConfig.builder().threadId(extState.getGraphThreadId()).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot == null || snapshot.state() == null) return null;
            OverAllState state = snapshot.state();

            // Find the current step and its domain
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(-1);
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            if (steps == null || currentIdx < 0 || currentIdx >= steps.size()) return null;

            Object stepObj = steps.get(currentIdx);
            if (!(stepObj instanceof OrchestrationStep step)) return null;

            // Only emit result for COMPLETED steps (not INTERRUPTED)
            if (step.getStatus() != StepStatus.COMPLETED) return null;

            // Find the outputKey for this step's domain agent
            String agentName = domainToAgentMap.get(step.getDomain());
            if (agentName == null) return null;

            String outputKey = agentOutputKeyMap.get(agentName);
            if (outputKey == null) return null;

            String resultText = extractTextFromState(state, outputKey);
            if (resultText != null && !resultText.isEmpty()) {
                log.info("[OrchestrationAgent] Emitting step result chunk: stepId={}, domain={}, outputKey={}",
                    step.getStepId(), step.getDomain(), outputKey);
                return resultText;
            }
            return null;
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.extractCompletedStepResult] Error: {}", e.getMessage());
            return null;
        }
    }

    /** 对用户关心的节点产出进度提示，内部节点返回null（不产出chunk） */
    private static String describeNodeProgress(String nodeName) {
        if (nodeName == null) return null;
        return switch (nodeName) {
            case "planNode" -> "正在制定执行计划...";
            case "summarizeNode" -> "正在生成汇总报告...";
            default -> null;
        };
    }

    /**
     * Flux 完成后提取最终结果 — 优先检测 INTERRUPTED + 方案③上下文
     */
    private StreamChunk extractFinalResult(String sessionId, String threadId) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) {
                    // 优先检查 L2 子图 interrupt → 返回问题给用户
                    String waitingQuestion = extractTextFromState(state, OrchestrationStateKeys.WAITING_QUESTION);
                    if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                        log.info("[OrchestrationAgent] L2 interrupt: question={}", waitingQuestion);

                        // Phase 2A: Also save waitingQuestion to the INTERRUPTED step
                        saveWaitingQuestionToStep(state);

                        stateBridge.syncFromGraph(sessionId, state);

                        // Use step's domain as INTERRUPTED intent — same as L0/L1/L2 pattern
                        // No context prefix — step results already surfaced via COMPLETE chunks
                        // from L2GraphTool sink bridge; repeating them would duplicate content
                        String interruptIntent = extractStepDomain(state);
                        return StreamChunk.interrupted(interruptIntent, waitingQuestion);
                    }

                    // 正常完成
                    String content = extractTextFromState(state, "orch_outputContent");
                    log.info("[OrchestrationAgent] ====== extractFinalResult STATE DUMP ======");
                    log.info("[OrchestrationAgent] Final state keys: {}", state.data().keySet());
                    for (String key : state.data().keySet()) {
                        Object val = state.value(key).orElse(null);
                        String valStr = val != null ? val.toString() : "null";
                        if (valStr.length() > 500) valStr = valStr.substring(0, 500) + "...";
                        log.info("[OrchestrationAgent]   {} = {}", key, valStr);
                    }
                    log.info("[OrchestrationAgent] Final orch_outputContent: '{}'", content);
                    log.info("[OrchestrationAgent] orch_outputContent isNull={}, isEmpty={}",
                        content == null, content == null || content.isEmpty());
                    log.info("[OrchestrationAgent] ====== END STATE DUMP ======");

                    // Cleanup — all wrapped in try-catch, must never prevent returning content
                    try {
                        stateBridge.syncFromGraph(sessionId, state);
                    } catch (Exception syncEx) {
                        log.warn("[OrchestrationAgent] Failed to sync state for session={}: {}", sessionId, syncEx.getMessage());
                    }

                    // 编排DONE → 清空lastDomain，让L0路由恢复，保留的L1 agent可resume
                    try {
                        domainRouter.clearLastDomain(sessionId);
                        log.info("[OrchestrationAgent] Orchestration DONE, cleared lastDomain for session={}", sessionId);
                    } catch (Exception clearEx) {
                        log.warn("[OrchestrationAgent] Failed to clear lastDomain for session={}: {}", sessionId, clearEx.getMessage());
                    }

                    log.info("[OrchestrationAgent] Returning COMPLETE: contentLen={}", content != null ? content.length() : 0);
                    return StreamChunk.complete("ORCHESTRATION", content);
                }
            }
        } catch (Exception e) {
            log.error("[OrchestrationAgent.extractFinalResult] Error reading final state", e);
        }
        return StreamChunk.complete("ORCHESTRATION", "");
    }

    /**
     * Phase 2A: Save waitingQuestion to the current INTERRUPTED step.
     * This ensures the question is preserved when we come back to this step later.
     */
    private void saveWaitingQuestionToStep(OverAllState state) {
        try {
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");

            if (steps != null && currentIdx >= 0 && currentIdx < steps.size()) {
                Object obj = steps.get(currentIdx);
                if (obj instanceof OrchestrationStep step && waitingQuestion != null && !waitingQuestion.isEmpty()) {
                    step.setWaitingQuestion(waitingQuestion);
                    log.info("[OrchestrationAgent] Saved waitingQuestion='{}' to step stepId={}",
                        waitingQuestion, step.getStepId());
                }
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.saveWaitingQuestionToStep] Error: {}", e.getMessage());
        }
    }

    /**
     * Phase 2A: Build context prefix from recently completed steps (方案③).
     * E.g. "本月收入8,500元。"
     */
    private String buildContextPrefix(OverAllState state) {
        try {
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            if (steps == null) return "";

            // Find the most recently completed step with a result
            for (int i = steps.size() - 1; i >= 0; i--) {
                Object obj = steps.get(i);
                if (!(obj instanceof OrchestrationStep step)) continue;
                if (step.getStatus() == StepStatus.COMPLETED && step.getRewrittenInput() != null) {
                    // Check for a result in stepResults
                    String resultKey = step.getDomain().toLowerCase() + "_result";
                    Object result = state.value(resultKey).orElse(null);
                    if (result != null) {
                        String resultText = (result instanceof org.springframework.ai.chat.messages.Message msg)
                            ? msg.getText() : result.toString();
                        if (resultText != null && !resultText.isEmpty()) {
                            // Truncate to reasonable length
                            if (resultText.length() > 100) {
                                resultText = resultText.substring(0, 100) + "...";
                            }
                            return resultText + "。";
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.buildContextPrefix] Error: {}", e.getMessage());
        }
        return "";
    }

    private String describeCurrentStep(OverAllState state) {
        try {
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            if (steps != null && currentIdx >= 0 && currentIdx < steps.size()) {
                Object obj = steps.get(currentIdx);
                if (obj instanceof OrchestrationStep step) {
                    return step.getDescription() != null ? step.getDescription() : step.getIntent();
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return "当前操作";
    }

    /** Extract current step's domain for INTERRUPTED intent — matches L0/L1/L2 pattern */
    private String extractStepDomain(OverAllState state) {
        try {
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            if (steps != null && currentIdx >= 0 && currentIdx < steps.size()) {
                Object obj = steps.get(currentIdx);
                if (obj instanceof OrchestrationStep step) {
                    String domain = step.getDomain();
                    return (domain != null && !domain.isEmpty()) ? domain : "ORCHESTRATION";
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return "ORCHESTRATION";
    }

    private String extractTextFromState(OverAllState state, String key) {
        Object val = state.value(key).orElse(null);
        if (val == null) return "";
        if (val instanceof org.springframework.ai.chat.messages.Message msg) return msg.getText();
        return val.toString();
    }

    private void syncState(String sessionId) {
        try {
            OrchestrationStateService.OrchestrationState extState = stateService.get(sessionId);
            String graphThreadId = (extState != null) ? extState.getGraphThreadId() : null;
            if (graphThreadId == null || graphThreadId.isEmpty()) return;
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) stateBridge.syncFromGraph(sessionId, state);
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.syncState] Error", e);
        }
    }

}
