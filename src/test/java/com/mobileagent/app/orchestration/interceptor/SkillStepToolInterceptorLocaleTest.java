package com.mobileagent.app.orchestration.interceptor;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallExecutionContext;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** F18：ask_user 拦截文案按请求级 locale 选择；中文原文逐字保留；错误码语义不变。 */
class SkillStepToolInterceptorLocaleTest {

    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uf900-\\ufaff]");

    @AfterEach
    void clearTurn() {
        TurnContext.bindCurrent(null);
    }

    @Test
    void interruptedStepBlocksWithEnglishMessageForEnglishTurn() {
        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));

        ToolCallResponse response = intercept("en-US", "t-en", StepStatus.INTERRUPTED, "BILL_QUERY");

        assertThat(response.isError()).isTrue();
        assertThat(messageOf(response)).isEqualTo(SkillStepToolInterceptor.INTERRUPTED_BLOCKED_EN);
        assertThat(CJK.matcher(messageOf(response)).find()).isFalse();
    }

    @Test
    void interruptedStepKeepsVerbatimChineseMessageForChineseTurn() {
        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));

        ToolCallResponse response = intercept("zh-CN", "t-zh", StepStatus.INTERRUPTED, "BILL_QUERY");

        assertThat(response.isError()).isTrue();
        assertThat(messageOf(response)).isEqualTo(
            "当前步骤已在等待用户回答，ask_user 已被禁用。不要再调用 ask_user，直接输出当前分析结果即可。");
    }

    @Test
    void nonSkillStepBlocksWithLocaleSpecificMessage() {
        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        ToolCallResponse english = intercept("en-US", "t-en", StepStatus.RUNNING, "BILL_QUERY");
        assertThat(messageOf(english)).isEqualTo(SkillStepToolInterceptor.NON_SKILL_BLOCKED_EN);
        assertThat(CJK.matcher(messageOf(english)).find()).isFalse();

        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));
        ToolCallResponse chinese = intercept("zh-CN", "t-zh", StepStatus.RUNNING, "BILL_QUERY");
        assertThat(messageOf(chinese)).isEqualTo(
            "当前步骤不是 SKILL 类型，ask_user 不可用。L2 步骤使用子图内部的问答机制，不要调用 ask_user。请使用对应的功能工具完成任务。");
    }

    @Test
    void missingTurnContextDefaultsToChineseMessage() {
        ToolCallResponse response = intercept(null, "t-none", StepStatus.INTERRUPTED, "BILL_QUERY");

        assertThat(messageOf(response)).isEqualTo(SkillStepToolInterceptor.INTERRUPTED_BLOCKED_ZH);
    }

    @Test
    void runningSkillStepStillDelegatesToHandler() {
        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));

        ToolCallResponse response = intercept("en-US", "t-en", StepStatus.RUNNING, "WEALTH_PLANNING_REPORT");

        assertThat(response.isError()).isFalse();
        assertThat(response.getResult()).isEqualTo("delegated");
    }

    /** ToolCallResponse.error prefixes the payload with "Error: "; compare the payload itself. */
    private static String messageOf(ToolCallResponse response) {
        String result = response.getResult();
        return result.startsWith("Error: ") ? result.substring("Error: ".length()) : result;
    }

    private static ToolCallResponse intercept(String locale, String turnId,
                                               StepStatus status, String intent) {
        OrchestrationStep step = new OrchestrationStep();
        step.setStepId("s-0");
        step.setIntent(intent);
        step.setStatus(status);
        OverAllState state = new OverAllState(Map.of(
            OrchestrationStateKeys.WAITING_STEP_ID, "s-0",
            OrchestrationStateKeys.STEPS, List.of(step)));

        ToolCallRequest request = ToolCallRequest.builder()
            .toolName("ask_user")
            .arguments("{}")
            .toolCallId("call-1")
            .context(Map.of())
            .executionContext(new ToolCallExecutionContext(
                RunnableConfig.builder().threadId(turnId).build(), state))
            .build();

        return interceptor().interceptToolCall(request,
            ignored -> ToolCallResponse.of("call-1", "ask_user", "delegated"));
    }

    private static SkillStepToolInterceptor interceptor() {
        SubGraphProperties props = new SubGraphProperties();
        SubGraphConfigProps query = new SubGraphConfigProps();
        query.setName("BILL_QUERY");
        query.setIntentType("QUERY");
        SubGraphConfigProps skill = new SubGraphConfigProps();
        skill.setName("WEALTH_PLANNING_REPORT");
        skill.setIntentType("SKILL");
        props.setIntents(List.of(query, skill));
        return new SkillStepToolInterceptor(new StepTypeResolver(props));
    }
}
