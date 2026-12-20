package com.mobileagent.app.observability.payload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** DEMO encrypted database implementation; production replaces the key source with bank KMS/HSM. */
public final class EncryptedPayloadStore implements PayloadStore {

    private static final int IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final SecretKey secretKey;
    private final String keyVersion;
    private final Clock clock;
    private final SecureRandom secureRandom;

    public EncryptedPayloadStore(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            SecretKey secretKey,
            String keyVersion,
            Clock clock,
            SecureRandom secureRandom) {
        this.jdbcTemplate = requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.objectMapper = requireNonNull(objectMapper, "objectMapper");
        this.secretKey = requireNonNull(secretKey, "secretKey");
        this.keyVersion = requireText(keyVersion, "keyVersion");
        this.clock = requireNonNull(clock, "clock");
        this.secureRandom = requireNonNull(secureRandom, "secureRandom");
        byte[] encodedKey = secretKey.getEncoded();
        if (encodedKey == null || encodedKey.length != 32) {
            throw new IllegalArgumentException("Payload encryption requires a 256-bit AES key");
        }
    }

    @Override
    @Transactional
    public String store(SensitivePayload payload) {
        requireNonNull(payload, "payload");
        String payloadRef = randomReference();
        byte[] plainText = serialize(payload);
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(iv);
        byte[] cipherText = crypt(Cipher.ENCRYPT_MODE, payloadRef, iv, plainText);
        Instant createdAt = clock.instant();
        jdbcTemplate.update(
                "INSERT INTO payload_store(payload_ref, session_id, turn_id, classification, "
                        + "cipher_text, iv, key_version, content_hash, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                payloadRef,
                payload.sessionId(),
                payload.turnId(),
                payload.classification(),
                cipherText,
                iv,
                keyVersion,
                sha256(plainText),
                java.sql.Timestamp.from(createdAt));
        return payloadRef;
    }

    @Override
    @Transactional
    public SensitivePayload read(String payloadRef, PayloadAccessRequest accessRequest) {
        String safeRef = requireText(payloadRef, "payloadRef");
        if (!isAuthorized(accessRequest)) {
            audit(safeRef, accessRequest, "DENIED", auditContext(safeRef));
            throw new SecurityException(
                    "Payload access requires operator, role, reason, case and client context");
        }

        StoredPayload stored = jdbcTemplate.query(
                        "SELECT session_id, turn_id, cipher_text, iv, key_version, content_hash "
                                + "FROM payload_store "
                                + "WHERE payload_ref = ? AND destroyed_at IS NULL",
                        (resultSet, rowNumber) -> new StoredPayload(
                                resultSet.getString("session_id"),
                                resultSet.getString("turn_id"),
                                resultSet.getBytes("cipher_text"),
                                resultSet.getBytes("iv"),
                                resultSet.getString("key_version"),
                                resultSet.getString("content_hash")),
                        safeRef)
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Payload is unavailable"));
        if (!keyVersion.equals(stored.keyVersion())) {
            audit(safeRef, accessRequest, "DENIED", stored.auditContext());
            throw new IllegalStateException("Payload key version is unavailable");
        }

        byte[] plainText = crypt(Cipher.DECRYPT_MODE, safeRef, stored.iv(), stored.cipherText());
        if (!MessageDigest.isEqual(
                stored.contentHash().getBytes(StandardCharsets.US_ASCII),
                sha256(plainText).getBytes(StandardCharsets.US_ASCII))) {
            audit(safeRef, accessRequest, "DENIED", stored.auditContext());
            throw new IllegalStateException("Payload integrity check failed");
        }
        SensitivePayload restored = deserialize(plainText);
        audit(safeRef, accessRequest, "ALLOWED", stored.auditContext());
        return restored;
    }

    private byte[] crypt(int mode, String payloadRef, byte[] iv, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD((payloadRef + ':' + keyVersion).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (Exception exception) {
            throw new IllegalStateException("Payload cryptographic operation failed", exception);
        }
    }

    private byte[] serialize(SensitivePayload payload) {
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Payload cannot be serialized", exception);
        }
    }

    private SensitivePayload deserialize(byte[] plainText) {
        try {
            return objectMapper.readValue(plainText, SensitivePayload.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Payload cannot be deserialized", exception);
        }
    }

    private void audit(
            String payloadRef,
            PayloadAccessRequest request,
            String decision,
            AuditContext context) {
        jdbcTemplate.update(
                "INSERT INTO payload_access_audit(audit_id, payload_ref, session_id, turn_id, "
                        + "operator_id_token, role, reason_code, case_id, decision, client_id, "
                        + "accessed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(),
                payloadRef,
                context == null ? null : context.sessionId(),
                context == null ? null : context.turnId(),
                request == null ? null : trimToNull(request.operatorIdToken()),
                request == null ? null : trimToNull(request.role()),
                request == null ? null : trimToNull(request.reasonCode()),
                request == null ? null : trimToNull(request.caseId()),
                decision,
                request == null ? null : trimToNull(request.clientId()),
                java.sql.Timestamp.from(clock.instant()));
    }

    private boolean isAuthorized(PayloadAccessRequest request) {
        return request != null
                && trimToNull(request.operatorIdToken()) != null
                && trimToNull(request.role()) != null
                && trimToNull(request.reasonCode()) != null
                && trimToNull(request.caseId()) != null
                && trimToNull(request.clientId()) != null;
    }

    private AuditContext auditContext(String payloadRef) {
        return jdbcTemplate.query(
                        "SELECT session_id, turn_id FROM payload_store WHERE payload_ref = ?",
                        (resultSet, rowNumber) -> new AuditContext(
                                resultSet.getString("session_id"),
                                resultSet.getString("turn_id")),
                        payloadRef)
                .stream()
                .findFirst()
                .orElse(null);
    }

    private String randomReference() {
        byte[] random = new byte[24];
        secureRandom.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String requireText(String value, String name) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return normalized;
    }

    private static <T> T requireNonNull(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        return value;
    }

    private record StoredPayload(
            String sessionId,
            String turnId,
            byte[] cipherText,
            byte[] iv,
            String keyVersion,
            String contentHash) {

        private AuditContext auditContext() {
            return new AuditContext(sessionId, turnId);
        }
    }

    private record AuditContext(String sessionId, String turnId) {
    }
}
