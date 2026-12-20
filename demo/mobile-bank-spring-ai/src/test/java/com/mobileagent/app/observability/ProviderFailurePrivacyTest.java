package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;
import org.springframework.ai.retry.NonTransientAiException;
import static org.assertj.core.api.Assertions.assertThat;

class ProviderFailurePrivacyTest {
    @Test void retainsStatusAndContextClassificationWithoutExportingProviderContent() {
        var cause = new NonTransientAiException("""
                400 - {"error":{"code":"context_length_exceeded","detail":"private-marker"}}""");
        assertThat(InferenceTurnChatModel.contextLimit(cause)).isTrue();
        assertThat(ObsChatModel.providerErrorOf(cause)).containsExactly("400", "Provider HTTP 400");
        assertThat(ObsChatModel.providerErrorOf(new NonTransientAiException("private-marker")))
                .containsOnlyNulls();
    }
}
