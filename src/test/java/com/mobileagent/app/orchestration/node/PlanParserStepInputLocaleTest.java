package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** F15：英文轮步骤输入规范化；中文轮逐字保留，路由与意图不变。 */
class PlanParserStepInputLocaleTest {

    private static int cjkCount(String text) {
        return text == null ? 0 : (int) text.chars()
                .filter(c -> (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF))
                .count();
    }

    private PlanParser parser() {
        var resolver = mock(StepTypeResolver.class);
        when(resolver.resolve(anyString())).thenReturn(StepType.SKILL);
        return new PlanParser(resolver);
    }

    private String plan(String description, String rewrittenInput) {
        return "{\"steps\":[{\"index\":0,\"domain\":\"WEALTH\",\"intent\":\"WEALTH_RECOMMEND\","
                + "\"description\":\"" + description + "\",\"rewrittenInput\":\"" + rewrittenInput + "\"}]}";
    }

    private OrchestrationStep parse(String json, String locale) {
        List<OrchestrationStep> steps = parser().parsePlanIntoSteps(
                new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN, json,
                        OrchestrationStateKeys.TURN_LOCALE, locale)));
        return steps.get(0);
    }

    @Test
    void englishTurnUsesEnglishDescriptionWhenRewriteIsChinese() {
        var step = parse(plan("Recommend new-energy wealth products", "推荐新能源理财产品"), "en-US");

        assertThat(step.getIntent()).isEqualTo("WEALTH_RECOMMEND");
        assertThat(step.getRewrittenInput()).isEqualTo("Recommend new-energy wealth products");
        assertThat(cjkCount(step.getRewrittenInput())).isZero();
    }

    @Test
    void englishTurnFallsBackToIntentLabelWhenDescriptionIsChinese() {
        var step = parse(plan("推荐新能源理财产品", "推荐新能源理财产品"), "en-US");

        assertThat(step.getIntent()).isEqualTo("WEALTH_RECOMMEND");
        assertThat(step.getRewrittenInput()).isEqualTo("Recommend wealth products");
    }

    @Test
    void chineseTurnKeepsOriginalRewrite() {
        var step = parse(plan("推荐新能源理财产品", "推荐新能源理财产品"), "zh-CN");

        assertThat(step.getRewrittenInput()).isEqualTo("推荐新能源理财产品");
    }

    @Test
    void englishTurnKeepsUserSuppliedMachineValues() {
        var step = parse(plan("Query account balance", "Query account balance"), "en-US");

        assertThat(step.getRewrittenInput()).isEqualTo("Query account balance");
    }
}
