package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class WealthFilterMissingParamTest {
    private final WealthFilterGraphConfig graph =
            new WealthFilterGraphConfig(null, null, null, null, null, null,
                    new com.mobileagent.app.rag.adapter.SharedProductCatalogReader());

    private final WealthFilterGraphConfig noExtraction = new WealthFilterGraphConfig(
            null, null, null, null, null, null, new SharedProductCatalogReader()) {
        @Override protected Map<String, Object> callExtractModel(String input) {
            return Map.of();
        }
    };

    @ParameterizedTest
    @CsvSource({"稳健,riskLevel,稳健", "低风险,riskLevel,保守", "aggressive,riskLevel,激进",
            "balanced,riskLevel,稳健", "technology,focusArea,科技", "新能源,focusArea,新能源",
            "funds,productType,基金", "保险,productType,保险"})
    void explicitPreferenceSurvivesEmptyExtractionOnFirstInputAndResume(
            String input, String field, String canonical) {
        for (String node : java.util.List.of("extractParamsNode", "askClarifyLogic")) {
            var state = new OverAllState(Map.of("_latestUserInput", input));
            Map<String, Object> values = ReflectionTestUtils.invokeMethod(noExtraction, node, state);
            assertThat(values).as(node).containsEntry("wealthFilter_" + field, canonical);
            if ("extractParamsNode".equals(node)) {
                assertThat(values).containsEntry("_extractResult", Map.of("wealthFilter_" + field, canonical));
            } else {
                assertThat(values).containsEntry("_latestUserInput", "");
            }
            assertThat(values.keySet().stream().filter(k -> k.startsWith("wealthFilter_")).toList())
                    .containsExactly("wealthFilter_" + field);
            Map<String, Object> route = ReflectionTestUtils.invokeMethod(
                    noExtraction, "paramRouterNode", new OverAllState(values));
            assertThat(route).containsEntry("_paramName", "ALL_GOOD");
        }
    }

    @Test void exactSelectionDoesNotLosePreviousRiskOrAskTheModelToReinterpretTheChoice() {
        var controlled = new WealthFilterGraphConfig(null, null, null, null, null, null,
                new SharedProductCatalogReader()) {
            @Override protected Map<String, Object> callExtractModel(String input) {
                throw new AssertionError("explicit choice should bypass free-text extraction");
            }
        };
        var state = new OverAllState(Map.of("_latestUserInput", " Funds ", "wealthFilter_riskLevel", "保守"));
        Map<String, Object> answer = ReflectionTestUtils.invokeMethod(controlled, "askClarifyLogic", state);
        assertThat(answer).containsEntry("wealthFilter_productType", "基金")
                .doesNotContainKey("wealthFilter_riskLevel");
        assertThat(state.value("wealthFilter_riskLevel").orElse(null)).isEqualTo("保守");
    }

    @Test void ambiguousAndNegatedInputsDoNotBecomeDefaultPreferencesBeforeRouting() {
        for (String input : java.util.List.of("看看有什么理财产品", "不想买基金", "not high risk", "hello")) {
            var state = new OverAllState(Map.of("_latestUserInput", input));
            Map<String, Object> values = ReflectionTestUtils.invokeMethod(noExtraction, "extractParamsNode", state);
            assertThat(values.keySet()).noneMatch(key -> key.startsWith("wealthFilter_"));
            Map<String, Object> route = ReflectionTestUtils.invokeMethod(
                    noExtraction, "paramRouterNode", new OverAllState(values));
            assertThat(route).containsEntry("_paramName", "ASK_CLARIFY");
        }
        Map<String, Object> cancelled = ReflectionTestUtils.invokeMethod(noExtraction, "extractParamsNode",
                new OverAllState(Map.of("_latestUserInput", "稳健", "_cancelSignal", true)));
        assertThat(cancelled).containsExactlyEntriesOf(Map.of("_cancelSignal", true));
    }

    @Test void englishSentenceFillsRiskTheModelOmitted() {
        String sentence = "I am an aggressive investor. Any new-energy products?";
        assertThat(graph.resolveFilterValue(null, sentence, "risk")).isEqualTo("激进");
        assertThat(graph.resolveFilterValue("理财", sentence, "type")).isEqualTo("理财");
        assertThat(graph.resolveFilterValue(null, sentence, "focus")).isEqualTo("新能源");
    }

    @Test void chineseSentenceFillsFocusWithoutInventingAProductType() {
        String sentence = "我是激进型，想投新能源，有哪些产品？";
        assertThat(graph.resolveFilterValue(null, sentence, "risk")).isEqualTo("激进");
        assertThat(graph.resolveFilterValue(null, sentence, "type")).isEqualTo("全部");
        assertThat(graph.resolveFilterValue(null, sentence, "focus")).isEqualTo("新能源");
    }

    @Test void greetingKeepsTheExistingDefaults() {
        assertThat(graph.resolveFilterValue(null, "你好", "risk")).isEqualTo("稳健");
        assertThat(graph.resolveFilterValue(null, "你好", "type")).isEqualTo("全部");
        assertThat(graph.resolveFilterValue(null, "你好", "focus")).isEqualTo("全部");
    }

    @Test void actualMissingPreferenceQuestionUsesTheFrozenStateLocale() throws Exception {
        var method=WealthFilterGraphConfig.class.getDeclaredMethod("paramRouterNode",com.alibaba.cloud.ai.graph.OverAllState.class);method.setAccessible(true);
        var state=new com.alibaba.cloud.ai.graph.OverAllState(java.util.Map.of("turn.locale","en-US"));
        @SuppressWarnings("unchecked") var result=(java.util.Map<String,Object>)method.invoke(graph,state);
        assertThat((String)result.get("_question")).startsWith("What products").doesNotContain("您");
    }
}
