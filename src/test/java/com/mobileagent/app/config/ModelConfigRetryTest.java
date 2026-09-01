package com.mobileagent.app.config;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class ModelConfigRetryTest {

    @Test
    void domainModelUsesTheSpringConfiguredRetryTemplate() {
        ModelConfig config = new ModelConfig();
        RetryTemplate configured = new RetryTemplate();
        ReflectionTestUtils.setField(config, "retryTemplate", configured);

        ChatModel chatModel = config.domainChatModel(
                "http://127.0.0.1:18080",
                "local-test-key",
                "local-test-model");

        assertThat(chatModel).isInstanceOf(OpenAiChatModel.class);
        assertThat(ReflectionTestUtils.getField(chatModel, "retryTemplate"))
                .isSameAs(configured);
    }
}
