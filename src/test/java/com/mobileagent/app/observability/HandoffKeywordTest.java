package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HandoffKeywordTest {

    @Test
    void matchesConfiguredHumanHandoffExpressions() {
        assertThat(HandoffKeyword.matches("人工")).isTrue();
        assertThat(HandoffKeyword.matches("我要转人工")).isTrue();
        assertThat(HandoffKeyword.matches("转人工")).isTrue();
        assertThat(HandoffKeyword.matches("转客服")).isTrue();
        assertThat(HandoffKeyword.matches("人工客服")).isTrue();
        assertThat(HandoffKeyword.matches("请帮我转人工客服")).isTrue();
    }

    @Test
    void doesNotMatchUnrelatedWording() {
        assertThat(HandoffKeyword.matches("人工智能")).isFalse();
        assertThat(HandoffKeyword.matches("找客服")).isFalse();
        assertThat(HandoffKeyword.matches("hello")).isFalse();
        assertThat(HandoffKeyword.matches(null)).isFalse();
        assertThat(HandoffKeyword.matches("")).isFalse();
        assertThat(HandoffKeyword.matches("human agency")).isFalse();
        assertThat(HandoffKeyword.matches("nonhuman agent")).isFalse();
        assertThat(HandoffKeyword.matches("customer services")).isFalse();
        assertThat(HandoffKeyword.matches("live agency")).isFalse();
        assertThat(HandoffKeyword.matches("nonhuman support")).isFalse();
    }

    @Test
    void matchesEnglishHumanServicePhrasesWithCaseAndWhitespaceVariations() {
        for (String input : new String[] { "human agent", "customer service", "Talk to a HUMAN AGENT",
                "Connect me to Customer Service", "human\n agent", "customer-service",
                "Please connect me to a live agent", "I need HUMAN SUPPORT", "I'd like human-service" }) {
            assertThat(HandoffKeyword.matches(input)).as(input).isTrue();
        }
    }
}
