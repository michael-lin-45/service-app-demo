package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.contract.ClientTimingIssuer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowClientTimingTest {
    private static final byte[] KEY = "fixture-key-with-at-least-32-bytes".getBytes(StandardCharsets.US_ASCII);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);
    private static final String SESSION = "client-timing-fixture";
    private static final String TURN = "22222222-2222-4222-8222-222222222222";
    private static final String TRACE = "1234567890abcdef1234567890abcdef";

    private static ClientTimingIssuer issuer() {
        return ClientTimingIssuer.fromConfiguration(WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                "fixture_key", Base64.getEncoder().encodeToString(KEY), CLOCK);
    }
    private static P05WireIdentity wire() {
        return P05WireIdentity.of(SESSION, TURN, "11111111-1111-4111-8111-111111111111", TRACE, null, true);
    }
    private static Map<String, Object> complete() {
        return new LinkedHashMap<>(Map.of("type", "COMPLETE", "outcome", "completed", "terminal", true));
    }

    @Test void bindingUsesActualServerWireAndAnIndependentMacVerifiesItsLifetimeAndIdentity() throws Exception {
        var event = complete();
        event.put("trace_id", "untrusted-event-hint");
        WorkflowBankChatController.attachClientTiming(event, issuer(), SESSION, wire());
        wire().attach(event, 1);
        String token = (String) event.get("client_timing_binding");
        assertNotNull(token);
        String[] parts = token.split("\\.");
        assertEquals(4, parts.length);
        assertEquals("OBS_CLIENT_TIMING_V1", parts[0]);
        assertEquals("fixture_key", parts[1]);
        assertTrue(validSignature(token, KEY));
        JsonNode body = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(parts[2]));
        assertEquals(WorkflowBankApplication.SYSTEM_KEY, body.path("systemKey").asText());
        assertEquals(WorkflowBankApplication.PRODUCER, body.path("producer").asText());
        assertEquals(SESSION, body.path("sessionId").asText());
        assertEquals(TURN, body.path("turnId").asText());
        assertEquals(TRACE, body.path("traceId").asText());
        assertEquals(event.get("trace_id"), body.path("traceId").asText());
        assertEquals(CLOCK.millis(), body.path("issuedAt").asLong());
        assertEquals(120_000, body.path("expiresAt").asLong() - body.path("issuedAt").asLong());
        byte[] wrong = KEY.clone(); wrong[0] ^= 1;
        assertFalse(validSignature(token, wrong));
        parts[2] = (parts[2].startsWith("A") ? "B" : "A") + parts[2].substring(1);
        assertFalse(validSignature(String.join(".", parts), KEY));
    }

    @Test void errorsQuestionsChunksAndNoncompletedOutcomesNeverReceiveABinding() {
        for (String type : new String[] {"ERROR", "INTERRUPTED", "CHUNK"}) {
            var event = complete(); event.put("type", type);
            WorkflowBankChatController.attachClientTiming(event, issuer(), SESSION, wire());
            assertFalse(event.containsKey("client_timing_binding"));
        }
        for (String outcome : new String[] {"error", "cancelled", "fallback"}) {
            var event = complete(); event.put("outcome", outcome);
            WorkflowBankChatController.attachClientTiming(event, issuer(), SESSION, wire());
            assertFalse(event.containsKey("client_timing_binding"));
        }
    }

    @Test void absentConfigurationLeavesCompleteIntactAndPartialOrInvalidKeysFailClosed() {
        var event = complete();
        WorkflowBankChatController.attachClientTiming(event, ClientTimingIssuer.fromConfiguration(
                WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, null, null, CLOCK), SESSION, wire());
        assertEquals(complete(), event);
        for (String key : new String[] {"not-base64", Base64.getEncoder().encodeToString(new byte[8])}) {
            assertThrows(IllegalStateException.class, () -> ClientTimingIssuer.fromConfiguration(
                    WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, "fixture_key", key, CLOCK));
        }
        assertThrows(IllegalStateException.class, () -> ClientTimingIssuer.fromConfiguration(
                WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, "fixture_key", null, CLOCK));
    }

    @Test void invalidOrOversizedIdentityDoesNotGetSigned() {
        assertNull(issuer().issue("bad\nidentity", TURN, TRACE));
        assertNull(issuer().issue("x".repeat(65), TURN, TRACE));
        assertNull(issuer().issue(SESSION, "x".repeat(129), TRACE));
    }

    private static boolean validSignature(String token, byte[] key) throws Exception {
        String[] parts = token.split("\\.");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        byte[] expected = mac.doFinal(String.join(".", parts[0], parts[1], parts[2]).getBytes(StandardCharsets.US_ASCII));
        return MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(parts[3]));
    }
}
