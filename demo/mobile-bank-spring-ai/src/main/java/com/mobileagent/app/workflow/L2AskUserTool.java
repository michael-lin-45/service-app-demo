package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/**
 * L2AskUserTool — L2 子图内 ReactAgent 向用户提问的工具 (StateAwareToolCallback)
 *
 * <p>当 ReactAgent 节点（如基金推荐、风险评估）执行过程中需要用户输入
 * （如"请选择基金""请输入金额""请确认购买"），ReactAgent 调用此工具
 * → 写 {@code _question} + {@code _paramName} 到 L2 子图 OverAllState
 * → {@link L2QuestionHook} (BEFORE_MODEL) 检测到 {@code _question} 非空
 * → 设 {@code jump_to=JumpTo.end} 终止 ReactAgent 循环。
 *
 * <h3>与编排层 AskUserTool 的区别</h3>
 * <ul>
 *   <li><b>写入 L2 子图状态键</b>：{@code _question}、{@code _paramName}（L2 子图 OverAllState 的键），
 *       而非编排层的 {@code WAITING_QUESTION}、{@code ORCH_STATUS} 等</li>
 *   <li><b>不写编排层键</b>：不写 {@code ORCH_STATUS}、{@code INTERRUPTION_REASON}、{@code WAITING_STEP_ID}，
 *       这些是编排层（conditionCheckNode / L2GraphTool）的职责，由 L2GraphTool.processOutput() 统一处理</li>
 *   <li><b>无编排依赖</b>：不需要 OrchestrationStateAccessor 或 StepResultSinkRegistry，
 *       因为 L2 子图内不涉及 traceId / stepId / SSE 下沉</li>
 * </ul>
 *
 * <h3>状态写入机制</h3>
 * <p>与编排层 AskUserTool 相同，通过 {@link ToolContextHelper#getStateForUpdate} 写入。
 * 不同的是此处写入的是 <b>L2 子图的 OverAllState</b>（ReactAgent 作为 L2 子图节点执行时，
 * ToolContext 携带的是 L2 子图的状态上下文），而非编排图的 OverAllState。
 *
 * <h3>中断传播</h3>
 * <p>L2 子图执行完毕（ReactAgent 被 L2QuestionHook 终止）后，L2GraphTool.processOutput() 读取
 * L2 输出的 {@code _question}，将其转换为编排层的 {@code WAITING_QUESTION}，
 * conditionCheckNode 检测到后标记步骤 INTERRUPTED。与本工具写入 L2 {@code _question} 的路径一致。
 *
 * <h3>终止机制</h3>
 * <p>{@link L2QuestionHook} (BEFORE_MODEL) 检测 {@code _question} 非空 → 设 {@code jump_to=JumpTo.end}
 * → ReactAgent 终止。框架保证 extraState（本工具写入的 {@code _question}）在下一节点前合并到 OverAllState。
 */
@Slf4j
public class L2AskUserTool implements StateAwareToolCallback {

    private static final String DEFAULT_INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "question": {
              "type": "string",
              "description": "向用户提问的问题"
            },
            "paramName": {
              "type": "string",
              "description": "当前缺失的参数名，用于路由跟踪（可选）"
            }
          },
          "required": ["question"]
        }
        """;

    private static final String TOOL_NAME = "l2_ask_user";
    private static final String TOOL_DESCRIPTION =
        "向用户提问以获取必要信息。当你需要用户输入才能继续执行时调用此工具。";

    private final ToolDefinition toolDefinition;

    /** 默认 paramName — ReactAgent 模式下无 paramRouter 路由，用此占位值 */
    private static final String DEFAULT_PARAM_NAME = "ASKED_BY_AGENT";

    public L2AskUserTool() {
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description(TOOL_DESCRIPTION)
            .inputSchema(DEFAULT_INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 1. 解析 question 和 paramName
        ParsedInput parsed = parseInput(toolInput);
        String question = parsed.question();
        if (question == null || question.isEmpty()) {
            question = "请提供更多信息以继续操作";
        }
        String paramName = parsed.paramName() != null && !parsed.paramName().isEmpty()
            ? parsed.paramName() : DEFAULT_PARAM_NAME;

        log.info("[L2AskUserTool] Asking user: question={}, paramName={}", question, paramName);

        // 2. 写 _question + _paramName 到 L2 子图 OverAllState
        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        if (extraState != null) {
            extraState.put("_question", question);
            extraState.put("_paramName", paramName);
            log.info("[L2AskUserTool] Wrote _question to L2 state: question={}, paramName={}",
                question, paramName);
        } else {
            log.warn("[L2AskUserTool] No extraState available — _question not written. " +
                "Tool context may not support state updates.");
        }

        // 3. 返回显式停止信号 — 告诉 LLM 停止调用工具，等待用户回答
        return "INTERRUPT: 需要用户回答问题后才能继续。问题: " + question
            + "\n请停止当前执行，等待用户回答。";
    }

    // ==================== Helper Methods ====================

    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    private record ParsedInput(String question, String paramName) {}

    private ParsedInput parseInput(String toolInput) {
        if (toolInput == null || toolInput.isEmpty()) {
            return new ParsedInput(null, null);
        }

        // JSON 解析
        if (toolInput.startsWith("{")) {
            try {
                Map<String, Object> parsed = OBJECT_MAPPER.readValue(toolInput,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                Object question = parsed.get("question");
                Object paramName = parsed.get("paramName");
                return new ParsedInput(
                    question != null ? question.toString() : null,
                    paramName != null ? paramName.toString() : null);
            } catch (Exception e) {
                log.debug("[L2AskUserTool] Non-JSON input, using as-is");
            }
        }

        // 回退：整个输入作为 question
        return new ParsedInput(toolInput, null);
    }

    @Override
    public String toString() { return "L2AskUserTool{name='l2_ask_user'}"; }
}
