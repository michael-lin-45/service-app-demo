package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WealthFilterMissingParamTest {
    private final WealthFilterGraphConfig graph =
            new WealthFilterGraphConfig(null, null, null, null, null, null,
                    new com.mobileagent.app.rag.adapter.SharedProductCatalogReader());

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
