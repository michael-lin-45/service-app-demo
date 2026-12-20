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

    @Test
    void doesNotTurnAConditionObjectIntoAnUnconditionalStep() {
        String json = """
                {"steps":[{"index":1,"domain":"BILL","intent":"BILL_ACCOUNT_QUERY","condition":null},
                  {"index":2,"domain":"WEALTH","intent":"WEALTH_INTERPRET","dependsOnStepIds":[1],
                   "condition":{"expression":"step1.result.balance > 1000"}}]}
                """;
        var state = new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN, json));
        assertThat(parser().parsePlanIntoSteps(state)).isNull();
        var replan = mock(ReplanExecutor.class);
        when(replan.handleReplanning(state, List.of())).thenReturn(Map.of());
        var preparator = new StepPreparator(parser(), replan, null, null);
        assertThat(preparator.prepareStep(state))
                .containsEntry(OrchestrationStateKeys.ORCH_STATUS, "DONE")
                .doesNotContainKey(OrchestrationStateKeys.STEPS);
    }

    @Test
    void requiresAnExistingSourceForAConditionAndKeepsGenuinelyUnconditionalSteps() {
        String plan = """
                {"steps":[{"index":1,"domain":"BILL","intent":"BILL_ACCOUNT_QUERY","condition":null},
                 {"index":2,"domain":"WEALTH","intent":"WEALTH_INTERPRET","condition":%s,"dependsOnStepIds":%s}]}
                """;
        for (String dependsOn : List.of("[]", "[0]", "[2]", "[99]")) {
            var state = new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN,
                    plan.formatted("\"可用余额>1000元\"", dependsOn)));
            assertThat(parser().parsePlanIntoSteps(state)).as(dependsOn).isNull();
        }
        var supported = new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN,
                plan.formatted("\"可用余额>1000元\"", "[1]")));
        var steps = parser().parsePlanIntoSteps(supported);
        assertThat(steps.get(1).getDependsOnStepIds()).isEqualTo("s-0");
        assertThat(steps.get(1).getCondition()).isEqualTo("可用余额>1000元");
        var unconditional = new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN,
                plan.formatted("null", "[]")));
        assertThat(parser().parsePlanIntoSteps(unconditional)).hasSize(2);
    }

    @Test
    void bindsTheOriginalBalanceThresholdAndRetainsExplicitCurrencyThePlannerOmitted() {
        String cny = "先查询我的人民币可用余额。只有当人民币可用余额大于1000元时，才解读稳利宝稳健版。";
        String usd = "先查询我的可用余额。只有可用余额大于1000美元才解读稳利宝稳健版。";
        String en = "Check the account balance. Explain the product only if my available balance is at least 10,000.25 CNY.";

        assertThat(balancePlan(cny, "\"可用余额>1000元\"", "[1]", "PLANNING").get(1).getCondition())
                .isEqualTo("available balance>1000 CNY");
        assertThat(balancePlan(usd, "\"available balance>1000\"", "[1]", "PLANNING").get(1).getCondition())
                .isEqualTo("available balance>1000 USD");
        assertThat(balancePlan("先查美元可用余额。只有余额大于1000才解读产品。", "\"余额>1000\"", "[1]", "PLANNING")
                .get(1).getCondition()).isEqualTo("available balance>1000 USD");
        assertThat(balancePlan(en, "\"available balance>=10000.25 RMB\"", "[1]", "PLANNING")
                .get(1).getCondition()).isEqualTo("available balance>=10000.25 CNY");
    }

    @Test
    void blocksUnboundBalancePlansAndLeavesOrdinaryPlansAlone() {
        String cny = "只有人民币可用余额大于1万元才解读产品。";
        for (String invalid : List.of("null", "\"available balance>1000 CNY\"", "\"available balance>=10000 CNY\"",
                "\"available balance>10000 USD\"", "\"总余额>10000 CNY\"", "\"step1.balance > 10000\"",
                "{\"expression\":\"available balance>10000 CNY\"}")) {
            assertThat(balancePlan(cny, invalid, "[1]", "PLANNING")).as(invalid).isNull();
        }
        String condition = "\"available balance>10000 CNY\"";
        assertThat(balancePlan(cny, condition, "[1,1]", "PLANNING")).isNull();
        assertThat(balancePlan(cny, condition, "[1]", "REPLANNING")).isNull();
        assertThat(balancePlan("只有人民币可用余额大于10000美元才解读产品。", condition, "[1]", "PLANNING"))
                .isNull();
        assertThat(balancePlan("先查美元可用余额。只有余额大于10000元才解读产品。", condition, "[1]", "PLANNING"))
                .isNull();
        assertThat(balancePlan("如果可用余额充足且没有其他限制才解读产品。", "null", "[]", "PLANNING"))
                .isNull();
        assertThat(balancePlan("查询可用余额，再解读产品。", "null", "[]", "PLANNING")).hasSize(2);
    }

    private List<OrchestrationStep> balancePlan(String request, String condition, String dependency, String status) {
        String plan = """
                {"steps":[{"index":1,"domain":"BILL","intent":"BILL_ACCOUNT_QUERY","condition":null},
                 {"index":2,"domain":"WEALTH","intent":"WEALTH_INTERPRET","condition":%s,"dependsOnStepIds":%s}]}
                """.formatted(condition, dependency);
        return parser().parsePlanIntoSteps(new OverAllState(Map.of(OrchestrationStateKeys.ORCH_PLAN, plan,
                OrchestrationStateKeys.ORIGINAL_REQUEST, request, OrchestrationStateKeys.ORCH_STATUS, status)));
    }

    @Test
    void treatsPostfixBalanceClausesAsConditionsRatherThanUnconditionalRequests() {
        String postfix = "先查余额。可用余额大于1000.50美元时才解读产品。";
        assertThat(balancePlan(postfix, "null", "[]", "PLANNING")).isNull();
        assertThat(balancePlan(postfix, "\"可用余额>1000.50\"", "[1]", "PLANNING").get(1).getCondition())
                .isEqualTo("available balance>1000.5 USD");
        assertThat(balancePlan("先查我的可用余额，可用余额大于1000美元时才解读活钱A。",
                "\"可用余额>1000\"", "[1]", "PLANNING").get(1).getCondition()).isEqualTo("available balance>1000 USD");
        assertThat(balancePlan("总余额大于1000美元时才解读产品。", "null", "[]", "PLANNING")).isNull();
        assertThat(balancePlan("先查余额，再解读产品。", "null", "[]", "PLANNING")).hasSize(2);
        assertThat(balancePlan("先查完我的可用余额后就解读活钱A。", "null", "[1]", "PLANNING")).hasSize(2);
    }
}
