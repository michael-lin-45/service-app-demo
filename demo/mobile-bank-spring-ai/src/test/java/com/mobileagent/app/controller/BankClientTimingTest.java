package com.mobileagent.app.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.observability.BankTurnIdentity;
import com.mobileagent.app.observability.ClientTimingIssuer;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class BankClientTimingTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
    private final byte[] key = "controlled-client-timing-fixture-key".getBytes(StandardCharsets.US_ASCII);
    private final ClientTimingIssuer issuer = ClientTimingIssuer.fromConfiguration(
            "mbank-demo", "mobile-ai-bank-agent", "spring", Base64.getEncoder().encodeToString(key), clock);
    private final BankTurnIdentity turn = new BankTurnIdentity(
            "session", "accepted-turn", "1234567890abcdef1234567890abcdef",
            "1234567890abcdef1234567890abcdef");

    @Test
    void completedResponseSerializesAnAuthenticatedBindingForItsAcceptedIdentity() throws Exception {
        var chunk = StreamChunk.complete("ACCOUNT", "balance").withOutcome("completed");
        var mapper = new ObjectMapper();
        var response = mapper.valueToTree(BankController.attachClientTiming(chunk, issuer, turn));
        String[] parts = response.path("client_timing_binding").asText().split("\\.");
        assertEquals(4, parts.length);
        assertEquals("OBS_CLIENT_TIMING_V1", parts[0]);
        assertEquals("spring", parts[1]);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        byte[] signature = mac.doFinal(String.join(".", parts[0], parts[1], parts[2]).getBytes(StandardCharsets.US_ASCII));
        assertArrayEquals(signature, Base64.getUrlDecoder().decode(parts[3]));
        var claim = mapper.readTree(Base64.getUrlDecoder().decode(parts[2]));
        assertEquals("mbank-demo", claim.path("systemKey").asText());
        assertEquals("mobile-ai-bank-agent", claim.path("producer").asText());
        assertEquals(turn.sessionId(), claim.path("sessionId").asText());
        assertEquals(turn.turnId(), claim.path("turnId").asText());
        assertEquals(turn.wireTraceId(), claim.path("traceId").asText());
        assertEquals(clock.millis() + 120_000, claim.path("expiresAt").asLong());
    }

    @Test
    void otherFramesAndUnconfiguredIssuerNeverPutABindingOnTheWire() {
        var pending = StreamChunk.chunk("ACCOUNT", "partial").withOutcome("completed");
        var fallback = StreamChunk.complete("ACCOUNT", "fallback").withOutcome("fallback");
        var completed = StreamChunk.complete("ACCOUNT", "balance").withOutcome("completed");
        var disabled = ClientTimingIssuer.fromConfiguration("mbank-demo", "mobile-ai-bank-agent", null, null, clock);
        assertSame(pending, BankController.attachClientTiming(pending, issuer, turn));
        assertSame(fallback, BankController.attachClientTiming(fallback, issuer, turn));
        assertSame(completed, BankController.attachClientTiming(completed, disabled, turn));
    }
}
