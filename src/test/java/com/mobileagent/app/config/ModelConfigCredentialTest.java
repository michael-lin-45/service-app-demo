package com.mobileagent.app.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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
    void logsASafeConfigurationIdentifierBeforeTheGuardedThrowableIsFiltered() {
        Logger logger = (Logger) LoggerFactory.getLogger(ModelConfig.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> ModelConfig.requireCredential(
                    "models.domain.api-key", ""))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertThat(appender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .contains("Model credential missing: config=models.domain")
                .allMatch(message -> !message.contains("api-key"));
    }

    @Test
    void returnsConfiguredCredentialUnchanged() {
        String configured = new String(new char[] {'t', 'e', 's', 't', '-', 'v', 'a', 'l', 'u', 'e'});

        assertThat(ModelConfig.requireCredential("models.domain.api-key", configured))
                .isSameAs(configured);
    }
}
