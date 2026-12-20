package com.mobileagent.app.observability.payload;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;

import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.observability.config.ObservabilityProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
        prefix = "observability.payload",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PayloadConfiguration {

    @Bean
    @ConditionalOnMissingBean(PayloadStore.class)
    @Conditional(PayloadKeyConfiguredCondition.class)
    PayloadStore payloadStore(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ObservabilityProperties properties) {
        ObservabilityProperties.Payload payload = properties.payload();
        byte[] key;
        try {
            key = Base64.getDecoder().decode(payload.getKeyBase64());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Payload encryption key is not valid Base64", exception);
        }
        if (key.length != 32) {
            throw new IllegalStateException("Payload encryption key must contain exactly 32 bytes");
        }
        return new EncryptedPayloadStore(
                jdbcTemplate,
                objectMapper,
                new SecretKeySpec(key, "AES"),
                payload.getKeyVersion(),
                Clock.systemUTC(),
                new SecureRandom());
    }

    static final class PayloadKeyConfiguredCondition implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StringUtils.hasText(context.getEnvironment()
                    .getProperty("observability.payload.key-base64"));
        }
    }
}
