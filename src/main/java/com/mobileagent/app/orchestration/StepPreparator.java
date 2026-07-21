package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.domain.DomainHandler;

import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Step preparation — injects rewrittenInput into messages for ReactAgent consumption.
 * Core operation: take the current OrchestrationStep, build a user message from
 * its rewrittenInput, and update all observability fields in OverAllState.
 *
 * <h3>Delegated responsibilities</h3>
 * <ul>
 *   <li>{@link PlanParser} — orch_plan JSON parsing into step list</li>
 *   <li>{@link ReplanExecutor} — REPLANNING branch: merge new plan + prepare first step</li>
 *   <li>{@link StepInputEnricher} — L1 context, memory history, prior results, SKILL augmentation</li>
 * </ul>
 *
 * <h3>Retained responsibilities</h3>
 * <ul>
 *   <li>Normal step preparation flow (cancel signal, step boundary, resume context)</li>
 *   <li>Cancel handling (SKILL cancel, L1 cancel processing)</li>
 * </ul>
 */
@Slf4j
@Component
public class StepPreparator {

    // domainServiceRegistry kept for processCancelledL1Intents (L1 ActiveAgentInfo release)
    private final DomainServiceRegistry domainServiceRegistry;
    private final PlanParser planParser;
    /** REPLANNING branch executor — handles plan merge + first step preparation when orchStatus == REPLANNING */
    private final ReplanExecutor replanExecutor;
    /** Input enrichment delegate (L1 context, memory history, prior results, SKILL augmentation) */
    private final StepInputEnricher stepInputEnricher;

    public StepPreparator(DomainServiceRegistry domainServiceRegistry,
                          PlanParser planParser,
                          ReplanExecutor replanExecutor,
                          StepInputEnricher stepInputEnricher) {
        this.domainServiceRegistry = domainServiceRegistry;
        this.planParser = planParser;
        this.replanExecutor = replanExecutor;
        this.stepInputEnricher = stepInputEnricher;
    }

    /**
     * Prepare step input for ReactAgent node.
     * Core operation: inject rewrittenInput as user message into messages.
     * Also update observability fields.
     *
     * <p>On first call, parses orch_plan into STEPS if STEPS is empty.
     *
     * @param state Current OverAllState
     * @return Map of state updates to merge
     */
    public Map<String, Object> prepareStep(OverAllState state) {
        Map<String, Object> updates = new LinkedHashMap<>();

        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
        @SuppressWarnings("unchecked")
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

        // ===== 1. REPLANNING merge: planNode just re-planned — delegated to ReplanExecutor =====
        Map<String, Object> replanUpdates = replanExecutor.handleReplanning(state, stepsRaw);
        if (!replanUpdates.isEmpty()) {
            return replanUpdates;
        }

        // ===== 2. Parse plan into STEPS on first call =====
        if ((stepsRaw == null || stepsRaw.isEmpty()) && state.value("orch_plan").isPresent()) {
            List<OrchestrationStep> parsedSteps = planParser.parsePlanIntoSteps(state);
            if (parsedSteps != null && !parsedSteps.isEmpty()) {
                updates.put(OrchestrationStateKeys.STEPS, parsedSteps);
                stepsRaw = parsedSteps;
                log.info("[StepPreparator] Parsed {} steps from orch_plan", parsedSteps.size());
            } else {
                log.warn("[StepPreparator] orch_plan present but failed to parse steps — aborting");
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
                return updates;
            }
        }

        // ===== 3. Process cancelled L1 intents (deferred from startOrchestration) =====
        // startOrchestration() detected cancel signals and stored cancelled L1 intents in graph state.
        // Process them here: set cancelSignal=true on matching steps (L2GraphTool will cancel the L2 subgraph
        // via _cancelSignal → cancelExecution), release L1 ActiveAgentInfo, then clear the key.
        // Steps stay PENDING (not CANCELLED) so L2GraphTool can execute the cancel flow.
        @SuppressWarnings("unchecked")
        List<Map<String, String>> cancelledL1Raw = (List<Map<String, String>>)
            state.value(OrchestrationStateKeys.CANCELLED_L1_INTENTS).orElse(null);
        if (cancelledL1Raw != null && !cancelledL1Raw.isEmpty()) {
            processCancelledL1Intents(state, cancelledL1Raw, stepsRaw, updates);
            updates.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, List.of()); // clear after processing
            if (!updates.containsKey(OrchestrationStateKeys.STEPS)) {
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
            }
        }

        // ===== 4. Get current step =====
        int currentIndex = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        @SuppressWarnings("unchecked")
        List<Object> stepsRawObj = (List<Object>) stepsRaw;
        OrchestrationStep step = StepFinder.findAtIndex(stepsRawObj, currentIndex).orElse(null);
        if (step == null) {
            log.warn("[StepPreparator.prepareStep] No step at index {}, cannot prepare", currentIndex);
            return Map.of(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
        }

        // ===== 5. Cancel signal handling — cancelSignal 步骤必须走 cancel 执行路径 =====
        // cancelSignal=true 表示用户取消该步骤，需要走专门的 cancel 路径而非 ReactAgent 自由推理。
        // L2 步骤：强制注入调 L2 工具指令 → ReactAgent 调 L2GraphTool → executeCancelStep → GES.cancelGraph()
        // SKILL 步骤：无 L2 子图，直接写 STEP_DISPLAY_CONTENT + 跳过 ReactAgent，推进 conditionCheckNode
        if (step.isCancelSignal()) {
            if (step.getStepType() == StepType.SKILL) {
                return prepareSkillCancelStep(step, state, updates);
            }
            // L2 cancelSignal — 继续走 ReactAgent，但注入强制调 L2 工具的指令（下面 6. 中处理）
            log.info("[StepPreparator] L2 cancelSignal step detected: stepId={}, intent={}, will force L2 tool call",
                step.getStepId(), step.getIntent());
        }

        // ===== 6. Inject rewrittenInput as user message =====
        // ReactAgent expects Message objects in messages, NOT HashMap
        // decomposeByIntent refactor: rewrittenInput is already the complete, enriched input
        // — no LATEST_USER_INPUT append (that was the old classifyInput pattern)
        String rewrittenInput = step.getRewrittenInput();
        if (rewrittenInput == null || rewrittenInput.isEmpty()) {
            rewrittenInput = step.getDescription(); // fallback
        }
        log.debug("[StepPreparator] Step resume debug: stepId={}, intent={}, status={}, l2ThreadId={}, waitingQuestion={}, rewrittenInput='{}'",
            step.getStepId(), step.getIntent(), step.getStatus(), step.getL2ThreadId(), step.getWaitingQuestion(), rewrittenInput);

        // ★ L2 cancelSignal：覆盖 rewrittenInput 为强制调 L2 工具的指令
        // 确保ReactAgent一定会调L2GraphTool → isCancelStep() → executeCancelStep() → GES.cancelGraph()
        if (step.isCancelSignal() && step.getStepType() == StepType.L2) {
            String domainToolName = step.getDomain().toLowerCase() + "_graph";
            rewrittenInput = "⚠️【用户已取消本步骤操作】\n" +
                "你必须立即调用 " + domainToolName + " 工具，传入任意参数（如 input=\"用户取消\"）。\n" +
                "系统会在工具内部检测到取消信号并自动处理，无需你做其他事情。\n" +
                "这是强制要求，不要直接输出文本，必须调用 " + domainToolName + " 工具。";
            log.info("[StepPreparator] L2 cancelSignal: forced L2 tool call instruction for stepId={}, tool={}",
                step.getStepId(), domainToolName);
        }

        // ★ 注入步骤边界指令 — 告诉 ReactAgent 它只是编排计划中的一个节点，完成即停
        // 关键约束：只调用与当前 intent 匹配的工具，不要调其他工具
        // cancelSignal L2 步骤：边界指令已包含在上方强制调工具指令中，跳过
        if (!step.isCancelSignal()) {
            String stepBoundary = String.format(
                "【步骤边界】你是编排计划的第 %d/%d 步（stepId=%s, intent=%s）。\n" +
                "1. 只调用与意图 %s 匹配的工具，不要调用其他工具。\n" +
                "2. 完成本步骤任务后立即输出结果，不要继续追问或执行额外操作。\n" +
                "3. 不要试图完成其他步骤的工作。本步骤完成后系统会自动调度下一步。",
                step.getIndex() + 1, stepsRaw.size(), step.getStepId(), step.getIntent(), step.getIntent());
            rewrittenInput = rewrittenInput + "\n\n" + stepBoundary;
        }

        // Enrich with context from COMPLETED steps of same intent (cross-step context inheritance)
        rewrittenInput = stepInputEnricher.enrichWithCompletedStepContext(stepsRaw, step, rewrittenInput);

        // Enrich with structured summaries from prior completed steps (STEP_RESULTS)
        rewrittenInput = stepInputEnricher.enrichWithPriorStepResults(state, step, rewrittenInput);

        // SKILL 意图 → 直接注入 SKILL.md fullContent 到 prompt（SkillPromptAugment 方案）
        String skillInstruction = stepInputEnricher.buildSkillInstruction(state, step);
        if (skillInstruction != null) {
            rewrittenInput = rewrittenInput + skillInstruction;
        }

        // L1上下文领养 — step执行前，collect该domain的L1上下文，传threadId实现resume
        String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");
        String enrichedInput = stepInputEnricher.enrichWithL1Context(state, sessionId, step.getDomain(), step, rewrittenInput, updates);

        // 7. Resume 上下文注入 — L2 Graph 与 Skill 的架构差异决定了不同的 resume 策略
        //
        // 【L2 Graph resume】有状态：L2 subgraph 有 checkpoint，interrupt 时保存了完整对话状态。
        // resume 时 GES 通过 _latestUserInput 注入用户回答，L2 Graph 内部 node 从 checkpoint 恢复，
        // 自己知道问了什么、用户答了什么。StepPreparator 只需把 rewrittenInput（用户回答）直接传给
        // ReactAgent，ReactAgent 调 L2GraphTool 时把用户回答传给 GES，L2 Graph 正常 resume。
        // 如果对 L2 步骤也注入 waitingQuestion 上下文（如"【你问了…】用户回答: 45"），
        // ReactAgent 会把这个包装后的文本传给 L2GraphTool，导致 L2 拿到错误输入。
        //
        // 【Skill resume】无状态：Skill 跑在 ReactAgent 上，ReactAgent 每次 resume 是新的一轮推理，
        // 没有 checkpoint 保留之前的问答上下文。如果不注入 waitingQuestion，
        // ReactAgent 不知道之前问了什么，会重复提问 → 死循环。
        // 所以 Skill 步骤需要注入"你问了什么 + 用户答了什么"的上下文。
        //
        // 判断依据：step.l2ThreadId != null → L2 步骤（有 subgraph checkpoint），
        //           step.l2ThreadId == null → Skill 步骤（ReactAgent 无状态）。
        boolean resumingFromInterrupt = step.getStatus() == StepStatus.INTERRUPTED;
        boolean isL2Step = step.getStepType() == StepType.L2;
        if (resumingFromInterrupt && !isL2Step) {
            String waitingQuestion = step.getWaitingQuestion();
            if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                // Skill steps use Q&A accumulation format: "Q1 → A1\nQ2 → A2"
                if (enrichedInput.contains(" → ")) {
                    // Multi-round Skill: enrichedInput (rewrittenInput) has accumulated Q&A
                    // Extract the latest answer from the last Q&A entry
                    String latestAnswer = enrichedInput;
                    int lastNewline = enrichedInput.lastIndexOf('\n');
                    if (lastNewline >= 0) {
                        String lastLine = enrichedInput.substring(lastNewline + 1);
                        int arrowIdx = lastLine.indexOf(" → ");
                        if (arrowIdx >= 0) {
                            latestAnswer = lastLine.substring(arrowIdx + 3);
                        }
                    }
                    enrichedInput = "【当前问题: " + waitingQuestion + "】\n用户回答: " + latestAnswer
                        + "\n\n【已收集信息】\n" + enrichedInput;
                    log.info("[StepPreparator] Injected multi-round Q&A context for Skill resume: stepId={}, question={}, entries={}",
                        step.getStepId(), waitingQuestion, enrichedInput.split("\n").length);
                } else {
                    // First round: simple single Q&A pair
                    enrichedInput = "【之前你问了用户: " + waitingQuestion + "】\n用户回答: " + enrichedInput;
                    log.info("[StepPreparator] Injected waitingQuestion context for Skill resume: stepId={}, question={}",
                        step.getStepId(), waitingQuestion);
                }
            }
            enrichedInput = stepInputEnricher.enrichWithMemoryHistory(sessionId, enrichedInput);
        }

        updates.put("messages", List.of(new UserMessage(enrichedInput)));
        // ★ 打印 ReactAgent 收到的完整任务（调试必备）— 全文不截断
        log.info("[StepPreparator] ========== ReactAgent TASK for stepId={} intent={} ==========", step.getStepId(), step.getIntent());
        log.info("[StepPreparator]   agent={}  step {}/{}", step.getDomain().toLowerCase() + "_agent", step.getIndex() + 1, stepsRaw.size());
        log.debug("[StepPreparator]   enrichedInput ({} chars):\n{}", enrichedInput.length(), enrichedInput);
        log.info("[StepPreparator] ========== END TASK ==========");

        // ===== 7. Update observability fields =====
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, step.getIndex());
        updates.put(OrchestrationStateKeys.CURRENT_ACTION, step.describe());
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
        updates.put(OrchestrationStateKeys.AGENT_NAME, step.getDomain().toLowerCase() + "_agent");
        updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");
        updates.put(OrchestrationStateKeys.NEXT_ACTION, describeNextStep(stepsRaw, step));
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());

        // 8. Mark step as RUNNING
        step.setStatus(StepStatus.RUNNING);

        log.info("[StepPreparator.prepareStep] Prepared step {}/{}: domain={} intent={} action={}",
            step.getIndex(), stepsRaw.size(), step.getDomain(), step.getIntent(),
            step.describe());

        return updates;
    }

    // ==================== SKILL Cancel Step ====================

    /**
     * SKILL cancelSignal 步骤处理 — 跳过 ReactAgent 推理，直接推进 conditionCheckNode。
     *
     * <p>SKILL 步骤没有 L2 子图，不需要调 GES.cancelGraph()。
     * 直接写 STEP_DISPLAY_CONTENT = "操作已取消"，标记步骤 RUNNING，
     * 让 conditionCheckNode 检测 cancelSignal → 标记 CANCELLED。
     *
     * <p>跳过 ReactAgent 的好处：
     * <ul>
     *   <li>不浪费 LLM 调用（cancel 不需要推理）</li>
     *   <li>STEP_DISPLAY_CONTENT 不受残留内容污染</li>
     *   <li>不会产生错误的 outputKey 残留（如 transfer_result）</li>
     * </ul>
     */
    private Map<String, Object> prepareSkillCancelStep(OrchestrationStep step, OverAllState state,
                                                         Map<String, Object> updates) {
        log.info("[StepPreparator] SKILL cancelSignal: skipping ReactAgent, writing STEP_DISPLAY_CONTENT directly. stepId={}, intent={}",
            step.getStepId(), step.getIntent());

        // 写入 STEP_DISPLAY_CONTENT — conditionCheckNode 对 CANCELLED 步骤读此字段
        updates.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, "操作已取消");

        // 清理 WAITING 状态
        updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        updates.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");

        // 清理 L2_STEP_THREAD_MAP 中该步骤的 entry（如果有）
        @SuppressWarnings("unchecked")
        Map<String, String> stepThreadMap = (Map<String, String>) state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP)
            .orElse(new LinkedHashMap<>());
        if (stepThreadMap.containsKey(step.getStepId())) {
            Map<String, String> mutable = new LinkedHashMap<>(stepThreadMap);
            mutable.remove(step.getStepId());
            updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, mutable);
            log.info("[StepPreparator] SKILL cancelSignal: removed stepId={} from L2_STEP_THREAD_MAP", step.getStepId());
        }

        // ReactAgent 需要一个 user message，否则 graph 节点会报错
        // 注入一个极简的 cancel 消息，ReactAgent 应该直接输出而不再调工具
        String cancelMessage = "用户已取消该操作。请直接输出\"操作已取消\"，不要调用任何工具。";
        updates.put("messages", List.of(new UserMessage(cancelMessage)));

        // 标记步骤 RUNNING（conditionCheckNode 会检测 cancelSignal → CANCELLED）
        step.setStatus(StepStatus.RUNNING);
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, step.getIndex());
        updates.put(OrchestrationStateKeys.CURRENT_ACTION, step.describe());
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
        updates.put(OrchestrationStateKeys.AGENT_NAME, step.getDomain().toLowerCase() + "_agent");
        updates.put(OrchestrationStateKeys.AGENT_PHASE, "CANCELING");
        updates.put(OrchestrationStateKeys.NEXT_ACTION, describeNextStep(
            (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of()), step));
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
        updates.put(OrchestrationStateKeys.LATEST_USER_INPUT, "用户取消该操作");

        log.info("[StepPreparator] SKILL cancelSignal: stepId={} prepared for cancel (skipped ReactAgent reasoning)",
            step.getStepId());

        return updates;
    }

    // ==================== Cancel L1 Intent Processing ====================

    /**
     * Process cancelled L1 intents — set cancelSignal=true on matching steps + release L1 ActiveAgentInfo.
     *
     * <p>Called once from prepareStep() after plan parsing. Clears CANCELLED_L1_INTENTS from state
     * after processing to ensure idempotency.
     *
     * <p>Design: steps with cancelSignal=true stay PENDING (not CANCELLED), so L2GraphTool
     * can execute the cancel flow: detect cancelSignal → call GES.cancelGraph() →
     * inject _cancelSignal=true into L2 subgraph → subgraph's cancelAwareExtractParams/cancelAwareAsk
     * detects it → routes to cancelExecution → clean termination → GES auto-clears checkpoint.
     *
     * <p>Unified operation: same releaseL1Resources for both cancel and answer scenarios —
     * clear ActiveAgentInfo, preserve L2 checkpoint (GES handles cleanup).
     */
    private void processCancelledL1Intents(OverAllState state, List<Map<String, String>> cancelledL1Raw,
                                            List<?> stepsRaw, Map<String, Object> updates) {
        String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");

        // Collect cancelled intent names and group by domain
        List<String> cancelledIntentNames = new ArrayList<>();
        Map<String, List<String>> domainToCancelledIntents = new LinkedHashMap<>();

        for (Map<String, String> ci : cancelledL1Raw) {
            String intent = ci.get("intent");
            String domain = ci.get("domain");
            String threadId = ci.get("threadId");
            if (intent != null && !intent.isEmpty()) {
                cancelledIntentNames.add(intent);
                domainToCancelledIntents.computeIfAbsent(domain, k -> new ArrayList<>()).add(intent);
            }
        }

        // 1. Set cancelSignal=true on matching steps + set l2ThreadId from cancelled L1 data
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) stepsRaw;
        for (OrchestrationStep step : StepFinder.stream(stepsObj).toList()) {
            if (cancelledIntentNames.contains(step.getIntent())
                    && step.getStatus() != StepStatus.COMPLETED
                    && step.getStatus() != StepStatus.SKIPPED) {
                step.setCancelSignal(true);
                step.setRewrittenInput("用户取消该操作");
                // Set l2ThreadId from cancelled L1 data so L2GraphTool can find the checkpoint to cancel
                for (Map<String, String> ci : cancelledL1Raw) {
                    if (step.getIntent().equals(ci.get("intent")) && ci.get("threadId") != null) {
                        step.setL2ThreadId(ci.get("threadId"));
                        // Also write to L2_STEP_THREAD_MAP
                        @SuppressWarnings("unchecked")
                        Map<String, String> stepThreadMap = (Map<String, String>) updates.getOrDefault(
                            OrchestrationStateKeys.L2_STEP_THREAD_MAP,
                            state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(new LinkedHashMap<>()));
                        if (!(stepThreadMap instanceof LinkedHashMap)) {
                            stepThreadMap = new LinkedHashMap<>(stepThreadMap);
                        }
                        stepThreadMap.put(step.getStepId(), ci.get("threadId"));
                        updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                        break;
                    }
                }
                log.info("[StepPreparator] Set cancelSignal on step: stepId={}, intent={}, l2ThreadId={}",
                    step.getStepId(), step.getIntent(), step.getL2ThreadId());
            }
        }

        // 2. Release L1 ActiveAgentInfo for cancelled intents (clear info, preserve checkpoint)
        for (Map.Entry<String, List<String>> entry : domainToCancelledIntents.entrySet()) {
            String domain = entry.getKey();
            List<String> intents = entry.getValue();
            try {
                DomainHandler handler = domainServiceRegistry.getHandler(domain);
                if (handler != null) {
                    handler.releaseL1Resources(sessionId, intents);
                    log.info("[StepPreparator] Released L1 ActiveAgentInfo for cancelled intents: domain={}, intents={}",
                        domain, intents);
                }
            } catch (Exception e) {
                log.warn("[StepPreparator] Failed to release L1 resources for domain={}: {}", domain, e.getMessage());
            }
        }

        log.info("[StepPreparator] Processed {} cancelled L1 intents (cancelSignal set, ActiveAgentInfo released)",
            cancelledL1Raw.size());
    }

    // ==================== Helpers ====================

    private String describeNextStep(List<?> steps, OrchestrationStep current) {
        int nextIdx = current.getIndex() + 1;
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) steps;
        OrchestrationStep next = StepFinder.findAtIndex(stepsObj, nextIdx).orElse(null);
        if (next != null) {
            return next.describe();
        }
        return "无（最后一步）";
    }
}
