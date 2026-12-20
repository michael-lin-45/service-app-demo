package com.mobileagent.app.observability.payload;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PayloadAccessAuditTest {

    private static final String RAW_INPUT = "向卡号 6222021234567890 转账";
    private static final String RAW_OUTPUT = "已向手机号 13812345678 发送确认";

    @Test
    void payloadIsEncryptedAtRestAndEveryAuthorizedReadCreatesAnAuditRecord() {
        EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .build();
        try {
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/demo/V002__encrypted_payload_store.sql"))
                    .execute(database);
            JdbcTemplate jdbc = new JdbcTemplate(database);
            EncryptedPayloadStore store = new EncryptedPayloadStore(
                    jdbc,
                    new ObjectMapper().findAndRegisterModules(),
                    new SecretKeySpec(new byte[32], "AES"),
                    "demo-key-v1",
                    Clock.fixed(Instant.parse("2026-08-25T05:00:00Z"), ZoneOffset.UTC),
                    new SecureRandom());

            String payloadRef = store.store(new SensitivePayload(
                    "session-1",
                    "turn-1",
                    RAW_INPUT,
                    RAW_OUTPUT,
                    "CONFIDENTIAL"));

            byte[] ciphertext = jdbc.queryForObject(
                    "SELECT cipher_text FROM payload_store WHERE payload_ref = ?",
                    byte[].class,
                    payloadRef);
            assertThat(new String(ciphertext, StandardCharsets.UTF_8))
                    .doesNotContain(RAW_INPUT, RAW_OUTPUT);

            SensitivePayload restored = store.read(
                    payloadRef,
                    new PayloadAccessRequest("operator-token-7", "case-review", "CASE-2026-17"));

            assertThat(restored.input()).isEqualTo(RAW_INPUT);
            assertThat(restored.output()).isEqualTo(RAW_OUTPUT);
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM payload_access_audit WHERE payload_ref = ? AND decision = 'ALLOWED'",
                    Integer.class,
                    payloadRef)).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT reason_code FROM payload_access_audit WHERE payload_ref = ?",
                    String.class,
                    payloadRef)).isEqualTo("case-review");

            assertThatThrownBy(() -> store.read(
                    payloadRef,
                    new PayloadAccessRequest("", "", "")))
                    .isInstanceOf(SecurityException.class);
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM payload_access_audit WHERE payload_ref = ? "
                            + "AND decision = 'DENIED'",
                    Integer.class,
                    payloadRef)).isEqualTo(1);
        } finally {
            database.shutdown();
        }
    }
}
