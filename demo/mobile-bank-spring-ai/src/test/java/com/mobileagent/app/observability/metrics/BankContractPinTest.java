package com.mobileagent.app.observability.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class BankContractPinTest {
    @Test
    void offlineCatalogMatchesApprovedLock() throws Exception {
        var lock = new ClassPathResource("observability/contract-v1.lock.json");
        var pin = new ObjectMapper().readTree(lock.getContentAsByteArray());
        assertThat(pin.path("format").asInt()).isEqualTo(1);
        assertThat(pin.path("compatible").asText()).isEqualTo("exact");
        assertThat(pin.path("schema").asText()).isEqualTo("2.0");
        assertThat(pin.path("catalog").asText()).isEqualTo("2026-12-12.1");
        assertThat(pin.path("events").asText()).isEqualTo("1.0.0");
        assertThat(pin.path("openapi").asText()).isEqualTo("1.0.0");
        assertThat(pin.path("otlp").asText()).isEqualTo("v1");
        String file = "metric-catalog-v1.yaml";
        byte[] content = new ClassPathResource("observability/" + file)
                .getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(content);
        assertThat(pin.path("sha256").path(file).asText()).isEqualTo(HexFormat.of().formatHex(hash));
    }
}
