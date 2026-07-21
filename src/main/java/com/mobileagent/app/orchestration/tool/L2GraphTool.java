package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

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

    private final CompiledGraph l2Graph;
    private final GraphExecutionEngine graphExecutionEngine;
    private final OrchestrationStateAccessor accessor;
    private final String toolName;
    private final String toolDescription;
    private final ToolDefinition toolDefinition;
    private final com.mobileagent.app.orchestration.StepResultSinkRegistry sinkRegistry;
    /** OrchestrationProperties — reads global.timeoutSeconds for latch.await() timeout */
    private final OrchestrationProperties orchestrationProperties;
    /** P2 — StepTypeResolver: intent → StepType (L2/SKILL), used to block SKILL steps from calling L2 tools */
    private final StepTypeResolver stepTypeResolver;

    public L2GraphTool(CompiledGraph l2Graph, GraphExecutionEngine graphExecutionEngine,
                       OrchestrationStateAccessor accessor,
                       String toolName, String toolDescription,
                       com.mobileagent.app.orchestration.StepResultSinkRegistry sinkRegistry,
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
        log.info("[L2GraphTool] call() START | tool={} | traceId={} | stepId={} | input={}",
            toolName, traceId, accessor.readCurrentStepId(toolContext).orElse(null),
            toolInput != null && toolInput.length() > 100 ? toolInput.substring(0, 100) + "..." : toolInput);

        try {
            // 1. Parse input
            Map<String, Object> inputs = parseToolInput(toolInput);
            String actualInput = (String) inputs.getOrDefault("user_input", "");

            // 2. Determine current stepId — read from orchestration graph state via accessor
            String currentStepId = accessor.readCurrentStepId(toolContext).orElse(null);
            log.info("[L2GraphTool] Current stepId={} | tool={}", currentStepId, toolName);

            // 2.5 SKILL step guard — SKILL steps must not call L2 tools.
            // SkillPromptAugment 方案下 SKILL.md 已直接注入 prompt，ReactAgent 应按方法论执行。
            // 如果 ReactAgent 仍调 L2 工具，返回明确指令让它停止调工具、直接输出结果。
            if (currentStepId != null && !currentStepId.isEmpty()) {
                String stepIntent = accessor.readStepIntent(toolContext, currentStepId).orElse(null);
                if (stepIntent != null && stepTypeResolver.resolve(stepIntent) == StepType.SKILL) {
                    log.warn("[L2GraphTool] BLOCKED: SKILL step called L2 tool! stepId={}, intent={}, tool={}. Directing ReactAgent to output directly.",
                        currentStepId, stepIntent, toolName);
                    return "⚠️ 本步骤(intent=" + stepIntent + ")是SKILL类型，不能调用L2工具(" + toolName + ")。"
                        + "技能方法论已在你的输入中提供，前序步骤的数据也已在输入中给出。"
                        + "请直接基于已有数据按方法论输出分析结果，不要再调用任何工具。";
                }
            }

            // 3.1 Cancel step check — if step has cancelSignal=true, cancel the L2 subgraph via GES
            if (currentStepId != null && !currentStepId.isEmpty() && accessor.isCancelStep(toolContext, currentStepId)) {
                log.info("[L2GraphTool] Cancel step detected: stepId={}, calling GES cancelGraph", currentStepId);
                return executeCancelStep(toolContext, currentStepId, traceId, actualInput);
            }

            // 4. Resume or new? — Check L2_STEP_THREAD_MAP, then step's l2ThreadId, then legacy fallback
            Map<String, String> stepThreadMap = accessor.readStepThreadMap(toolContext).orElse(null);
            String pendingL2ThreadId = null;

            if (currentStepId != null && !currentStepId.isEmpty() && stepThreadMap != null) {
                pendingL2ThreadId = stepThreadMap.get(currentStepId);
            }

            // Fallback 1: check step's l2ThreadId field (survives framework state resets)
            if ((pendingL2ThreadId == null || pendingL2ThreadId.isEmpty()) && currentStepId != null) {
                String stepL2ThreadId = accessor.readL2ThreadIdFromStep(toolContext, currentStepId).orElse(null);
                if (stepL2ThreadId != null && !stepL2ThreadId.isEmpty()) {
                    pendingL2ThreadId = stepL2ThreadId;
                    log.info("[L2GraphTool] Using step's l2ThreadId as fallback: stepId={}, threadId={}", currentStepId, stepL2ThreadId);
                }
            }

            boolean isResume = pendingL2ThreadId != null && !pendingL2ThreadId.isEmpty();
            String l2ThreadId;
            reactor.core.publisher.Flux<StreamChunk> resultFlux;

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
                gesInput.put("messages", actualInput);  // GES normalizes String → List<UserMessage>
                gesInput.put("_latestUserInput", actualInput);
                gesInput.put("_question", null);
                gesInput.put("_sessionId", accessor.readSessionId(toolContext).orElse(null));
                resultFlux = graphExecutionEngine.executeGraph(l2Graph, toolName.toUpperCase(), gesInput, l2ThreadId);
            }

            // 5. Single-subscription: forward non-terminal chunks to sink + capture terminal for return
            //    Reference: L1 pattern — GES returns Flux<StreamChunk> directly, no blocking.
            //    Here we must block (tool callback contract returns String), but we bridge
            //    non-terminal chunks to the orchestration sink BEFORE blocking completes,
            //    so SSE sees streaming output in real-time.
            Sinks.Many<StreamChunk> sink = (sinkRegistry != null && traceId != null)
                ? sinkRegistry.getSink(traceId) : null;
            log.info("[L2GraphTool] Sink lookup: traceId={}, sinkFound={}, isResume={}, stepId={}",
                traceId, sink != null, isResume, currentStepId);

            if (sink != null) {
                // Streamable path: single subscribe, forward non-terminal to sink, capture terminal
                java.util.concurrent.atomic.AtomicReference<WorkflowOutput> terminalRef = new java.util.concurrent.atomic.AtomicReference<>();
                java.util.concurrent.atomic.AtomicReference<StreamChunk> terminalChunkRef = new java.util.concurrent.atomic.AtomicReference<>();
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

                Disposable subscription = resultFlux.subscribe(
                    chunk -> {
                        log.info("[L2GraphTool] Chunk received: tool={} type={} intent={} contentLen={} isTerminal={} replyContentLen={}",
                            toolName, chunk.getType(), chunk.getIntent(),
                            chunk.getContent() != null ? chunk.getContent().length() : 0,
                            chunk.isTerminal(),
                            chunk.getReplyContent() != null ? chunk.getReplyContent().length() : 0);
                        if (chunk.isTerminal()) {
                            terminalRef.set(chunk.toWorkflowOutput());
                            terminalChunkRef.set(chunk);
                            // terminal COMPLETE 不再转发到 sink — content 已写入 STEP_DISPLAY_CONTENT (processOutput)，
                            // 由 StepLifecycleEventEmitter 统一发射 SSE COMPLETE 事件（消除双 COMPLETE 避让补丁）。
                        } else if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                            // Streamable L2 streaming chunks — forward as-is (CHUNK streaming stays in L2GraphTool)
                            var emitResult = sink.tryEmitNext(chunk);
                            if (emitResult.isFailure()) {
                                log.warn("[L2GraphTool] sink.tryEmitNext FAILED for non-terminal: {} tool={} type={}", emitResult, toolName, chunk.getType());
                            }
                        }
                    },
                    err -> {
                        log.debug("[L2GraphTool] L2 stream error: {}", err.getMessage());
                        latch.countDown();
                    },
                    () -> {
                        log.info("[L2GraphTool] L2 flux completed for traceId={}", traceId);
                        latch.countDown();
                    }
                );
                log.info("[L2GraphTool] Subscribed to resultFlux with sink forwarding for traceId={}", traceId);

                // Block until flux completes (same thread model as before, just single subscription)
                int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();
                boolean completed = latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
                if (!completed) {
                    // Timeout — clean up subscription and cancel L2 subgraph
                    log.error("[L2GraphTool] TIMEOUT after {}s: tool={} traceId={} stepId={} — disposing subscription and cancelling graph",
                        timeoutSeconds, toolName, traceId, currentStepId);
                    subscription.dispose();

                    // Cancel L2 subgraph via GES (inject cancelSignal + resume)
                    if (l2ThreadId != null && !l2ThreadId.isEmpty()) {
                        try {
                            String cancelIntent = extractDomainFromToolName();
                            graphExecutionEngine.cancelGraph(l2Graph, cancelIntent, l2ThreadId, "超时取消");
                            log.info("[L2GraphTool] cancelGraph issued for timed-out L2: threadId={}", l2ThreadId);
                        } catch (Exception ce) {
                            log.warn("[L2GraphTool] cancelGraph failed for timed-out L2: threadId={}, error={}", l2ThreadId, ce.getMessage());
                        }
                    }

                    // Push timeout error chunk to sink
                    if (sink != null) {
                        sink.tryEmitNext(StreamChunk.complete(toolName.toUpperCase(), "操作超时，请稍后重试"));
                    }

                    log.info("[L2GraphTool] call() TIMEOUT | tool={} | elapsed={}ms", toolName, System.currentTimeMillis() - startTime);
                    return "操作超时，请稍后重试";
                }
                WorkflowOutput output = terminalRef.get();

                // Process result
                String result = processOutput(output, toolContext, l2ThreadId, currentStepId);
                log.info("[L2GraphTool] call() END | tool={} | elapsed={}ms | resume={} | stepId={}",
                    toolName, System.currentTimeMillis() - startTime, isResume, currentStepId);
                return result;
            } else {
                // Non-streamable path (no sink): block with timeout (same timeout as streamable path)
                log.warn("[L2GraphTool] NO SINK for traceId={} — L2 result will NOT be bridged to SSE! tool={} stepId={}",
                    traceId, toolName, currentStepId);
                int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();
                WorkflowOutput output = resultFlux
                    .filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block(java.time.Duration.ofSeconds(timeoutSeconds));

                String result = processOutput(output, toolContext, l2ThreadId, currentStepId);
                log.info("[L2GraphTool] call() END (no-sink) | tool={} | elapsed={}ms | resume={} | stepId={}",
                    toolName, System.currentTimeMillis() - startTime, isResume, currentStepId);
                return result;
            }

        } catch (Exception e) {
            log.error("[L2GraphTool] call() FAILED | tool={} | error={}", toolName, e.getMessage(), e);
            return "工具调用失败: " + e.getMessage();
        }
    }

    private String processOutput(WorkflowOutput output, ToolContext toolContext, String l2ThreadId, String stepId) {
        if (output == null) return "子图执行完成（无结果）";

        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);

            if (output.getStatus() == com.mobileagent.app.data.WorkflowStatus.INTERRUPTED) {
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
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                Map<String, Object> parsed = mapper.readValue(toolInput,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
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
     */
    private String executeCancelStep(ToolContext toolContext, String stepId, String traceId, String actualInput) {
        // Find the L2 threadId for this step (from stepThreadMap or step.l2ThreadId)
        Map<String, String> stepThreadMap = accessor.readStepThreadMap(toolContext).orElse(null);
        String l2ThreadId = null;

        if (stepThreadMap != null && stepId != null) {
            l2ThreadId = stepThreadMap.get(stepId);
        }

        // Fallback: check step's l2ThreadId field
        if ((l2ThreadId == null || l2ThreadId.isEmpty()) && stepId != null) {
            l2ThreadId = accessor.readL2ThreadIdFromStep(toolContext, stepId).orElse(null);
        }

        if (l2ThreadId == null || l2ThreadId.isEmpty()) {
            // No L2 checkpoint to cancel — step has no subgraph running
            log.info("[L2GraphTool] Cancel step has no L2 threadId, returning cancelled directly: stepId={}", stepId);
            Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
            if (extraState != null) {
                extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
                extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
                extraState.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, "操作已取消");
            }
            return "操作已取消";
        }

        // Call GES cancelGraph — inject _cancelSignal + resume with user input
        String intent = extractDomainFromToolName();
        Flux<StreamChunk> resultFlux = graphExecutionEngine.cancelGraph(l2Graph, intent, l2ThreadId, actualInput);

        // Single-subscription: forward non-terminal chunks to sink + capture terminal
        Sinks.Many<StreamChunk> sink = (sinkRegistry != null && traceId != null)
            ? sinkRegistry.getSink(traceId) : null;

        if (sink != null) {
            java.util.concurrent.atomic.AtomicReference<StreamChunk> terminalChunkRef = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

            Disposable subscription = resultFlux.subscribe(
                chunk -> {
                    if (chunk.isTerminal()) {
                        terminalChunkRef.set(chunk);
                        // terminal COMPLETE 不再转发到 sink — cancel content 已写入 STEP_DISPLAY_CONTENT (executeCancelStep)，
                        // 由 StepLifecycleEventEmitter 统一发射 SSE COMPLETE 事件。
                    } else if (chunk.getContent() != null && !chunk.getContent().isEmpty()) {
                        sink.tryEmitNext(chunk);
                    }
                },
                err -> {
                    log.debug("[L2GraphTool] Cancel stream error: {}", err.getMessage());
                    latch.countDown();
                },
                latch::countDown
            );

            try {
                int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();
                boolean completed = latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
                if (!completed) {
                    log.error("[L2GraphTool] Cancel step TIMEOUT after {}s: tool={} stepId={} — disposing subscription",
                        timeoutSeconds, toolName, stepId);
                    subscription.dispose();

                    // Push timeout error chunk to sink
                    if (sink != null) {
                        sink.tryEmitNext(StreamChunk.complete(toolName.toUpperCase(), "取消操作超时"));
                    }

                    return "取消操作超时";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "取消操作被中断";
            }

            StreamChunk terminal = terminalChunkRef.get();
            String result = (terminal != null && terminal.getContent() != null && !terminal.getContent().isEmpty())
                ? terminal.getContent() : "操作已取消";

            // Clean up stepThreadMap entry and clear WAITING state
            Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
            if (extraState != null) {
                if (stepId != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> stm = (Map<String, String>) extraState.getOrDefault(
                        OrchestrationStateKeys.L2_STEP_THREAD_MAP, new LinkedHashMap<>());
                    stm.remove(stepId);
                    extraState.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stm);
                }
                extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
                extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
                // Write cancel content to STEP_DISPLAY_CONTENT for SSE COMPLETE emission
                extraState.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, result);
            }

            log.info("[L2GraphTool] Cancel step completed: stepId={}, result={}", stepId, result);
            return result;
        } else {
            // No sink — block with timeout
            try {
                int timeoutSeconds = orchestrationProperties.getGlobal().getTimeoutSeconds();
                WorkflowOutput output = resultFlux
                    .filter(StreamChunk::isTerminal)
                    .last()
                    .map(StreamChunk::toWorkflowOutput)
                    .block(java.time.Duration.ofSeconds(timeoutSeconds));
                String result = (output != null && output.getContent() != null && !output.getContent().isEmpty())
                    ? output.getContent() : "操作已取消";
                log.info("[L2GraphTool] Cancel step completed (no-sink): stepId={}, result={}", stepId, result);
                return result;
            } catch (Exception e) {
                log.warn("[L2GraphTool] Cancel step failed: stepId={}, error={}", stepId, e.getMessage());
                return "操作已取消";
            }
        }
    }



    @Override
    public String toString() { return "L2GraphTool{name='" + toolName + "', via GES}"; }
}
