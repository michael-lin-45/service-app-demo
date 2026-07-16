package com.mobileagent.app.orchestration.interceptor;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/**
 * SkillStepToolInterceptor — 两重拦截：
 *
 * <h3>1. SKILL 步骤拦截 L2 工具调用</h3>
 * <p>ReactAgent 的工具列表同时包含 L2 工具和 read_skill。SKILL 步骤时，LLM 倾向于
 * 调用名字匹配任务的 L2 工具（如 wealth_consult），忽略 user message 中的 SKILL 执行指令。
 * 即使 L2GraphTool guard 返回错误消息，LLM 也只是重试同一个工具，形成死循环。</p>
 * <p>拦截策略：当 intentType=SKILL 且工具名不是 read_skill/ask_user 时，返回 error。</p>
 *
 * <h3>2. INTERRUPTED 步骤拦截 ask_user 重复调用</h3>
 * <p>当步骤已处于 INTERRUPTED 状态（等待用户回答）时，ReactAgent 可能不停调用 ask_user
 * 重问同一个问题，形成死循环。AskUserTool 的缓存机制返回空字符串，但 LLM 不理解"停止"。</p>
 * <p>拦截策略：当步骤已 INTERRUPTED 且工具是 ask_user 时，返回 error 告知 LLM "已等待用户回答，不要再调用 ask_user"。</p>
 */
@Slf4j
public class SkillStepToolInterceptor extends ToolInterceptor {

    private final Map<String, String> intentTypeCache;

    public SkillStepToolInterceptor(Map<String, String> intentTypeCache) {
        this.intentTypeCache = intentTypeCache != null ? intentTypeCache : Map.of();
    }

    @Override
    public String getName() {
        return "SkillStepToolInterceptor";
    }

    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        String toolName = request.getToolName();

        // 从 executionContext 读取 state
        var executionCtx = request.getExecutionContext();
        if (executionCtx.isEmpty()) {
            return handler.call(request);
        }

        OverAllState state = executionCtx.get().state();

        // === 拦截1: INTERRUPTED 步骤的 ask_user 重复调用 ===
        if ("ask_user".equals(toolName)) {
            StepStatus currentStepStatus = readCurrentStepStatus(state);
            if (currentStepStatus == StepStatus.INTERRUPTED) {
                log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user called on already INTERRUPTED step. Returning error to stop loop.");
                return ToolCallResponse.error(
                    request.getToolCallId(),
                    toolName,
                    "当前步骤已在等待用户回答，ask_user 已被禁用。不要再调用 ask_user，直接输出当前分析结果即可。"
                );
            }
            // 非 INTERRUPTED 步骤的 ask_user 正常放行
            return handler.call(request);
        }

        // === 拦截2: SKILL 步骤调用 L2 工具 ===
        // read_skill 始终放行
        if ("read_skill".equals(toolName)) {
            return handler.call(request);
        }

        String stepIntent = readCurrentStepIntent(state);
        if (stepIntent == null) {
            return handler.call(request);
        }

        String intentType = intentTypeCache.get(stepIntent);
        if (!"SKILL".equals(intentType)) {
            return handler.call(request);
        }

        // SKILL 步骤调用了非 read_skill/ask_user 工具 → 拦截，返回 error
        log.warn("[SkillStepToolInterceptor] BLOCKED: SKILL step intent={} tried to call tool={}. Returning error to force read_skill.",
            stepIntent, toolName);

        return ToolCallResponse.error(
            request.getToolCallId(),
            toolName,
            "工具 " + toolName + " 已被禁用，无法调用。当前步骤任务名=\"" + stepIntent
                + "\"，与 Available Skills 中的技能同名。请立即调用 read_skill(\"" + stepIntent
                + "\") 获取方法论。不要再重试 " + toolName + "，它不会被解禁。"
        );
    }

    /**
     * 从 OverAllState 读取当前步骤的状态（StepStatus）。
     * 优先读 WAITING_STEP_ID（interrupt 步骤），否则读 CURRENT_STEP_INDEX。
     */
    private StepStatus readCurrentStepStatus(OverAllState state) {
        // 优先：WAITING_STEP_ID
        String waitingStepId = state.value(OrchestrationStateKeys.WAITING_STEP_ID, "");
        if (waitingStepId != null && !waitingStepId.isEmpty()) {
            StepStatus status = findStepStatus(state, waitingStepId);
            if (status != null) return status;
        }

        // 其次：CURRENT_STEP_INDEX
        int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
        if (currentIdx < 0) return null;

        List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (steps != null && currentIdx < steps.size()) {
            Object stepObj = steps.get(currentIdx);
            if (stepObj instanceof OrchestrationStep step) {
                return step.getStatus();
            }
        }
        return null;
    }

    /**
     * 从 OverAllState 读取当前步骤的 intent。
     * 优先读 WAITING_STEP_ID（interrupt 步骤），否则读 CURRENT_STEP_INDEX。
     */
    private String readCurrentStepIntent(OverAllState state) {
        // 优先：WAITING_STEP_ID
        String waitingStepId = state.value(OrchestrationStateKeys.WAITING_STEP_ID, "");
        if (waitingStepId != null && !waitingStepId.isEmpty()) {
            String intent = findStepIntent(state, waitingStepId);
            if (intent != null) return intent;
        }

        // 其次：CURRENT_STEP_INDEX
        int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
        if (currentIdx < 0) return null;

        List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (steps != null && currentIdx < steps.size()) {
            Object stepObj = steps.get(currentIdx);
            if (stepObj instanceof OrchestrationStep step) {
                return step.getIntent();
            }
        }
        return null;
    }

    private String findStepIntent(OverAllState state, String stepId) {
        List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (steps != null) {
            for (Object obj : steps) {
                if (obj instanceof OrchestrationStep step && stepId.equals(step.getStepId())) {
                    return step.getIntent();
                }
            }
        }
        return null;
    }

    private StepStatus findStepStatus(OverAllState state, String stepId) {
        List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (steps != null) {
            for (Object obj : steps) {
                if (obj instanceof OrchestrationStep step && stepId.equals(step.getStepId())) {
                    return step.getStatus();
                }
            }
        }
        return null;
    }
}
