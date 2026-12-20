package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 中文 C-08 出口缺口：摘要不出现任何产品 code 也能放行。 */
class SummaryReferenceGuardTest {

    private static final String RECOMMEND_DISPLAY =
            "为您推荐新能源主题产品：WL-XNY-WJ（年化 6.2%）；备选 JJ-XNY-WJ（年化 5.8%）。";
    private static final String ACCOUNT_DISPLAY = "总资产 CNY 328650.00；可用余额 CNY 78650.00。";

    private static OrchestrationStep step(String id, String intent) {
        OrchestrationStep step = new OrchestrationStep();
        step.setStepId(id);
        step.setIntent(intent);
        step.setStatus(StepStatus.COMPLETED);
        return step;
    }

    private static OverAllState state(Map<String, Object> results) {
        return new OverAllState(Map.of(
                OrchestrationStateKeys.TURN_LOCALE, "zh-CN",
                OrchestrationStateKeys.STEPS, List.of(
                        step("s-0", "WEALTH_RECOMMEND"),
                        step("s-1", "BILL_ACCOUNT_QUERY")),
                OrchestrationStateKeys.STEP_PUBLIC_RESULTS, results));
    }

    private static Map<String, Object> recorded() {
        Map<String, Object> results = new LinkedHashMap<>();
        results.put("s-0", RECOMMEND_DISPLAY);
        results.put("s-1", ACCOUNT_DISPLAY);
        return results;
    }

    @Test
    void summaryWithoutAnyProductCodeFallsBackToRecordedResults() {
        String generated = "已为您挑选新能源主题理财产品，并查到您的账户总资产为 328650.00 元。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("WL-XNY-WJ", "328650.00");
    }

    @Test
    void summaryCitingUnrecordedProductCodeFallsBack() {
        String generated = "推荐 JL-XNY-WJ，年化 6.2%。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).doesNotContain("JL-XNY-WJ");
    }

    @Test
    void summaryWithCurrencyAmountMissingFromRecordedFallsBack() {
        String generated = "推荐 WL-XNY-WJ，账户总资产约 32.87 万元。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("328650.00");
    }

    @Test
    void groundedSummaryIsKeptVerbatim() {
        String generated = "推荐 WL-XNY-WJ（年化 6.2%）；账户总资产 CNY 328650.00，可用余额 CNY 78650.00。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isFalse();
        assertThat(projection.content()).isEqualTo(generated);
    }

    @Test
    void summaryDroppingAllAccountAmountsFallsBack() {
        // 有 code 引用，但白名单字段（总资产/可用余额）整体缺失——不能因“没出现新金额”而放行。
        String generated = "推荐 WL-XNY-WJ，账户查询已完成。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("328650.00", "78650.00");
    }

    @Test
    void summarySwappingAccountFieldValuesFallsBack() {
        // 两值都在，但字段与值错配：总资产写成了可用余额的金额。
        String generated = "推荐 WL-XNY-WJ；总资产 CNY 78650.00，可用余额 CNY 328650.00。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("总资产 CNY 328650.00");
    }

    @Test
    void summaryReplacingBalanceWithUnrelatedAmountFallsBack() {
        // 把可用余额换成记录之外的普通金额（不在“万元近似”范围）也必须拦截。
        String generated = "推荐 WL-XNY-WJ；总资产 CNY 328650.00，可用余额 CNY 50000.00。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("78650.00");
    }

    @Test
    void summaryKeepingWhitelistedFieldsInPlainChineseIsKept() {
        String generated = "推荐 WL-XNY-WJ；总资产 328650.00 元，可用余额 78650.00 元。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isFalse();
    }

    @Test
    void summaryWithCorrectAndConflictingAmountInSameFieldFallsBack() {
        // 同字段里正确值 + 冲突值并存：containsAll 只查「有没有」，会把冲突值放过去。
        String generated = "推荐 WL-XNY-WJ；总资产 CNY 328650.00，总资产 CNY 999999.00，可用余额 CNY 78650.00。";
        var projection = SummaryReferenceGuard.project(state(recorded()), generated);

        assertThat(projection.rejected()).isTrue();
        assertThat(projection.content()).contains("总资产 CNY 328650.00");
        assertThat(projection.content()).doesNotContain("999999.00");
    }
}
