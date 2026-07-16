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
 * <h3>1. INTERRUPTED 步骤拦截 ask_user 重复调用（始终启用）</h3>
 * <p>当步骤已处于 INTERRUPTED 状态时，ReactAgent 可能不停调用 ask_user，
 * 形成死循环。AskUserTool 缓存返回空字符串，LLM 不理解"停止"。</p>
 *
 * <h3>2. SKILL 步骤拦截 L2 工具调用（可选，skipSkillBlock=true 时禁用）</h3>
 * <p>当使用 SkillPromptAugment 方案（fullContent 直接注入 prompt）时，
 * LLM 已看到完整方法论，不需要拦截 L2 工具。设置 skipSkillBlock=true 禁用。</p>
 */
@Slf4j
public class SkillStepToolInterceptor extends ToolInterceptor {

    private final Map<String, String> intentTypeCache;
    private final boolean skipSkillBlock;

    public SkillStepToolInterceptor(Map<String, String> intentTypeCache) {
        this(intentTypeCache, false);
    }

    public SkillStepToolInterceptor(Map<String, String> intentTypeCache, boolean skipSkillBlock) {
        this.intentTypeCache = intentTypeCache != null ? intentTypeCache : Map.of();
        this.skipSkillBlock = skipSkillBlock;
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

        // === 拦截1: ask_user 严格控制 ===
        // ask_user 只在 SKILL 类型步骤且状态为 RUNNING 时放行：
        // - INTERRUPTED → 禁用（防止死循环：步骤已在等用户回答，不要重复问）
        // - L2 步骤（非 SKILL）→ 禁用（L2 有自己的 interrupt 机制，不应该走 ask_user）
        // - SKILL + RUNNING → 放行（ReactAgent 真正需要向用户提问）
        if ("ask_user".equals(toolName)) {
            StepStatus currentStepStatus = readCurrentStepStatus(state);
            String stepIntent = readCurrentStepIntent(state);
            String intentType = stepIntent != null ? intentTypeCache.get(stepIntent) : null;

            if (currentStepStatus == StepStatus.INTERRUPTED) {
                log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on INTERRUPTED step. Already waiting for user answer.");
                return ToolCallResponse.error(
                    request.getToolCallId(),
                    toolName,
                    "当前步骤已在等待用户回答，ask_user 已被禁用。不要再调用 ask_user，直接输出当前分析结果即可。"
                );
            }

            if (!"SKILL".equals(intentType)) {
                log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on non-SKILL step (intentType={}). L2 steps use their own interrupt mechanism.", intentType);
                return ToolCallResponse.error(
                    request.getToolCallId(),
                    toolName,
                    "当前步骤不是 SKILL 类型，ask_user 不可用。L2 步骤使用子图内部的问答机制，不要调用 ask_user。请使用对应的功能工具完成任务。"
                );
            }

            // SKILL + RUNNING → 放行
            return handler.call(request);
        }

        // === 拦截2: SKILL 步骤调用 L2 工具（可选，SkillPromptAugment 方案时跳过） ===
        if (skipSkillBlock) {
            return handler.call(request);
        }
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
        log.warn("[SkillStepToolInterceptor] BLOCKED: SKILL step intent={} tried to call tool={}. Returning error.",
            stepIntent, toolName);

        return ToolCallResponse.error(
            request.getToolCallId(),
            toolName,
            "工具 " + toolName + " 已被禁用，无法调用。当前步骤是 SKILL 类型，技能方法论已在输入中提供。"
                + "请直接基于已有数据和方法论输出分析结果。不要再重试 " + toolName + "。"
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
