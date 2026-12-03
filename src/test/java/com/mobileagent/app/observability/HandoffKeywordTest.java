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
    void distinguishesChineseRequestsFromRefusalsAndServiceInformation() {
        for (String input : new String[]{"不要转人工，先查余额", "不用帮我转接人工客服",
                "取消转人工", "人工客服先不用", "人工客服几点上班？", "如何转人工客服？",
                "请告诉我人工客服电话"}) {
            assertThat(HandoffKeyword.matches(input)).as(input).isFalse();
        }
        for (String input : new String[]{"请帮我转人工客服", "能转人工吗？", "转客服",
                "刚才不需要人工客服，现在请转人工", "先查余额，再请转人工处理"}) {
            assertThat(HandoffKeyword.matches(input)).as(input).isTrue();
        }
    }

    @Test
    void matchesEnglishHumanServicePhrasesWithCaseAndWhitespaceVariations() {
        for (String input : new String[] { "human agent", "customer service", "human agent and customer service",
                "Talk to a HUMAN AGENT", "Connect me to Customer Service", "human\n agent", "customer-service",
                "Please connect me to a live agent.", "I need HUMAN SUPPORT", "I'd like human-service",
                "I would like to speak to human service.", "Can I speak to a human agent?",
                "Could you please transfer me to customer service?", "Human support, please.",
                "Please, connect me to a live agent.",
                "Can I speak with a human agent about my transfer?", "Connect me to a live agent now, please.",
                "I don't understand. Please connect me to a live agent." }) {
            assertThat(HandoffKeyword.matches(input)).as(input).isTrue();
        }
    }

    @Test
    void doesNotTreatEnglishRefusalsOrInformationalMentionsAsRequests() {
        for (String input : new String[] {
                "Please don't connect me to a live agent. Continue my transfer.",
                "I do not want to speak to a human agent.", "I don’t need human support.",
                "Do not transfer me to customer service.", "No human agent, please.",
                "I can't reach customer service.", "What are your human support hours?",
                "Does customer service handle refunds?", "I need human support hours.",
                "What are the opening hours? Human support.",
                "How do I connect to a human agent?", "The live agent helped me yesterday." }) {
            assertThat(HandoffKeyword.matches(input)).as(input).isFalse();
        }
    }
}
