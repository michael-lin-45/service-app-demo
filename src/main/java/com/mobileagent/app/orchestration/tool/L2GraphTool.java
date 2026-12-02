package com.mobileagent.app.orchestration.tool;

import com.mobileagent.app.banking.BalanceAccountSelector;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.data.WorkflowStatus;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.execution.MissingCheckpointException;
import com.mobileagent.app.execution.CancellationGuard;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.OrchestrationBusinessResultBridge;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.StepResumeBindingHelper;
import com.mobileagent.app.orchestration.model.StepThreadMapHelper;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L2GraphTool — L2 subgraph tool (v6.0)
 *
 * <p>L2GraphTool maintains resume/new logic, delegates graph execution to GES.
 * <ul>
 *   <li>New: generate threadId -> GES.executeGraph() -> save threadId if interrupted</li>
 *   <li>Resume: read saved threadId -> GES.resumeGraph() -> clear threadId if completed</li>
 *   <li>Uses user's raw answer (not domain agent's rephrased version) for resume</li>
 * </ul>
 */
@Slf4j
public class L2GraphTool implements StateAwareToolCallback {

    private static final String PURCHASE_INTENT = "WEALTH_PURCHASE";

    private static final String DEFAULT_INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "input": {
              "type": "string",
              "description": "用户输入或指令"
            }
          },
          "required": ["input"]
        }
        """;

    /** Reusable ObjectMapper — avoids allocating a new instance on every parseToolInput() call. */
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final CompiledGraph l2Graph;
    private final GraphExecutionEngine graphExecutionEngine;
    private final OrchestrationStateAccessor accessor;
    private final String toolName;
    private final String toolDescription;
    private final ToolDefinition toolDefinition;
    private final StepResultSinkRegistry sinkRegistry;
    /** OrchestrationProperties — total L2 execution deadline */
    private final OrchestrationProperties orchestrationProperties;
    /** P2 — StepTypeResolver: intent → StepType (L2/SKILL), used to block SKILL steps from calling L2 tools */
    private final StepTypeResolver stepTypeResolver;

    public L2GraphTool(CompiledGraph l2Graph, GraphExecutionEngine graphExecutionEngine,
                       OrchestrationStateAccessor accessor,
                       String toolName, String toolDescription,
                       StepResultSinkRegistry sinkRegistry,
                       OrchestrationProperties orchestrationProperties,
                       StepTypeResolver stepTypeResolver) {
        this.l2Graph = l2Graph;
        this.graphExecutionEngine = graphExecutionEngine;
        this.accessor = accessor;
        this.toolName = toolName;
        this.toolDescription = toolDescription;
        this.sinkRegistry = sinkRegistry;
        this.orchestrationProperties = orchestrationProperties;
        this.stepTypeResolver = stepTypeResolver;
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(toolName).description(toolDescription).inputSchema(DEFAULT_INPUT_SCHEMA).build();
    }

    // ===== ToolCallback interface =====

    @Override
    public ToolDefinition getToolDefinition() { return toolDefinition; }

    @Override
    public String call(String toolInput) { return call(toolInput, null); }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long startTime = System.currentTimeMillis();
        String traceId = accessor.extractTraceId(toolContext);
        log.info("[L2GraphTool] call() START | tool={} | traceId={}", toolName, traceId);

        try {
            // 1. Parse input
            Map<String, Object> inputs = parseToolInput(toolInput);
            String actualInput = (String) inputs.getOrDefault("user_input", "");

            // 2. Determine current stepId
            String currentStepId = accessor.readCurrentStepId(toolContext).orElse(null);
            log.info("[L2GraphTool] call() | tool={} | traceId={} | stepId={}", toolName, traceId, currentStepId);

            // 2.5 SKILL step guard — SKILL steps must not call L2 tools
            Optional<String> skillBlock = handleSkillGuard(currentStepId, toolContext);
            if (skillBlock.isPresent()) return skillBlock.get();

            // 3.1 Cancel step check
            if (currentStepId != null && !currentStepId.isEmpty() && accessor.isCancelStep(toolContext, currentStepId)) {
                log.info("[L2GraphTool] Cancel step detected: stepId={}", currentStepId);
                return executeCancelStep(toolContext, currentStepId, traceId, actualInput);
            }

            if (BalanceAccountSelector.INTENT.equalsIgnoreCase(toolName)) {
                String stepIntent = accessor.readStepIntent(toolContext, currentStepId).orElse("");
                if (!BalanceAccountSelector.INTENT.equals(stepIntent)) {
                    return BalanceAccountSelector.REASON;
                }
                boolean reject = accessor.withState(toolContext, state -> BalanceAccountSelector.rejectsOrchestratedBalance(
                        state.value(OrchestrationStateKeys.ORIGINAL_REQUEST, ""),
                        state.value(OrchestrationStateKeys.RAW_TURN_INPUT, ""),
                        actualInput)).orElse(true);
                var claim = sinkRegistry == null ? StepResultSinkRegistry.BalanceCall.REJECT
                        : sinkRegistry.claimBalanceCall(traceId, currentStepId, reject);
                if (claim == StepResultSinkRegistry.BalanceCall.REJECT) {
                    ToolContextHelper.getStateForUpdate(toolContext).orElseThrow()
                            .put(OrchestrationStateKeys.REJECTED_BALANCE_TOOL_STEP, currentStepId);
                    return BalanceAccountSelector.REASON;
                }
                if (claim == StepResultSinkRegistry.BalanceCall.ALREADY_ALLOWED) {
                    return "BALANCE_ALREADY_REQUESTED";
                }
            }

            PendingResume pending = resolvePendingResume(toolContext, currentStepId);
            requireResumeOwner(pending, currentStepId);
            Sinks.Many<StreamChunk> sink = (sinkRegistry != null && traceId != null) ? sinkRegistry.getSink(traceId) : null;
            int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();
            var execution = TurnContext.boundExecution();
            var purchase = scopedPurchaseResume(toolContext, traceId, currentStepId, pending, execution,
                    () -> {
                        L2ExecutionPlan plan = determineResumeOrNew(toolContext, currentStepId, actualInput, traceId, pending);
                        return bridgeFluxToSinkAndBlock(plan.resultFlux, sink, traceId, timeoutSeconds);
                    });
            if (purchase != null) {
                if (pending.threadId() != null && !pending.threadId().equals(purchase.threadId())) {
                    throw new PurchaseResumeBindingException(currentStepId);
                }
                WorkflowOutput output = purchase.await();
                CancellationGuard.check(execution);
                if (output == null) {
                    throw new IllegalStateException("Purchase resume produced no terminal output");
                }
                // Each tool call has its own state updates. Reuse the original outcome without
                // resuming the graph or streaming its body to clients again.
                return processOutput(output, toolContext, purchase.threadId(), currentStepId);
            }

            L2ExecutionPlan plan = determineResumeOrNew(toolContext, currentStepId, actualInput, traceId, pending);
            WorkflowOutput output = bridgeFluxToSinkAndBlock(plan.resultFlux, sink, traceId, timeoutSeconds);

            // 6. Process result (writes to orchestration state)
            String result = processOutput(output, toolContext, plan.l2ThreadId, currentStepId);
            log.info("[L2GraphTool] call() END | tool={} | elapsed={}ms | resume={} | stepId={}",
                toolName, System.currentTimeMillis() - startTime, plan.isResume, currentStepId);
            return result;

        } catch (Exception e) {
            Throwable cause = reactor.core.Exceptions.unwrap(e);
            boolean resumeIdentityFailure = cause instanceof MissingCheckpointException
                    || cause instanceof L2ResumeOwnershipException || cause instanceof PurchaseResumeBindingException;
            try {
                com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            } catch (com.mobileagent.app.execution.TurnAbortException aborted) {
                cleanupStateOnTimeout(toolContext, accessor.readCurrentStepId(toolContext).orElse(null));
                throw aborted;
            }
            // A user/transport cancellation propagates above without changing pending business state.
            if (resumeIdentityFailure) {
                // Resume identity/checkpoint verification failed: keep the pending pointer and WAITING
                // state intact so the owning graph can still resume. Never fake completion.
                log.error("[L2GraphTool] resume failed without clearing pending: tool={} errorType={} message={}",
                        toolName, cause.getClass().getSimpleName(), cause.getMessage());
            } else {
                cleanupStateOnTimeout(toolContext, accessor.readCurrentStepId(toolContext).orElse(null));
            }
            log.warn("[L2GraphTool] call failed: tool={} errorType={}", toolName, cause.getClass().getSimpleName());
            throw com.mobileagent.app.execution.TurnAbortException.abort(
                    com.mobileagent.app.i18n.TurnContext.boundExecution(), com.mobileagent.app.execution.CancellationToken.Reason.FAILURE);
        }
    }

    private StepResultSinkRegistry.PurchaseResume scopedPurchaseResume(
            ToolContext context, String traceId, String stepId, PendingResume pending,
            TurnContext.Frozen execution, Callable<WorkflowOutput> action) {
        if (!PURCHASE_INTENT.equalsIgnoreCase(toolName) || execution == null || sinkRegistry == null
                || traceId == null || stepId == null || stepId.isBlank()
                || !PURCHASE_INTENT.equalsIgnoreCase(accessor.readStepIntent(context, stepId).orElse(null))) {
            return null;
        }
        String sessionId = accessor.readSessionId(context).filter(id -> !id.isBlank()).orElse(null);
        return sessionId == null ? null
                : sinkRegistry.purchaseResume(traceId, execution, sessionId, stepId, pending.threadId(), action);
    }

    /** One total deadline; mark the turn before cancelling main, then propagate a terminal failure. */
    private WorkflowOutput bridgeFluxToSinkAndBlock(
            Flux<StreamChunk> resultFlux,
            Sinks.Many<StreamChunk> sink,
            String traceId,
            int timeoutSeconds) {

        if (sink == null) {
            log.warn("[L2GraphTool] NO SINK for traceId={} — L2 result will NOT be bridged to SSE! tool={}",
                traceId, toolName);
        }

        var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
        AtomicReference<WorkflowOutput> terminalRef = new AtomicReference<>();
        AtomicBoolean streamedText = new AtomicBoolean();
        StringBuilder displayBody = new StringBuilder();
        try {
            com.mobileagent.app.execution.TurnDeadline.apply(resultFlux, frozen, Duration.ofSeconds(timeoutSeconds))
                .doOnNext(chunk -> {
                    com.mobileagent.app.execution.CancellationGuard.check(frozen);
                    if (chunk.getType() == com.mobileagent.app.data.ChunkType.ERROR) {
                        throw com.mobileagent.app.execution.TurnAbortException.abort(frozen,
                                com.mobileagent.app.execution.CancellationToken.Reason.FAILURE);
                    }
                    if (chunk.getType() == com.mobileagent.app.data.ChunkType.CHUNK && chunk.getContent() != null) {
                        displayBody.append(chunk.getContent());
                    }
                    log.info("[L2GraphTool] Chunk received: tool={} type={} intent={} contentLen={} isTerminal={} replyContentLen={}",
                        toolName, chunk.getType(), chunk.getIntent(),
                        chunk.getContent() != null ? chunk.getContent().length() : 0,
                        chunk.isTerminal(),
                        chunk.getReplyContent() != null ? chunk.getReplyContent().length() : 0);
                    if (chunk.isTerminal()) {
                        terminalRef.set(chunk.toWorkflowOutput());
                        if (sink != null
                                && !streamedText.get()
                                && chunk.getContent() != null
                                && !chunk.getContent().isEmpty()) {
                            sink.tryEmitNext(StreamChunk.chunk(chunk.getIntent(), chunk.getContent()));
                        }
                    } else if (sink != null && chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                        streamedText.set(true);
                        var emitResult = sink.tryEmitNext(chunk);
                        if (emitResult.isFailure()) {
                            log.warn("[L2GraphTool] sink.tryEmitNext FAILED for non-terminal: {} tool={} type={}",
                                emitResult, toolName, chunk.getType());
                        }
                    }
                })
                .blockLast();
            com.mobileagent.app.execution.CancellationGuard.check(frozen);
            WorkflowOutput terminal = terminalRef.get();
            // Streaming COMPLETE legitimately omits content. Preserve the actual customer body for
            // step results/summary; THINK and interrupted drafts must never become completed output.
            if (terminal != null && terminal.getStatus() == WorkflowStatus.COMPLETED
                    && (terminal.getContent() == null || terminal.getContent().isBlank())
                    && !displayBody.isEmpty()) {
                terminal.setContent(displayBody.toString());
            }
            return terminal;
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            Throwable cause = reactor.core.Exceptions.unwrap(e);
            if (cause instanceof MissingCheckpointException missing) throw missing;
            if (cause instanceof L2ResumeOwnershipException ownership) throw ownership;
            log.warn("[L2GraphTool] bridge failed: tool={} errorType={}", toolName, cause.getClass().getSimpleName());
            throw com.mobileagent.app.execution.TurnAbortException.abort(frozen,
                    com.mobileagent.app.execution.CancellationToken.Reason.FAILURE);
        }
    }

    /** Holds the result of determining resume vs new L2 execution. */
    private static class L2ExecutionPlan {
        final boolean isResume;
        final String l2ThreadId;
        final Flux<StreamChunk> resultFlux;

        L2ExecutionPlan(boolean isResume, String l2ThreadId, Flux<StreamChunk> resultFlux) {
            this.isResume = isResume;
            this.l2ThreadId = l2ThreadId;
            this.resultFlux = resultFlux;
        }
    }

    /**
     * Determine whether to resume an existing L2 subgraph or start a new one.
     * Uses the pending thread and owner already resolved for this call.
     *
     * <p>Side effects: calls GES.executeGraph or GES.resumeGraph (starts graph execution).
     * Pending state is never cleared here; processOutput removes it only after a known outcome.
     *
     * @param toolContext current tool context
     * @param currentStepId current step ID
     * @param actualInput user input for new execution
     * @param traceId trace ID for generating new thread IDs
     * @param pending validated pending thread binding for this step
     * @return L2ExecutionPlan with l2ThreadId, resultFlux, and isResume flag
     */
    private L2ExecutionPlan determineResumeOrNew(ToolContext toolContext, String currentStepId,
                                                  String actualInput, String traceId, PendingResume pending) {
        String pendingL2ThreadId = pending.threadId();

        boolean isResume = pendingL2ThreadId != null && !pendingL2ThreadId.isEmpty();
        String l2ThreadId;
        Flux<StreamChunk> resultFlux;

        if (isResume) {
            l2ThreadId = pendingL2ThreadId;
            // Non-confirmation resumes retain the orchestration step's input.
            String userAnswer = accessor.readStepRewrittenInput(toolContext, currentStepId).orElse(null);
            String resumeInput = (userAnswer != null && !userAnswer.isEmpty()) ? userAnswer : actualInput;
            log.info("[L2GraphTool] RESUMING via GES | tool={} | stepId={} | threadId={} | owner={} | plannerInputChars={} | plannerInputSource={}",
                toolName, currentStepId, l2ThreadId, pending.owner(), resumeInput == null ? 0 : resumeInput.length(),
                (userAnswer != null && !userAnswer.isEmpty()) ? "stepRewrittenInput" : "actualInput(fallback)");
            // Pending is cleared only after the outcome is known (processOutput INTERRUPTED/COMPLETED).
            if (PURCHASE_INTENT.equalsIgnoreCase(toolName)) {
                resultFlux = graphExecutionEngine.resumePurchaseGraph(l2Graph, PURCHASE_INTENT, resumeInput,
                        l2ThreadId, currentPurchaseReply(toolContext, currentStepId));
            } else {
                resultFlux = graphExecutionEngine.resumeGraph(l2Graph, toolName.toUpperCase(), resumeInput, l2ThreadId);
            }
        } else {
            l2ThreadId = traceId + "-" + toolName + "-" + (currentStepId != null ? currentStepId : "anon")
                + "-" + System.currentTimeMillis();
            log.info("[L2GraphTool] NEW via GES | tool={} | stepId={} | threadId={}", toolName, currentStepId, l2ThreadId);
            Map<String, Object> gesInput = new HashMap<>();
            gesInput.put("messages", actualInput);
            gesInput.put("_latestUserInput", actualInput);
            gesInput.put("_question", null);
            gesInput.put("_sessionId", accessor.readSessionId(toolContext).orElse(null));
            resultFlux = graphExecutionEngine.executeGraph(l2Graph, toolName.toUpperCase(), gesInput, l2ThreadId);
        }

        return new L2ExecutionPlan(isResume, l2ThreadId, resultFlux);
    }

    private Optional<String> currentPurchaseReply(ToolContext context, String stepId) {
        var execution = TurnContext.boundExecution();
        String sessionId = accessor.readSessionId(context).filter(id -> !id.isBlank()).orElse(null);
        if (execution == null || execution.turnId() == null || execution.turnId().isBlank() || sessionId == null
                || !PURCHASE_INTENT.equalsIgnoreCase(accessor.readStepIntent(context, stepId).orElse(null))) {
            return Optional.empty();
        }
        return accessor.withState(context, state -> {
            if (!execution.turnId().equals(state.value(OrchestrationStateKeys.TURN_ID).orElse(null))
                    || !sessionId.equals(state.value(OrchestrationStateKeys.SESSION_ID).orElse(null))) {
                return null;
            }
            return state.value(OrchestrationStateKeys.RAW_TURN_INPUT).orElse(null) instanceof String reply
                    && !reply.isBlank() ? reply : null;
        });
    }

    /**
     * Resolve a pending resume: threadId from the node's updates first (more authoritative),
     * then committed orchestration state, then the step's l2ThreadId fallback. The owner is
     * only trusted when the binding records the same threadId; otherwise identity is unknown
     * and checkpoint existence decides (see GES.requireCheckpoint).
     */
    private PendingResume resolvePendingResume(ToolContext toolContext, String stepId) {
        if (stepId == null || stepId.isEmpty()) return new PendingResume(null, null);

        Map<String, Object> updates = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        String threadId;
        if (updates != null && updates.containsKey(OrchestrationStateKeys.L2_STEP_THREAD_MAP)) {
            threadId = StepThreadMapHelper.get(updates).get(stepId);
        } else {
            threadId = accessor.readStepThreadMap(toolContext).map(map -> map.get(stepId)).orElse(null);
        }
        if (threadId == null || threadId.isEmpty()) {
            threadId = accessor.readL2ThreadIdFromStep(toolContext, stepId).orElse(null);
        }
        if (threadId == null || threadId.isEmpty()) return new PendingResume(null, null);

        String binding;
        if (updates != null && updates.containsKey(OrchestrationStateKeys.L2_STEP_RESUME_BINDING)) {
            binding = StepResumeBindingHelper.get(updates).get(stepId);
        } else {
            binding = accessor.readStepResumeBinding(toolContext, stepId).orElse(null);
        }
        return new PendingResume(threadId, StepResumeBindingHelper.ownerOf(binding, threadId));
    }

    /** threadId plus the recorded owner tool; owner is null when identity is unknown. */
    private record PendingResume(String threadId, String owner) {}

    private void requireResumeOwner(PendingResume pending, String stepId) {
        if (pending.owner() != null && !pending.owner().equals(toolName)) {
            log.error("[L2GraphTool] RESUME REJECTED: owner={} caller={} stepId={} threadId={}",
                    pending.owner(), toolName, stepId, pending.threadId());
            throw new L2ResumeOwnershipException(stepId, pending.owner(), toolName, pending.threadId());
        }
    }

    private static final class PurchaseResumeBindingException extends RuntimeException {
        private PurchaseResumeBindingException(String stepId) {
            super("Purchase resume rejected: pending checkpoint changed within step " + stepId);
        }
    }

    /**
     * Check if current step is a SKILL-type step — SKILL steps must not call L2 tools.
     * @return Optional.empty() if OK to proceed, Optional.of(errorMessage) if should return early
     */
    private Optional<String> handleSkillGuard(String currentStepId, ToolContext toolContext) {
        if (currentStepId == null || currentStepId.isEmpty()) return Optional.empty();
        String stepIntent = accessor.readStepIntent(toolContext, currentStepId).orElse(null);
        if (stepIntent != null && stepTypeResolver.resolve(stepIntent) == StepType.SKILL) {
            log.warn("[L2GraphTool] BLOCKED: SKILL step called L2 tool! stepId={}, intent={}, tool={}. Directing ReactAgent to output directly.",
                currentStepId, stepIntent, toolName);
            return Optional.of("⚠️ 本步骤(intent=" + stepIntent + ")是SKILL类型，不能调用L2工具(" + toolName + ")。"
                + "技能方法论已在你的输入中提供，前序步骤的数据也已在输入中给出。"
                + "请直接基于已有数据按方法论输出分析结果，不要再调用任何工具。");
        }
        return Optional.empty();
    }

    private String processOutput(WorkflowOutput output, ToolContext toolContext, String l2ThreadId, String stepId) {
        if (output == null) return "子图执行完成（无结果）";

        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);

        if (output.getStatus() == WorkflowStatus.INTERRUPTED) {
            String question = output.getQuestion() != null ? output.getQuestion() : "请提供更多信息以继续操作";
            log.info("[L2GraphTool] L2 INTERRUPT: question={}, l2ThreadId={}, stepId={}", question, l2ThreadId, stepId);
            if (extraState != null) {
                extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);
                extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "L2_INTERRUPT");
                extraState.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());

                // Phase 2A: Store threadId in L2_STEP_THREAD_MAP (keyed by stepId)
                if (stepId != null && !stepId.isEmpty()) {
                    StepThreadMapHelper.put(extraState, StepThreadMapHelper.get(extraState), stepId, l2ThreadId);
                    StepResumeBindingHelper.put(extraState, StepResumeBindingHelper.get(extraState),
                            stepId, toolName, l2ThreadId);
                    extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, stepId);
                    log.info("[L2GraphTool] Saved stepId={} → threadId={} (owner={}) in L2_STEP_THREAD_MAP",
                            stepId, l2ThreadId, toolName);
                }
            }
            return "需要用户输入: " + question;
        }

        // Normal completion
        if (extraState != null) {
            OrchestrationBusinessResultBridge.write(extraState, output);
            // Phase 2A: Remove threadId from L2_STEP_THREAD_MAP (step completed)
            if (stepId != null && !stepId.isEmpty()) {
                if (StepThreadMapHelper.remove(extraState, StepThreadMapHelper.get(extraState), stepId)) {
                    log.info("[L2GraphTool] Removed stepId={} from L2_STEP_THREAD_MAP (completed)", stepId);
                }
                if (StepResumeBindingHelper.remove(extraState, StepResumeBindingHelper.get(extraState), stepId)) {
                    log.info("[L2GraphTool] Removed stepId={} from L2_STEP_RESUME_BINDING (completed)", stepId);
                }

                // Write structured summary to STEP_SUMMARIES for Memory + downstream steps
                String summary = output.getSummary();
                if (summary != null && !summary.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> stepSummaries = (Map<String, String>) extraState.getOrDefault(
                        OrchestrationStateKeys.STEP_SUMMARIES, new LinkedHashMap<>());
                    stepSummaries.put(stepId, summary);
                    extraState.put(OrchestrationStateKeys.STEP_SUMMARIES, stepSummaries);
                    log.info("[L2GraphTool] Wrote STEP_SUMMARIES for stepId={}, summaryLen={}", stepId, summary.length());
                } else {
                    log.debug("[L2GraphTool] No summary in WorkflowOutput for stepId={}", stepId);
                }

                // Write client-visible content to STEP_DISPLAY_CONTENT for SSE COMPLETE emission
                // 区别于 STEP_SUMMARIES（summary 是结构化业务摘要供 Memory），content 是客户可见文本供 SSE
                // 始终写入（即使 null 也写空串）——清除前一步骤的残留 content，避免跨步骤串读
                String displayContent = output.getContent();
                extraState.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, displayContent != null ? displayContent : "");
                log.info("[L2GraphTool] Wrote STEP_DISPLAY_CONTENT for stepId={}, contentLen={}", stepId, displayContent != null ? displayContent.length() : 0);
            }
            extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
        }
        String content = output.getContent();
        return (content != null && !content.isEmpty()) ? content : "子图执行完成";
    }

    private Map<String, Object> parseToolInput(String toolInput) {
        Map<String, Object> inputs = new HashMap<>();
        String actualInput = toolInput;
        try {
            if (toolInput != null && toolInput.startsWith("{")) {
                Map<String, Object> parsed = OBJECT_MAPPER.readValue(toolInput,
                    new TypeReference<Map<String, Object>>() {});
                if (parsed.containsKey("input")) actualInput = String.valueOf(parsed.get("input"));
                inputs.putAll(parsed);
            }
        } catch (Exception e) {
            log.debug("[L2GraphTool] parseToolInput: non-JSON | tool={}", toolName);
        }
        inputs.put("user_input", actualInput);
        inputs.put("_latestUserInput", actualInput);
        // NOTE: "messages" not set here — GES normalizes String → List<UserMessage>
        log.info("[L2GraphTool] parseToolInput: inputChars={}", actualInput == null ? 0 : actualInput.length());
        return inputs;
    }

    private String extractDomainFromToolName() {
        if (toolName == null || !toolName.contains("_")) return toolName != null ? toolName.toUpperCase() : "UNKNOWN";
        return toolName.substring(0, toolName.indexOf("_")).toUpperCase();
    }

    // ===== Cancel step handling =====

    /**
     * Execute cancel step — unified for both L1-adopted and orchestration-decomposed cancel.
     * Inject _cancelSignal=true into L2 subgraph and resume, letting the subgraph's
     * cancelAwareExtractParams/cancelAwareAsk detect it and route to cancelExecution
     * for clean termination. GES auto-clears checkpoint on completion.
     *
     * <p>Cancel unification: whether the step was adopted from L1 or decomposed by orchestration,
     * the cancel flow is identical — cancelSignal → GES.cancelGraph() → _cancelSignal → cancelExecution → END.
     *
     * Runtime timeout aborts this turn; it never resumes another cancel workflow.
     * The outer failure path clears waiting state without writing a successful cancellation result.
     */
    private String executeCancelStep(ToolContext toolContext, String currentStepId, String traceId, String actualInput) {
        log.info("[L2GraphTool] executeCancelStep() START | tool={} | stepId={}", toolName, currentStepId);

        // 1. Find l2ThreadId (dual-source via resolveL2ThreadId)
        String l2ThreadId = resolveL2ThreadId(toolContext, currentStepId);

        if (l2ThreadId == null || l2ThreadId.isEmpty()) {
            // No L2 subgraph to cancel — directly write cancel result
            log.info("[L2GraphTool] Cancel step has no L2 threadId — writing cancel result directly. stepId={}", currentStepId);
            writeCancelResultToState(toolContext, currentStepId, "操作已取消");
            return "操作已取消";
        }

        // 2. Cancel L2 subgraph via GES
        String intent = extractDomainFromToolName();
        log.info("[L2GraphTool] Cancelling L2 subgraph via GES: intent={} threadId={} stepId={}", intent, l2ThreadId, currentStepId);
        Flux<StreamChunk> resultFlux = graphExecutionEngine.cancelGraph(l2Graph, intent, l2ThreadId, actualInput);

        // 3. Bridge + block
        Sinks.Many<StreamChunk> sink = (sinkRegistry != null && traceId != null) ? sinkRegistry.getSink(traceId) : null;
        int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();

        WorkflowOutput output = bridgeFluxToSinkAndBlock(resultFlux, sink, traceId, timeoutSeconds);
        String displayContent = (output != null && output.getContent() != null && !output.getContent().isEmpty())
                ? output.getContent() : "操作已取消";
        writeCancelResultToState(toolContext, currentStepId, displayContent);
        log.info("[L2GraphTool] executeCancelStep() END | stepId={}", currentStepId);
        return displayContent;
    }

    /**
     * Resolve L2 thread ID using dual-source lookup: L2_STEP_THREAD_MAP → step's l2ThreadId field.
     * The step's l2ThreadId field survives framework state resets, serving as a reliable fallback.
     *
     * <p>Used by both {@link #determineResumeOrNew} (resume vs new decision) and
     * {@link #executeCancelStep} (cancel step threadId lookup) — single canonical implementation.
     */
    private String resolveL2ThreadId(ToolContext toolContext, String stepId) {
        // Primary: L2_STEP_THREAD_MAP
        Map<String, String> stepThreadMap = accessor.readStepThreadMap(toolContext).orElse(null);
        if (stepId != null && !stepId.isEmpty() && stepThreadMap != null) {
            String threadId = stepThreadMap.get(stepId);
            if (threadId != null && !threadId.isEmpty()) return threadId;
        }
        // Fallback: step's l2ThreadId field (survives framework state resets)
        if (stepId != null && !stepId.isEmpty()) {
            String stepL2ThreadId = accessor.readL2ThreadIdFromStep(toolContext, stepId).orElse(null);
            if (stepL2ThreadId != null && !stepL2ThreadId.isEmpty()) {
                log.info("[L2GraphTool] Using step's l2ThreadId as fallback: stepId={}, threadId={}", stepId, stepL2ThreadId);
                return stepL2ThreadId;
            }
        }
        return null;
    }

    /**
     * Write cancel result to orchestration state — clears WAITING state + STEP_DISPLAY_CONTENT.
     * Used by both success and timeout paths in executeCancelStep (fixes timeout state leak).
     *
     * <p>Consistent with StepPreparator.prepareSkillCancelStep and StepLifecycleManager.markStepCompleted(CANCELLED):
     * all three cancel paths clear WAITING_QUESTION, WAITING_STEP_ID, INTERRUPTION_REASON.
     */
    private void writeCancelResultToState(ToolContext toolContext, String stepId, String content) {
        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        if (extraState == null) return;

        // Remove stepId from L2_STEP_THREAD_MAP + resume binding, and clear the step fallback:
        // a cancelled/switched step must never re-expose an old thread pointer.
        if (stepId != null && !stepId.isEmpty()) {
            StepThreadMapHelper.remove(extraState, StepThreadMapHelper.get(extraState), stepId);
            StepResumeBindingHelper.remove(extraState, StepResumeBindingHelper.get(extraState), stepId);
            accessor.clearStepL2ThreadId(toolContext, stepId);
        }
        extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
        extraState.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, content != null ? content : "操作已取消");
    }

    /**
     * Cleanup orchestration state on normal-path timeout — clears stale L2_STEP_THREAD_MAP
     * entry and WAITING state that processOutput() would have handled.
     *
     * <p>Clears ALL WAITING keys (WAITING_QUESTION, WAITING_STEP_ID, INTERRUPTION_REASON),
     * consistent with writeCancelResultToState (cancel path). Safe because this architecture
     * uses sequential execution: no other step can be "legitimately waiting" while this step
     * timed out. Not clearing WAITING_STEP_ID would cause a re-entry loop on resume.
     */
    private void cleanupStateOnTimeout(ToolContext toolContext, String stepId) {
        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        if (extraState == null) return;
        // Remove stepId from L2_STEP_THREAD_MAP + resume binding, and clear the step fallback
        if (stepId != null && !stepId.isEmpty()) {
            StepThreadMapHelper.remove(extraState, StepThreadMapHelper.get(extraState), stepId);
            StepResumeBindingHelper.remove(extraState, StepResumeBindingHelper.get(extraState), stepId);
            accessor.clearStepL2ThreadId(toolContext, stepId);
        }
        extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
    }

    @Override
    public String toString() { return "L2GraphTool{name='" + toolName + "', via GES}"; }
}
