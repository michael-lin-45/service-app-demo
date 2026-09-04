package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HandoffKeywordTest {

    @Test
    void matchesWhenTheThreeCharactersAppearAnywhere() {
        assertThat(HandoffKeyword.matches("我要转人工")).isTrue();
        assertThat(HandoffKeyword.matches("请帮我转人工客服")).isTrue();
        assertThat(HandoffKeyword.matches("转人工")).isTrue();
    }

    @Test
    void doesNotMatchHumanServiceWordingWithoutTheKeyword() {
        assertThat(HandoffKeyword.matches("人工客服")).isFalse();
        assertThat(HandoffKeyword.matches("找客服")).isFalse();
        assertThat(HandoffKeyword.matches("hello")).isFalse();
        assertThat(HandoffKeyword.matches(null)).isFalse();
        assertThat(HandoffKeyword.matches("")).isFalse();
    }
}
