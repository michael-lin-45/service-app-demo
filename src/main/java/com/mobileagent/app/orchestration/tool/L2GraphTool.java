package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.security.L2SecurityCheck;
import com.mobileagent.app.orchestration.security.SecurityCheckContext;
import com.mobileagent.app.orchestration.security.SecurityCheckResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private final CompiledGraph l2Graph;
    private final GraphExecutionEngine graphExecutionEngine;
    private final AtomicReference<CompiledGraph> orchestrationGraphRef;
    private final String toolName;
    private final String toolDescription;
    private final List<L2SecurityCheck> securityChecks;
    private final ToolDefinition toolDefinition;

    public L2GraphTool(CompiledGraph l2Graph, GraphExecutionEngine graphExecutionEngine,
                       AtomicReference<CompiledGraph> orchestrationGraphRef,
                       String toolName, String toolDescription, List<L2SecurityCheck> securityChecks) {
        this.l2Graph = l2Graph;
        this.graphExecutionEngine = graphExecutionEngine;
        this.orchestrationGraphRef = orchestrationGraphRef;
        this.toolName = toolName;
        this.toolDescription = toolDescription;
        this.securityChecks = securityChecks != null ? securityChecks : List.of();
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(toolName).description(toolDescription).inputSchema(DEFAULT_INPUT_SCHEMA).build();
    }

    // Legacy constructors
    public L2GraphTool(CompiledGraph l2Graph, String toolName, String toolDescription, List<L2SecurityCheck> securityChecks) {
        this(l2Graph, null, null, toolName, toolDescription, securityChecks);
    }

    public L2GraphTool(CompiledGraph l2Graph, AtomicReference<CompiledGraph> orchestrationGraphRef,
                       String toolName, String toolDescription, List<L2SecurityCheck> securityChecks) {
        this(l2Graph, null, orchestrationGraphRef, toolName, toolDescription, securityChecks);
    }

    public L2GraphTool(CompiledGraph l2Graph, String toolName, String toolDescription) {
        this(l2Graph, null, null, toolName, toolDescription, List.of());
    }

    // ===== ToolCallback interface =====

    @Override
    public ToolDefinition getToolDefinition() { return toolDefinition; }

    @Override
    public String call(String toolInput) { return call(toolInput, null); }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long startTime = System.currentTimeMillis();
        String traceId = extractTraceId(toolContext);
        log.info("[L2GraphTool] call() START | tool={} | traceId={} | input={}", toolName, traceId, toolInput);

        try {
            // 1. Parse input
            Map<String, Object> inputs = parseToolInput(toolInput);
            String actualInput = (String) inputs.getOrDefault("user_input", "");

            // 2. Security checks
            for (L2SecurityCheck check : securityChecks) {
                SecurityCheckResult result = check.check(SecurityCheckContext.builder()
                    .domain(extractDomainFromToolName()).toolName(toolName)
                    .sessionId(traceId).userInput(toolInput).parsedParams(inputs).build());
                if (!result.isPassed()) {
                    return "安全检查未通过: " + result.getMessage();
                }
            }

            // 3. Resume or new?
            String pendingL2ThreadId = readPendingL2ThreadId(toolContext);
            boolean isResume = pendingL2ThreadId != null && !pendingL2ThreadId.isEmpty();
            String l2ThreadId;
            reactor.core.publisher.Flux<StreamChunk> resultFlux;

            if (isResume) {
                l2ThreadId = pendingL2ThreadId;
                String userRawInput = readUserRawInput(toolContext, actualInput);
                log.info("[L2GraphTool] RESUMING via GES | tool={} | threadId={} | userInput={}", toolName, l2ThreadId, userRawInput);
                clearPendingInExtraState(toolContext);
                resultFlux = graphExecutionEngine.resumeGraph(l2Graph, toolName, userRawInput, l2ThreadId, null);
            } else {
                l2ThreadId = traceId + "-" + toolName + "-" + System.currentTimeMillis();
                log.info("[L2GraphTool] NEW via GES | tool={} | threadId={}", toolName, l2ThreadId);
                Map<String, Object> gesInput = new HashMap<>();
                gesInput.put("messages", actualInput);
                gesInput.put("_latestUserInput", actualInput);
                gesInput.put("_question", null);
                resultFlux = graphExecutionEngine.executeGraph(l2Graph, toolName, gesInput, l2ThreadId);
            }

            // 4. Block and get terminal WorkflowOutput
            WorkflowOutput output = resultFlux
                .filter(StreamChunk::isTerminal)
                .last()
                .map(StreamChunk::toWorkflowOutput)
                .block();

            // 5. Process result
            String result = processOutput(output, toolContext, l2ThreadId);
            log.info("[L2GraphTool] call() END | tool={} | elapsed={}ms | resume={}", toolName, System.currentTimeMillis() - startTime, isResume);
            return result;

        } catch (Exception e) {
            log.error("[L2GraphTool] call() FAILED | tool={} | error={}", toolName, e.getMessage(), e);
            return "工具调用失败: " + e.getMessage();
        }
    }

    private String processOutput(WorkflowOutput output, ToolContext toolContext, String l2ThreadId) {
        if (output == null) return "子图执行完成（无结果）";

        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);

        if (output.getStatus() == com.mobileagent.app.data.WorkflowStatus.INTERRUPTED) {
            String question = output.getQuestion() != null ? output.getQuestion() : "请提供更多信息以继续操作";
            log.info("[L2GraphTool] L2 INTERRUPT: question={}, l2ThreadId={}", question, l2ThreadId);
            if (extraState != null) {
                extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);
                extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "L2_INTERRUPT");
                extraState.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
                extraState.put(OrchestrationStateKeys.L2_PENDING_THREAD_ID, l2ThreadId);
            }
            return "需要用户输入: " + question;
        }

        // Normal completion
        if (extraState != null) {
            extraState.put(OrchestrationStateKeys.L2_PENDING_THREAD_ID, "");
            extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");
        }
        String content = output.getContent();
        return (content != null && !content.isEmpty()) ? content : "子图执行完成";
    }

    private void clearPendingInExtraState(ToolContext toolContext) {
        ToolContextHelper.getStateForUpdate(toolContext).ifPresent(es -> es.put(OrchestrationStateKeys.L2_PENDING_THREAD_ID, ""));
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
        inputs.put("messages", List.of(new UserMessage(actualInput)));
        log.info("[L2GraphTool] parseToolInput: actualInput={}", actualInput);
        return inputs;
    }

    private String extractTraceId(ToolContext toolContext) {
        if (toolContext == null) return "unknown";
        return ToolContextHelper.getConfig(toolContext).flatMap(RunnableConfig::threadId).orElse("no-thread");
    }

    private String extractDomainFromToolName() {
        if (toolName == null || !toolName.contains("_")) return toolName != null ? toolName.toUpperCase() : "UNKNOWN";
        return toolName.substring(0, toolName.indexOf("_")).toUpperCase();
    }

    private String readUserRawInput(ToolContext toolContext, String fallback) {
        if (orchestrationGraphRef == null || orchestrationGraphRef.get() == null) return fallback;
        try {
            String threadId = ToolContextHelper.getConfig(toolContext).flatMap(RunnableConfig::threadId).orElse(null);
            if (threadId == null || threadId.isEmpty()) return fallback;
            var snapshot = orchestrationGraphRef.get().getState(RunnableConfig.builder().threadId(threadId).build());
            if (snapshot == null || snapshot.state() == null) return fallback;
            Object val = snapshot.state().value(OrchestrationStateKeys.LATEST_USER_INPUT).orElse(null);
            if (val != null && !val.toString().isEmpty()) {
                log.info("[L2GraphTool] User raw input from orchestration state: {}", val);
                return val.toString();
            }
        } catch (Exception e) {
            log.warn("[L2GraphTool] Failed to read user raw input: {}", e.getMessage());
        }
        return fallback;
    }

    private String readPendingL2ThreadId(ToolContext toolContext) {
        if (orchestrationGraphRef == null || orchestrationGraphRef.get() == null) return null;
        try {
            String threadId = ToolContextHelper.getConfig(toolContext).flatMap(RunnableConfig::threadId).orElse(null);
            if (threadId == null || threadId.isEmpty()) return null;
            var snapshot = orchestrationGraphRef.get().getState(RunnableConfig.builder().threadId(threadId).build());
            if (snapshot == null || snapshot.state() == null) return null;
            Object val = snapshot.state().value(OrchestrationStateKeys.L2_PENDING_THREAD_ID).orElse(null);
            String pendingId = (val != null) ? val.toString() : null;
            if (pendingId != null && !pendingId.isEmpty()) {
                log.info("[L2GraphTool] Found pending L2 threadId={} from orchestration state", pendingId);
            }
            return pendingId;
        } catch (Exception e) {
            log.warn("[L2GraphTool] Failed to read pending L2 threadId: {}", e.getMessage());
            return null;
        }
    }

    public CompiledGraph getL2Graph() { return l2Graph; }
    public static String getL2FluxKey() { return OrchestrationStateKeys.L2_FLUX; }
    @Override
    public String toString() { return "L2GraphTool{name='" + toolName + "', via GES}"; }
}
