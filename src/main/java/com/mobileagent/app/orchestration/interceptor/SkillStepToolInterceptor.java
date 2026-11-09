package com.mobileagent.app.orchestration.interceptor;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * SkillStepToolInterceptor — ask_user 使用控制：
 *
 * <h3>1a. INTERRUPTED 步骤禁用 ask_user（defense-in-depth）</h3>
 * <p>当步骤已处于 INTERRUPTED 状态时，ReactAgent 可能不停调用 ask_user，
 * 形成死循环。WaitingUserHook 是主防线（BEFORE_MODEL 层阻止 ReactAgent 进入循环），
 * 此拦截是兜底（ToolInterceptor 层阻止 ask_user 执行），覆盖 hook 失败 /
 * jump_to 时序窗口 / ORCH_STATUS 同步延迟等边界情况。</p>
 *
 * <h3>1b. 非 SKILL 步骤禁用 ask_user</h3>
 * <p>L2 步骤（BILL_QUERY/TRANSFER 等）有自己的 interrupt 机制（L2GraphTool 内部），
 * 不应该走 ask_user 路径，否则两套中断机制冲突导致状态混乱。</p>
 *
 * <p>SKILL 步骤禁用 L2 工具的逻辑由 L2GraphTool 内部守卫处理，不在此拦截器中。</p>
 */
@Slf4j
public class SkillStepToolInterceptor extends ToolInterceptor {

    private final StepTypeResolver stepTypeResolver;

    /** 工具被拦截时的返回文案：中文原文逐字保留，英文按请求级 locale 选择（F18）。 */
    static final String INTERRUPTED_BLOCKED_ZH =
        "当前步骤已在等待用户回答，ask_user 已被禁用。不要再调用 ask_user，直接输出当前分析结果即可。";
    static final String INTERRUPTED_BLOCKED_EN =
        "The current step is already waiting for the user's answer; ask_user is disabled. "
            + "Do not call ask_user again — output the current analysis result directly.";
    static final String NON_SKILL_BLOCKED_ZH =
        "当前步骤不是 SKILL 类型，ask_user 不可用。L2 步骤使用子图内部的问答机制，不要调用 ask_user。请使用对应的功能工具完成任务。";
    static final String NON_SKILL_BLOCKED_EN =
        "The current step is not a SKILL step, so ask_user is unavailable. "
            + "L2 steps use the sub-graph's own question flow; do not call ask_user. "
            + "Use the corresponding feature tool to complete the task.";

    public SkillStepToolInterceptor(StepTypeResolver stepTypeResolver) {
        this.stepTypeResolver = stepTypeResolver;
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

            if (currentStepStatus == StepStatus.INTERRUPTED) {
                log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on INTERRUPTED step. Already waiting for user answer.");
                return ToolCallResponse.error(
                    request.getToolCallId(),
                    toolName,
                    blockMessage(INTERRUPTED_BLOCKED_ZH, INTERRUPTED_BLOCKED_EN)
                );
            }

            if (stepTypeResolver.resolve(stepIntent) != StepType.SKILL) {
                log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on non-SKILL step (intent={}). L2 steps use their own interrupt mechanism.", stepIntent);
                return ToolCallResponse.error(
                    request.getToolCallId(),
                    toolName,
                    blockMessage(NON_SKILL_BLOCKED_ZH, NON_SKILL_BLOCKED_EN)
                );
            }

            // SKILL + RUNNING → 放行
            return handler.call(request);
        }

        // 非 ask_user 工具 → 不拦截，直接放行
        return handler.call(request);
    }

    /**
     * 按请求级 locale 选择工具返回文案；中文原文保留为 zh 分支（F18）。
     */
    static String blockMessage(String chinese, String english) {
        return com.mobileagent.app.i18n.AppLocale.isEnglish(
            com.mobileagent.app.i18n.TurnContext.locale()) ? english : chinese;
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

        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (currentIdx < steps.size()) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, currentIdx).orElse(null);
            if (step != null) {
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

        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        if (currentIdx < steps.size()) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, currentIdx).orElse(null);
            if (step != null) {
                return step.getIntent();
            }
        }
        return null;
    }

    private String findStepIntent(OverAllState state, String stepId) {
        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        return StepFinder.findById(steps, stepId)
            .map(OrchestrationStep::getIntent)
            .orElse(null);
    }

    private StepStatus findStepStatus(OverAllState state, String stepId) {
        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        return StepFinder.findById(steps, stepId)
            .map(OrchestrationStep::getStatus)
            .orElse(null);
    }
}
