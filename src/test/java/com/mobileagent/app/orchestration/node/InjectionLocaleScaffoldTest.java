package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** F13/F12：英文轮注入骨架（前序结果、历史摘要、同意图步骤上下文、SKILL 执行指令）0 汉字；中文逐字保留。 */
class InjectionLocaleScaffoldTest {

    private static int cjkCount(String text) {
        return text == null ? 0 : (int) text.chars()
                .filter(c -> (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF))
                .count();
    }

    private StepInputEnricher enricher(MemorySessionStateStoreAdapter store, SubGraphProperties routing,
                                       Map<String, SkillRegistry> registries) {
        return new StepInputEnricher(null, store, new OrchestrationProperties(), routing, registries);
    }

    private SubGraphProperties routing(String intent, String skillName) {
        var config = mock(SubGraphProperties.SubGraphConfigProps.class);
        when(config.getName()).thenReturn(intent);
        when(config.getSkillName()).thenReturn(skillName);
        var routing = mock(SubGraphProperties.class);
        when(routing.getIntents()).thenReturn(List.of(config));
        return routing;
    }

    @Test
    void priorStepResultsEnglishScaffoldHasNoChinese() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var step = new OrchestrationStep();
        step.setStepId("s-1");
        step.setIntent("BILL_ACCOUNT_QUERY");
        step.setStepType(StepType.L2);
        step.setStatus(StepStatus.PENDING);
        var state = new OverAllState(Map.of(OrchestrationStateKeys.STEP_RESULTS, Map.of("s-0", "balance=100")));

        String english = enricher(store, routing(null, null), Map.of())
                .enrichWithPriorStepResults(state, step, "Query my balance", true);
        String chinese = enricher(store, routing(null, null), Map.of())
                .enrichWithPriorStepResults(state, step, "查询我的余额", false);

        assertThat(english).contains("[Prior Step Results", "Resolve such references");
        assertThat(cjkCount(english)).isZero();
        assertThat(chinese).contains("【前序步骤结果", "你必须根据以下结果将输入中的指代解析为具体数值后再调用工具");
    }

    @Test
    void memoryHistoryEnglishHeaderAndNoChinese() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        when(store.formatRecentItems(eq("s-1"), anyInt(), eq(true))).thenReturn("User: hello");
        when(store.formatRecentItems(eq("s-1"), anyInt(), eq(false))).thenReturn("用户: 你好");

        String english = enricher(store, routing(null, null), Map.of())
                .enrichWithMemoryHistory("s-1", "Answer: Balanced", true);
        String chinese = enricher(store, routing(null, null), Map.of())
                .enrichWithMemoryHistory("s-1", "回答：稳健", false);

        assertThat(english).contains("[Conversation History Summary", "User: hello");
        assertThat(cjkCount(english)).isZero();
        assertThat(chinese).contains("【对话历史摘要", "用户: 你好");
    }

    @Test
    void sameIntentCompletedStepContextIsLocalised() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var completed = new OrchestrationStep();
        completed.setStepId("s-0");
        completed.setIntent("WEALTH_RECOMMEND");
        completed.setStatus(StepStatus.COMPLETED);
        completed.setRewrittenInput("Recommend new-energy wealth products");
        var current = new OrchestrationStep();
        current.setStepId("s-1");
        current.setIntent("WEALTH_RECOMMEND");
        current.setStatus(StepStatus.PENDING);

        String english = enricher(store, routing(null, null), Map.of())
                .enrichWithCompletedStepContext(List.of(completed, current), current, "Confirm the fund", true);
        String chinese = enricher(store, routing(null, null), Map.of())
                .enrichWithCompletedStepContext(List.of(completed, current), current, "确认基金", false);

        assertThat(english).contains("[Completed-Step Context for the Same Intent", "- Completed step 1:");
        assertThat(cjkCount(english)).isZero();
        assertThat(chinese).contains("【同意图已完成步骤上下文", "- 已完成步骤1:");
    }

    @Test
    void priorStepInternalEnumIsProjectedForEnglishOnly() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var step = new OrchestrationStep();
        step.setStepId("s-1");
        step.setIntent("BILL_ACCOUNT_QUERY");
        step.setStepType(StepType.L2);
        step.setStatus(StepStatus.PENDING);
        var state = new OverAllState(Map.of(OrchestrationStateKeys.STEP_RESULTS,
                Map.of("s-0", "WEALTH_RECOMMEND: riskLevel=稳健")));

        String english = enricher(store, routing(null, null), Map.of())
                .enrichWithPriorStepResults(state, step, "Show my balance", true);
        String chinese = enricher(store, routing(null, null), Map.of())
                .enrichWithPriorStepResults(state, step, "查询我的余额", false);

        assertThat(english).contains("s-0: WEALTH_RECOMMEND: riskLevel=Balanced");
        assertThat(cjkCount(english)).isZero();
        assertThat(chinese).contains("s-0: WEALTH_RECOMMEND: riskLevel=稳健");
    }

    @Test
    void skillInstructionForAccountAssetAnalysisIsEnglishAndZeroChinese() {
        var step = new OrchestrationStep();
        step.setDomain("BILL");
        step.setIntent("ACCOUNT_ASSET_ANALYSIS");
        step.setStepType(StepType.SKILL);
        var registry = FileSystemSkillRegistry.builder().projectSkillsDirectory("skills/bill").build();
        var enricher = enricher(mock(MemorySessionStateStoreAdapter.class),
                routing("ACCOUNT_ASSET_ANALYSIS", "account-asset-analysis"), Map.of("BILL", registry));

        String english = enricher.buildSkillInstruction(
                new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "en-US")), step);
        String chinese = enricher.buildSkillInstruction(
                new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "zh-CN")), step);

        assertThat(english).contains("[SKILL Execution Instruction]", "Account Asset Analysis Skill",
                "Skill Methodology START", "Skill Methodology END");
        assertThat(cjkCount(english)).isZero();
        assertThat(chinese).contains("【SKILL执行指令】", "账户资产综合分析技能", "技能方法论 START");
    }
}
