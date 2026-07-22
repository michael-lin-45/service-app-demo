package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.data.WorkflowStatus;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    /** OrchestrationProperties — reads global.timeoutSeconds for latch.await() timeout */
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

            // 4. Resume or new?
            L2ExecutionPlan plan = determineResumeOrNew(toolContext, currentStepId, actualInput, traceId);

            // 5. Bridge Flux to sink + block for terminal result
            Sinks.Many<StreamChunk> sink = (sinkRegistry != null && traceId != null) ? sinkRegistry.getSink(traceId) : null;
            int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();

            BridgeResult bridgeResult = bridgeFluxToSinkAndBlock(
                plan.resultFlux, sink, traceId, plan.l2ThreadId, currentStepId, timeoutSeconds, "操作超时，请稍后重试");

            if (bridgeResult.timeout) {
                // Timeout — cancel L2 subgraph via GES (inject cancelSignal + resume to force clean termination)
                if (plan.l2ThreadId != null && !plan.l2ThreadId.isEmpty()) {
                    try {
                        String cancelIntent = extractDomainFromToolName();
                        graphExecutionEngine.cancelGraph(l2Graph, cancelIntent, plan.l2ThreadId, "超时取消");
                        log.info("[L2GraphTool] cancelGraph issued for timed-out L2: threadId={}", plan.l2ThreadId);
                    } catch (Exception ce) {
                        log.warn("[L2GraphTool] cancelGraph failed for timed-out L2: threadId={} error={}", plan.l2ThreadId, ce.getMessage());
                    }
                }
                cleanupStateOnTimeout(toolContext, currentStepId);
                log.info("[L2GraphTool] call() TIMEOUT | tool={} | elapsed={}ms", toolName, System.currentTimeMillis() - startTime);
                return bridgeResult.timeoutMessage;
            }

            // 6. Process result (writes to orchestration state)
            String result = processOutput(bridgeResult.output, toolContext, plan.l2ThreadId, currentStepId);
            log.info("[L2GraphTool] call() END | tool={} | elapsed={}ms | resume={} | stepId={}",
                toolName, System.currentTimeMillis() - startTime, plan.isResume, currentStepId);
            return result;

        } catch (Exception e) {
            log.error("[L2GraphTool] call() FAILED | tool={} | error={}", toolName, e.getMessage(), e);
            return "工具调用失败: " + e.getMessage();
        }
    }

    /** Result of bridging a Flux to a Sink with blocking wait. */
    private static class BridgeResult {
        final WorkflowOutput output;       // null on timeout
        final boolean timeout;
        final String timeoutMessage;       // non-null on timeout

        private BridgeResult(WorkflowOutput output, boolean timeout, String timeoutMessage) {
            this.output = output;
            this.timeout = timeout;
            this.timeoutMessage = timeoutMessage;
        }

        static BridgeResult success(WorkflowOutput output) {
            return new BridgeResult(output, false, null);
        }

        static BridgeResult timeout(String message) {
            return new BridgeResult(null, true, message);
        }
    }

    /**
     * Bridge Flux to Sink with blocking wait for terminal result.
     * Handles both streamable (sink != null) and non-streamable (sink == null) paths.
     * On timeout: disposes subscription, emits timeout chunk to sink, returns BridgeResult.timeout().
     *
     * IMPORTANT: Does NOT call cancelGraph on timeout — that is the caller's responsibility
     * (call() should cancelGraph; executeCancelStep should NOT since it IS the cancel).
     *
     * @param resultFlux the Flux from GES.executeGraph/resumeGraph/cancelGraph
     * @param sink optional SSE sink for streaming chunks (null = non-streamable path)
     * @param traceId trace ID for logging
     * @param l2ThreadId L2 thread ID for logging
     * @param stepId step ID for logging
     * @param timeoutSeconds timeout in seconds
     * @param timeoutSinkMessage message to emit to sink on timeout (differs per caller)
     * @return BridgeResult with output on success, or timeout flag on timeout
     */
    private BridgeResult bridgeFluxToSinkAndBlock(
            Flux<StreamChunk> resultFlux,
            Sinks.Many<StreamChunk> sink,
            String traceId,
            String l2ThreadId,
            String stepId,
            int timeoutSeconds,
            String timeoutSinkMessage) {

        if (sink != null) {
            // ===== Streamable path: subscribe + forward non-terminal to sink + capture terminal =====
            AtomicReference<WorkflowOutput> terminalRef = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);

            Disposable subscription = resultFlux.subscribe(
                chunk -> {
                    log.info("[L2GraphTool] Chunk received: tool={} type={} intent={} contentLen={} isTerminal={} replyContentLen={}",
                        toolName, chunk.getType(), chunk.getIntent(),
                        chunk.getContent() != null ? chunk.getContent().length() : 0,
                        chunk.isTerminal(),
                        chunk.getReplyContent() != null ? chunk.getReplyContent().length() : 0);
                    if (chunk.isTerminal()) {
                        terminalRef.set(chunk.toWorkflowOutput());
                    } else if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                        var emitResult = sink.tryEmitNext(chunk);
                        if (emitResult.isFailure()) {
                            log.warn("[L2GraphTool] sink.tryEmitNext FAILED for non-terminal: {} tool={} type={}", emitResult, toolName, chunk.getType());
                        }
                    }
                },
                err -> {
                    log.error("[L2GraphTool] Flux error: tool={} stepId={} error={}", toolName, stepId, err.getMessage());
                    latch.countDown();
                },
                () -> latch.countDown()
            );

            try {
                boolean completed = latch.await(timeoutSeconds, TimeUnit.SECONDS);
                if (!completed) {
                    log.error("[L2GraphTool] TIMEOUT after {}s: tool={} stepId={} threadId={}", timeoutSeconds, toolName, stepId, l2ThreadId);
                    subscription.dispose();
                    sink.tryEmitNext(StreamChunk.complete(toolName.toUpperCase(), timeoutSinkMessage));
                    return BridgeResult.timeout(timeoutSinkMessage);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[L2GraphTool] Interrupted while waiting: tool={} stepId={}", toolName, stepId);
                subscription.dispose();
                return BridgeResult.timeout(timeoutSinkMessage);
            }

            WorkflowOutput output = terminalRef.get();
            return BridgeResult.success(output);

        } else {
            // ===== Non-streamable path: block with timeout =====
            log.warn("[L2GraphTool] NO SINK for traceId={} — L2 result will NOT be bridged to SSE! tool={} stepId={}",
                traceId, toolName, stepId);
            try {
                WorkflowOutput output = resultFlux
                    .filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block(Duration.ofSeconds(timeoutSeconds));
                return BridgeResult.success(output);
            } catch (Exception e) {
                log.warn("[L2GraphTool] Block failed (timeout?): tool={} stepId={} error={}", toolName, stepId, e.getMessage());
                return BridgeResult.timeout(timeoutSinkMessage);
            }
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
     * Uses {@link #resolveL2ThreadId} for dual-source threadId resolution.
     *
     * <p>Side effects: calls clearPendingInExtraState for resume path (removes stale threadId before resumeGraph).
     * Calls GES.executeGraph or GES.resumeGraph (starts graph execution).
     *
     * @param toolContext current tool context
     * @param currentStepId current step ID
     * @param actualInput user input for new execution
     * @param traceId trace ID for generating new thread IDs
     * @return L2ExecutionPlan with l2ThreadId, resultFlux, and isResume flag
     */
    private L2ExecutionPlan determineResumeOrNew(ToolContext toolContext, String currentStepId,
                                                  String actualInput, String traceId) {
        // Dual-source l2ThreadId resolution via canonical method
        String pendingL2ThreadId = resolveL2ThreadId(toolContext, currentStepId);

        boolean isResume = pendingL2ThreadId != null && !pendingL2ThreadId.isEmpty();
        String l2ThreadId;
        Flux<StreamChunk> resultFlux;

        if (isResume) {
            l2ThreadId = pendingL2ThreadId;
            // Resume: use the user's direct answer (step.rewrittenInput) instead of actualInput.
            //
            // 【架构原则】NEW 和 Resume 的输入来源不同：
            // - NEW (首次执行): actualInput = ReactAgent 改写后的内容（含前置步骤上下文）
            //   → extractParams 可以一次提取多个参数，减少追问
            // - Resume: 用户回答的那句话（如"45"），从 step.rewrittenInput 读取
            //   → L2 Graph 的 askXxx 节点从 _latestUserInput 提取参数
            //
            // 为什么不用 actualInput 做 resume？
            // actualInput 是 ReactAgent 改写后的（如"用户45岁，总资产128650元..."），
            // 不是用户直接说的原话。L2 Graph 有 checkpoint，知道自己的上下文，
            // 只需要用户的回答，不需要 ReactAgent 再加上下文。
            String userAnswer = accessor.readStepRewrittenInput(toolContext, currentStepId).orElse(null);
            String resumeInput = (userAnswer != null && !userAnswer.isEmpty()) ? userAnswer : actualInput;
            log.info("[L2GraphTool] RESUMING via GES | tool={} | stepId={} | threadId={} | userInput={} | source={}",
                toolName, currentStepId, l2ThreadId, resumeInput,
                (userAnswer != null && !userAnswer.isEmpty()) ? "stepRewrittenInput" : "actualInput(fallback)");
            clearPendingInExtraState(toolContext, currentStepId);
            resultFlux = graphExecutionEngine.resumeGraph(l2Graph, toolName.toUpperCase(), resumeInput, l2ThreadId);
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
                    @SuppressWarnings("unchecked")
                    Map<String, String> stepThreadMap = (Map<String, String>) extraState.getOrDefault(
                        OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
                    stepThreadMap.put(stepId, l2ThreadId);
                    extraState.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                    extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, stepId);
                    log.info("[L2GraphTool] Saved stepId={} → threadId={} in L2_STEP_THREAD_MAP", stepId, l2ThreadId);
                }
            }
            return "需要用户输入: " + question;
        }

        // Normal completion
        if (extraState != null) {
            // Phase 2A: Remove threadId from L2_STEP_THREAD_MAP (step completed)
            if (stepId != null && !stepId.isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, String> stepThreadMap = (Map<String, String>) extraState.getOrDefault(
                    OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
                String removed = stepThreadMap.remove(stepId);
                extraState.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                if (removed != null) {
                    log.info("[L2GraphTool] Removed stepId={} from L2_STEP_THREAD_MAP (completed)", stepId);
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

    private void clearPendingInExtraState(ToolContext toolContext, String stepId) {
        ToolContextHelper.getStateForUpdate(toolContext).ifPresent(es -> {
            if (stepId != null && !stepId.isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, String> stepThreadMap = (Map<String, String>) es.getOrDefault(
                    OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
                stepThreadMap.remove(stepId);
                es.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
            }
        });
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
        log.info("[L2GraphTool] parseToolInput: actualInput={}", actualInput);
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
     * <p>On timeout, does NOT call cancelGraph again — it was already called at step 2 to obtain
     * resultFlux. "Canceling a cancel" is meaningless; the cancel subgraph either completed or
     * timed out. State cleanup (writeCancelResultToState) runs unconditionally on both paths.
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

        BridgeResult bridgeResult = bridgeFluxToSinkAndBlock(
            resultFlux, sink, traceId, l2ThreadId, currentStepId, timeoutSeconds, "取消操作超时");

        // 4. State cleanup — MUST happen on both success and timeout paths (fixes timeout state leak bug)
        if (bridgeResult.timeout) {
            log.warn("[L2GraphTool] Cancel step TIMEOUT — cleaning up state. stepId={} threadId={}", currentStepId, l2ThreadId);
        }

        // Clean up L2_STEP_THREAD_MAP + WAITING state regardless of success/timeout
        String displayContent;
        if (bridgeResult.timeout) {
            displayContent = "取消操作超时";
        } else {
            WorkflowOutput output = bridgeResult.output;
            displayContent = (output != null && output.getContent() != null && !output.getContent().isEmpty())
                ? output.getContent() : "操作已取消";
        }
        writeCancelResultToState(toolContext, currentStepId, displayContent);

        log.info("[L2GraphTool] executeCancelStep() END | stepId={} | timeout={}", currentStepId, bridgeResult.timeout);
        return bridgeResult.timeout ? bridgeResult.timeoutMessage : displayContent;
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

        // Remove stepId from L2_STEP_THREAD_MAP
        if (stepId != null && !stepId.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, String> stepThreadMap = (Map<String, String>) extraState.getOrDefault(
                OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
            if (stepThreadMap.containsKey(stepId)) {
                if (!(stepThreadMap instanceof LinkedHashMap)) {
                    stepThreadMap = new LinkedHashMap<>(stepThreadMap);
                }
                stepThreadMap.remove(stepId);
                extraState.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
            }
        }

        // Clear WAITING state + write display content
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
        // Remove stepId from L2_STEP_THREAD_MAP
        if (stepId != null && !stepId.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, String> stepThreadMap = (Map<String, String>) extraState.getOrDefault(
                OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
            if (stepThreadMap.containsKey(stepId)) {
                if (!(stepThreadMap instanceof LinkedHashMap)) {
                    stepThreadMap = new LinkedHashMap<>(stepThreadMap);
                }
                stepThreadMap.remove(stepId);
                extraState.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
            }
        }
        // Clear ALL WAITING state — consistent with writeCancelResultToState
        extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
    }

    @Override
    public String toString() { return "L2GraphTool{name='" + toolName + "', via GES}"; }
}
