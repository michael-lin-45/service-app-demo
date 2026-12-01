package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Clock;

/** Issues a short-lived client timing binding from the bank's accepted SSE turn. */
public final class ClientTimingIssuer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final String systemKey;
    private final String producer;
    private final String keyId;
    private final SecretKeySpec secret;
    private final Clock clock;

    private ClientTimingIssuer(String systemKey, String producer, String keyId, SecretKeySpec secret, Clock clock) {
        this.systemKey = systemKey;
        this.producer = producer;
        this.keyId = keyId;
        this.secret = secret;
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    public static ClientTimingIssuer fromEnvironment(String systemKey, String producer) {
        return fromConfiguration(systemKey, producer, System.getenv("BANK_CLIENT_TIMING_KEY_ID"),
                System.getenv("BANK_CLIENT_TIMING_KEY"), Clock.systemUTC());
    }

    /** Same environment contract with an explicit clock/configuration for isolated verification. */
    public static ClientTimingIssuer fromConfiguration(String systemKey, String producer,
            String keyId, String configuredKey, Clock clock) {
        if (keyId == null && configuredKey == null) return new ClientTimingIssuer(systemKey, producer, null, null, clock);
        try {
            if (keyId == null || !keyId.matches("[A-Za-z0-9_-]{1,32}") || configuredKey == null) {
                throw new IllegalArgumentException();
            }
            byte[] bytes = Base64.getDecoder().decode(configuredKey);
            if (bytes.length < 32) throw new IllegalArgumentException();
            return new ClientTimingIssuer(systemKey, producer, keyId, new SecretKeySpec(bytes, "HmacSHA256"), clock);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("invalid client timing issuer configuration");
        }
    }

    public String issue(String sessionId, String turnId, String traceId) {
        if (secret == null || !valid(sessionId, 64) || !valid(turnId, 128)) return null;
        long now = clock.millis();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("systemKey", systemKey);
        data.put("producer", producer);
        data.put("sessionId", sessionId);
        data.put("turnId", turnId);
        data.put("traceId", valid(traceId, 64) ? traceId : null);
        data.put("issuedAt", now);
        data.put("expiresAt", now + 120_000L);
        try {
            String signed = "OBS_CLIENT_TIMING_V1." + keyId + "." + BASE64.encodeToString(JSON.writeValueAsBytes(data));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            return signed + "." + BASE64.encodeToString(mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | GeneralSecurityException failure) {
            throw new IllegalStateException("client timing binding unavailable", failure);
        }
    }

    private static boolean valid(String id, int limit) {
        return id != null && !id.isBlank() && id.length() <= limit && id.chars().noneMatch(Character::isISOControl);
    }
}
