package com.mobileagent.app.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelConfigCredentialTest {

    @Test
    void rejectsMissingCredentialWithoutDisclosingAValue() {
        assertThatThrownBy(() -> ModelConfig.requireCredential(
                "models.domain.api-key", "  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Missing model credential: models.domain.api-key");

        assertThatThrownBy(() -> ModelConfig.requireCredential(
                "models.context.api-key", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Missing model credential: models.context.api-key");
    }

    @Test
    void returnsConfiguredCredentialUnchanged() {
        String configured = new String(new char[] {'t', 'e', 's', 't', '-', 'v', 'a', 'l', 'u', 'e'});

        assertThat(ModelConfig.requireCredential("models.domain.api-key", configured))
                .isSameAs(configured);
    }
}
