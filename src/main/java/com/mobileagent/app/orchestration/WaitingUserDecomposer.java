package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.orchestration.decompose.DecomposeContext;
import com.mobileagent.app.orchestration.decompose.DecomposeOperationExecutor;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.DecomposeResult;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepThreadMapHelper;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.util.TemplateUtils;
import com.mobileagent.app.util.ChatPromptComposer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.*;

/**
 * Handles WAITING_USER state input via 3-level fallback chain.
 *
 * <p>When a step is interrupted (asking the user a question), user input is processed here:
 * <ol>
 *   <li>decomposeByIntent (LLM ~500ms): LLM decomposes input into operations (ANSWER/INSERT/MERGE/etc.)</li>
 *   <li>replan fallback (LLM ~2-5s): clear plan, re-plan from scratch</li>
 *   <li>terminal fallback (0ms): pass full input as ANSWER to interrupted step</li>
 * </ol>
 *
 * <p>After decompose operations are applied, delegates to {@link GraphRunner} to resume the graph.
 */
@Slf4j
@Component
public class WaitingUserDecomposer {

    private final CompiledGraph orchestrationGraph;
    private final SubGraphRegistry subGraphRegistry;
    private final ChatClient decomposeChatClient;
    private final ObjectMapper objectMapper;
    private final DecomposeOperationExecutor decomposeExecutor;
    private final GraphRunner graphRunner;

    public WaitingUserDecomposer(CompiledGraph orchestrationGraph,
                                  SubGraphRegistry subGraphRegistry,
                                  @Qualifier("decomposeChatClient") ChatClient decomposeChatClient,
                                  ObjectMapper objectMapper,
                                  DecomposeOperationExecutor decomposeExecutor,
                                  GraphRunner graphRunner) {
        this.orchestrationGraph = orchestrationGraph;
        this.subGraphRegistry = subGraphRegistry;
        this.decomposeChatClient = decomposeChatClient;
        this.objectMapper = objectMapper;
        this.decomposeExecutor = decomposeExecutor;
        this.graphRunner = graphRunner;
    }

    /**
     * WAITING_USER entry point — 3-level fallback chain.
     */
    public Flux<StreamChunk> handle(String sessionId, String userInput,
                                     String graphThreadId) {
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            log.warn("[WaitingUserDecomposer] No graphThreadId in WAITING_USER, falling back to startOrchestration");
            return graphRunner.startOrchestration(sessionId, userInput);
        }

        // === Level 1: decomposeByIntent (LLM ~500ms) — main path ===
        DecomposeResult decomposeResult = null;
        try {
            decomposeResult = decomposeByIntent(sessionId, graphThreadId, userInput);
        } catch (Exception e) {
            log.warn("[WaitingUserDecomposer.handle] decomposeByIntent exception: {}", e.getMessage());
        }

        if (decomposeResult != null && !decomposeResult.isNeedsReplan()) {
            log.info("[WaitingUserDecomposer.handle] decomposeByIntent: applying {} operations",
                decomposeResult.getOperations().size());
            try {
                applyDecomposeOperations(graphThreadId, userInput, decomposeResult);
                return graphRunner.resumeGraph(sessionId, graphThreadId, userInput, null);
            } catch (Exception e) {
                log.warn("[WaitingUserDecomposer.handle] applyDecomposeOperations failed: {}, falling to replan",
                    e.getMessage(), e);
            }
        }

        // === Level 2: replan fallback (LLM ~2-5s) ===
        log.info("[WaitingUserDecomposer.handle] ★ REPLAN FALLBACK — decompose failed or needsReplan=true");
        try {
            Map<String, Object> replanData = buildReplanData(graphThreadId, userInput);
            return graphRunner.resumeGraph(sessionId, graphThreadId, userInput, replanData);
        } catch (Exception e) {
            log.warn("[WaitingUserDecomposer.handle] replan failed: {}, falling to terminal fallback",
                e.getMessage());
        }

        // === Level 3: terminal fallback (0ms) — pass full input as ANSWER ===
        log.info("[WaitingUserDecomposer.handle] terminal fallback (pass as ANSWER)");
        Map<String, Object> fallbackData = new LinkedHashMap<>();
        fallbackData.put("messages", List.of(new UserMessage(userInput)));
        fallbackData.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        fallbackData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        return graphRunner.resumeGraph(sessionId, graphThreadId, userInput, fallbackData);
    }

    /**
     * Call LLM to decompose user input into ordered operation list.
     * Uses prompts/orch-answer-split.st template with step list and intent list.
     */
    private DecomposeResult decomposeByIntent(String sessionId, String graphThreadId, String userInput) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot == null || snapshot.state() == null) {
                log.warn("[WaitingUserDecomposer.decomposeByIntent] No graph state for threadId={}", graphThreadId);
                return null;
            }
            OverAllState graphState = snapshot.state();

            List<?> existingSteps = (List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            int currentIdx = (int) graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            String waitingQuestion = (String) graphState.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");

            // Read STEP_RESULTS to provide completed step results for reference resolution
            @SuppressWarnings("unchecked")
            Map<String, Object> stepResults = (Map<String, Object>) graphState
                .value(OrchestrationStateKeys.STEP_RESULTS).orElse(new LinkedHashMap<>());

            StringBuilder stepList = new StringBuilder();
            boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(
                com.mobileagent.app.i18n.TurnContext.locale());
            for (int i = 0; i < existingSteps.size(); i++) {
                Object obj = existingSteps.get(i);
                OrchestrationStep step = StepFinder.cast(obj);
                if (step != null) {
                    stepList.append("- index=").append(i)
                        .append(", stepId=").append(step.getStepId())
                        .append(", intent=").append(step.getIntent())
                        .append(", domain=").append(step.getDomain())
                        .append(", status=").append(step.getStatus())
                        .append(", description=").append(step.getDescription())
                        .append(", rewrittenInput=").append(step.getRewrittenInput());
                    // Append step result for COMPLETED steps — gives LLM actual parameters (receiver, amount, etc.)
                    if (step.getStatus() == StepStatus.COMPLETED) {
                        Object result = stepResults.get(step.getStepId());
                        if (result != null && !result.toString().isEmpty()) {
                            stepList.append(", result=").append(result);
                        }
                    }
                    if (i == currentIdx) {
                        stepList.append(english ? " [current interrupted step]" : " [当前中断步骤]");
                        if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                            stepList.append(", waitingQuestion=").append(waitingQuestion);
                        }
                    }
                    stepList.append("\n");
                }
            }

            log.info("[WaitingUserDecomposer.decomposeByIntent] stepList for LLM:\n{}", stepList);

            String intentList = subGraphRegistry.getIntentListDescription(english);
            String template = com.mobileagent.app.i18n.PromptTemplateResolver.current("prompts/orch-answer-split.st");
            String prompt = template
                .replace("{user_input}", userInput != null ? userInput : "")
                .replace("{step_list}", stepList.toString())
                .replace("{intent_list}", intentList);

            long startMs = System.currentTimeMillis();
            com.mobileagent.app.observability.AgentSpanContext decomposeCtx =
                    com.mobileagent.app.observability.AgentSpanContext.openRouterSpan(
                            "L1", "OrchDecomposer", sessionId, null, userInput);
            String content;
            try {
                content = decomposeChatClient.prompt()
                    .messages(ChatPromptComposer.fromTemplateWithUser(prompt, userInput).getInstructions())
                    .call()
                    .content();
            } finally {
                com.mobileagent.app.observability.AgentSpanContext.finishEnvelope(decomposeCtx, null);
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[WaitingUserDecomposer.decomposeByIntent] LLM call completed in {}ms", elapsedMs);
            log.info("[WaitingUserDecomposer.decomposeByIntent] LLM raw response:\n{}", content);

            if (content == null || content.isBlank()) {
                log.warn("[WaitingUserDecomposer.decomposeByIntent] Empty LLM response");
                return null;
            }

            String json = JsonParseUtils.extractJson(content);
            var rootNode = objectMapper.readTree(json);

            DecomposeResult result = new DecomposeResult();
            if (rootNode.has("needsReplan") && rootNode.get("needsReplan").asBoolean()) {
                result.setNeedsReplan(true);
                log.info("[WaitingUserDecomposer.decomposeByIntent] LLM requested REPLAN");
                return result;
            }

            if (rootNode.has("operations")) {
                for (var opNode : rootNode.get("operations")) {
                    DecomposeOperation op = new DecomposeOperation();
                    op.setType(opNode.has("type") && !opNode.get("type").isNull() ? opNode.get("type").asText() : "");
                    op.setIntent(opNode.has("intent") && !opNode.get("intent").isNull() ? opNode.get("intent").asText() : null);
                    op.setContent(opNode.has("content") && !opNode.get("content").isNull() ? opNode.get("content").asText() : null);
                    op.setCondition(opNode.has("condition") && !opNode.get("condition").isNull() ? opNode.get("condition").asText() : null);
                    op.setDependsOnIntent(opNode.has("dependsOnIntent") && !opNode.get("dependsOnIntent").isNull() ? opNode.get("dependsOnIntent").asText() : null);
                    op.setAnswerIfNotMet(opNode.has("answerIfNotMet") && !opNode.get("answerIfNotMet").isNull() ? opNode.get("answerIfNotMet").asText() : null);
                    op.setOrder(opNode.has("order") && !opNode.get("order").isNull() ? opNode.get("order").asInt() : 1);
                    op.setInsertBefore(!opNode.has("insertBefore") || opNode.get("insertBefore").isNull() || opNode.get("insertBefore").asBoolean(true));
                    result.getOperations().add(op);
                }
            }

            if (result.getOperations().isEmpty()) {
                log.warn("[WaitingUserDecomposer.decomposeByIntent] No operations in LLM response");
                return null;
            }

            log.info("[WaitingUserDecomposer.decomposeByIntent] Parsed {} operations", result.getOperations().size());
            for (DecomposeOperation op : result.getOperations()) {
                log.info("[WaitingUserDecomposer.decomposeByIntent]   op: type={}, intent={}, order={}, insertBefore={}, condition={}, dependsOnIntent={}, content={}",
                    op.getType(), op.getIntent(), op.getOrder(), op.isInsertBefore(), op.getCondition(), op.getDependsOnIntent(),
                    op.getContent() != null && op.getContent().length() > 80 ? op.getContent().substring(0, 80) + "..." : op.getContent());
            }
            return result;
        } catch (Exception e) {
            log.warn("[WaitingUserDecomposer.decomposeByIntent] Failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Apply decompose operations to graph state — delegates to DecomposeOperationExecutor.
     */
    private void applyDecomposeOperations(String graphThreadId, String userInput, DecomposeResult result) throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
        var snapshot = orchestrationGraph.getState(config);
        if (snapshot == null || snapshot.state() == null) {
            throw new IllegalStateException("No graph state for applyDecomposeOperations");
        }
        OverAllState graphState = snapshot.state();

        @SuppressWarnings("unchecked")
        List<Object> stepsMutable = new ArrayList<>((List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(List.of()));
        int currentIdx = (int) graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        String waitingQuestion = (String) graphState.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");

        OrchestrationStep interruptedStep = null;
        if (currentIdx >= 0 && currentIdx < stepsMutable.size()) {
            OrchestrationStep step = StepFinder.findAtIndex(stepsMutable, currentIdx).orElse(null);
            if (step != null) {
                interruptedStep = step;
                if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                    step.setWaitingQuestion(waitingQuestion);
                }
                step.setStatus(StepStatus.INTERRUPTED);
            }
        }

        Map<String, String> existingStepThreadMap = StepThreadMapHelper.get(graphState);

        DecomposeContext context = new DecomposeContext(stepsMutable, currentIdx, interruptedStep,
            waitingQuestion, existingStepThreadMap, userInput);

        List<DecomposeOperation> ops = new ArrayList<>(result.getOperations());
        Map<String, Object> updateData = decomposeExecutor.execute(context, ops);

        orchestrationGraph.updateState(config, updateData, null);
        log.info("[WaitingUserDecomposer.applyDecomposeOperations] Updated graph state: steps={}, hasImmediateAnswer={}, firstInsertIndex={}, currentIdx={}",
            stepsMutable.size(), context.isHasImmediateAnswer(), context.getFirstInsertIndex(), currentIdx);

        log.info("[WaitingUserDecomposer.applyDecomposeOperations] ══════════ FULL PLAN AFTER DECOMPOSE ({} steps) ══════════", stepsMutable.size());
        int insertStart = context.getFirstInsertIndex() >= 0 ? context.getFirstInsertIndex() : Integer.MAX_VALUE;
        StepFinder.stream(stepsMutable).forEach(s -> {
            String origin = s.getStepId().startsWith("s-ins-") ? "INSERT" : "ORIGINAL";
            if (s.getIndex() == currentIdx) origin += " [INTERRUPTED]";
            log.info("[WaitingUserDecomposer.applyDecomposeOperations]   ── Step {} (stepId={}) ── {} ──", s.getIndex(), s.getStepId(), origin);
            log.info("[WaitingUserDecomposer.applyDecomposeOperations]     domain={}  intent={}  status={}  stepType={}",
                s.getDomain(), s.getIntent(), s.getStatus(), s.getStepType());
            log.info("[WaitingUserDecomposer.applyDecomposeOperations]     condition={}  dependsOn={}  insertBefore={}  cancelReason={}",
                s.getCondition(), s.getDependsOnStepIds(), s.isInsertBefore(), s.getCancelReason());
            log.info("[WaitingUserDecomposer.applyDecomposeOperations]     rewrittenInput='{}'", s.getRewrittenInput());
            if (s.getWaitingQuestion() != null && !s.getWaitingQuestion().isEmpty()) {
                log.info("[WaitingUserDecomposer.applyDecomposeOperations]     waitingQuestion='{}'", s.getWaitingQuestion());
            }
            if (s.getL2ThreadId() != null && !s.getL2ThreadId().isEmpty()) {
                log.info("[WaitingUserDecomposer.applyDecomposeOperations]     l2ThreadId='{}'", s.getL2ThreadId());
            }
            if (s.getConditionalAnswer() != null) {
                log.info("[WaitingUserDecomposer.applyDecomposeOperations]     conditionalAnswer: condition='{}' answerIfMet='{}' dependsOnStepId='{}' cancelIfNotMet={}",
                    s.getConditionalAnswer().getCondition(), s.getConditionalAnswer().getAnswerIfMet(),
                    s.getConditionalAnswer().getDependsOnStepId(), s.getConditionalAnswer().isCancelIfNotMet());
            }
        });
        log.info("[WaitingUserDecomposer.applyDecomposeOperations] ══════════ END FULL PLAN ══════════");
    }

    /**
     * Build replan fallback data — clear plan, set REPLANNING status.
     */
    private Map<String, Object> buildReplanData(String graphThreadId, String userInput) {
        String originalRequest = "";
        try {
            RunnableConfig cfg = RunnableConfig.builder().threadId(graphThreadId).build();
            var snap = orchestrationGraph.getState(cfg);
            if (snap != null && snap.state() != null) {
                originalRequest = snap.state().value(OrchestrationStateKeys.ORIGINAL_REQUEST, "");
            }
        } catch (Exception e) {
            log.debug("[WaitingUserDecomposer.buildReplanData] Failed to read ORIGINAL_REQUEST: {}", e.getMessage());
        }

        String replanInput;
        if (originalRequest != null && !originalRequest.isEmpty() && !originalRequest.equals(userInput)) {
            replanInput = "原始请求: " + originalRequest + "\n新请求: " + userInput;
        } else {
            replanInput = userInput;
        }

        Map<String, Object> replanData = new LinkedHashMap<>();
        replanData.put("messages", List.of(new UserMessage(replanInput)));
        replanData.put(OrchestrationStateKeys.LATEST_USER_INPUT, replanInput);
        replanData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        replanData.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, "");
        replanData.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, "");
        replanData.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.REPLANNING.name());
            replanData.put(OrchestrationStateKeys.ORCH_PLAN, "");

        log.info("[WaitingUserDecomposer.buildReplanData] Built replan data: replanInput='{}'", replanInput);
        return replanData;
    }
}
