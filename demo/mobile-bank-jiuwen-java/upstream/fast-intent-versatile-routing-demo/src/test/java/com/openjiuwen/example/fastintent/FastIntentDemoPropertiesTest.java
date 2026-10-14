/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

/**
 * Verifies binding and validation of the slow-path model configuration.
 *
 * @since 0.1.1
 */
class FastIntentDemoPropertiesTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(FastIntentVersatileDemoApplication.ModelConfiguration.class);

    @Test
    void bindsRealModelConfiguration() {
        contextRunner.withPropertyValues("fast.intent.demo.llm.provider=OpenAI",
                "fast.intent.demo.llm.api-key=test-key", "fast.intent.demo.llm.api-base=https://llm.example/v1",
                "fast.intent.demo.llm.model-name=test-model", "fast.intent.demo.llm.ssl-verify=false",
                "fast.intent.demo.llm.temperature=0.2", "fast.intent.demo.llm.top-p=0.7",
                "fast.intent.demo.llm.timeout=45s", "fast.intent.demo.llm.completion-timeout=90s",
                "fast.intent.demo.llm.max-iterations=18").run(context -> {
                    FastIntentDemoProperties properties = context.getBean(FastIntentDemoProperties.class);
                    assertThat(properties.getLlm().getCompletionTimeout()).isEqualTo(Duration.ofSeconds(90));
                    assertThat(properties.getLlm().getMaxIterations()).isEqualTo(18);
                    var model = properties.createModel();
                    assertThat(model.getModelClientConfig().getApiBase()).isEqualTo("https://llm.example/v1");
                    assertThat(model.getModelClientConfig().isVerifySsl()).isFalse();
                    assertThat(model.getModelConfig().getModelName()).isEqualTo("test-model");
                    assertThat(model.getModelConfig().getTemperature()).isEqualTo(0.2D);
                });
    }

    @Test
    void rejectsMissingCredentialsBeforeModelCreation() {
        FastIntentDemoProperties properties = new FastIntentDemoProperties();
        assertThatThrownBy(properties::createModel).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("api-key");
    }
}
