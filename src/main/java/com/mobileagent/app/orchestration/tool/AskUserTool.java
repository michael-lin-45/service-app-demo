package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/**
 * AskUserTool — Skill 步骤向用户提问的工具 (StateAwareToolCallback)
 *
 * <p>当 Skill 执行过程中需要用户输入（如"您的投资经验？"），
 * ReactAgent 调用此工具 → 写 WAITING_QUESTION 到编排图状态
 * → conditionCheckNode 检测到 → 标记步骤 INTERRUPTED → 等待用户回答
 *
 * <h3>与 L2GraphTool 的中断机制完全一致</h3>
 * <ul>
 *   <li>L2GraphTool: L2 子图 ask 节点 → 返回 INTERRUPTED → L2GraphTool.processOutput() 写 WAITING_QUESTION</li>
 *   <li>AskUserTool: ReactAgent 直接调用 → 写 WAITING_QUESTION</li>
 *   <li>conditionCheckNode 统一处理两种来源，不区分</li>
 * </ul>
 *
 * <h3>状态写入机制</h3>
 * <p>与 L2GraphTool 相同，通过 {@link ToolContextHelper#getStateForUpdate} 写入 WAITING_QUESTION。
 * L2GraphTool 已验证此机制能正确传播到编排图 OverAllState，conditionCheckNode 可读取。
 *
 * <h3>终止机制</h3>
 * <p>WaitingUserHook (BEFORE_MODEL) 检测 ORCH_STATUS=WAITING_USER → 设 jump_to=JumpTo.end
 * → ReactAgent 终止。无需 interruptCache——框架保证 extraState 在下一节点前合并到 OverAllState。
 *
 * <h3>恢复流程</h3>
 * <p>用户回答后，步骤从 INTERRUPTED 恢复为 RUNNING，
 * StepPreparator 的 enrichWithMemoryHistory() + waitingQuestion 注入对话历史摘要，
 * 确保 ReactAgent 知道之前问了什么，不会重复提问。
 */
@Slf4j
public class AskUserTool implements StateAwareToolCallback {

    private static final String DEFAULT_INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "question": {
              "type": "string",
              "description": "向用户提问的问题"
            }
          },
          "required": ["question"]
        }
        """;

    private static final String TOOL_NAME = "ask_user";
    private static final String TOOL_DESCRIPTION = "向用户提问以获取必要信息。当你需要用户输入才能继续执行时调用此工具。";

    private final ToolDefinition toolDefinition;
    private final OrchestrationStateAccessor accessor;
    private final StepResultSinkRegistry sinkRegistry;

    public AskUserTool(OrchestrationStateAccessor accessor,
                       StepResultSinkRegistry sinkRegistry) {
        this.accessor = accessor;
        this.sinkRegistry = sinkRegistry;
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
        // 1. Parse question from input
        String question = parseQuestion(toolInput);
        if (question == null || question.isEmpty()) {
            question = "请提供更多信息以继续操作";
        }

        String traceId = accessor.extractTraceId(toolContext);
        String currentStepId = accessor.readCurrentStepId(toolContext).orElse(null);
        log.info("[AskUserTool] Asking user: question={}, stepId={}, traceId={}", question, currentStepId, traceId);

        // 2. Write WAITING_QUESTION to orchestration graph state — same mechanism as L2GraphTool.processOutput()
        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        if (extraState != null) {
            extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);
            extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "SKILL_INTERRUPT");
            extraState.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());

            // Write WAITING_STEP_ID — same as L2GraphTool, needed by conditionCheckNode
            if (currentStepId != null && !currentStepId.isEmpty()) {
                extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStepId);
            }

            log.info("[AskUserTool] Wrote WAITING_QUESTION to state: question={}, reason=SKILL_INTERRUPT, stepId={}",
                question, currentStepId);
        } else {
            log.warn("[AskUserTool] No extraState available — WAITING_QUESTION not written. Tool context may not support state updates.");
        }

        // 3. Return explicit stop signal for ReactAgent — tells the LLM to stop and wait
        return "INTERRUPT: 需要用户回答问题后才能继续。问题: " + question + "\n请停止当前执行，等待用户回答。";
    }

    // ==================== Helper Methods ====================

    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    private String parseQuestion(String toolInput) {
        if (toolInput == null || toolInput.isEmpty()) return null;

        // Try JSON parse
        if (toolInput.startsWith("{")) {
            try {
                Map<String, Object> parsed = OBJECT_MAPPER.readValue(toolInput,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                Object question = parsed.get("question");
                if (question != null) return question.toString();
            } catch (Exception e) {
                log.debug("[AskUserTool] Non-JSON input, using as-is");
            }
        }

        // Fallback: use entire input as question
        return toolInput;
    }

    @Override
    public String toString() { return "AskUserTool{name='ask_user'}"; }
}
