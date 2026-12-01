package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Attaches per-product capabilities only to product cards emitted by the bank. */
public final class ProductInteractionIssuer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String system, producer, keyId;
    private final byte[] key;
    private final Map<String, String> issued = new HashMap<>();
    private final String searchId = "search-" + UUID.randomUUID();

    private ProductInteractionIssuer(String system, String producer, String keyId, byte[] key) {
        this.system = system; this.producer = producer; this.keyId = keyId; this.key = key;
    }

    public static ProductInteractionIssuer fromEnvironment(String system, String producer) {
        return fromConfiguration(system, producer, System.getenv("BANK_INTERACTION_KEY_ID"), System.getenv("BANK_INTERACTION_KEY"));
    }

    public static ProductInteractionIssuer fromConfiguration(String system, String producer, String keyId, String encodedKey) {
        try {
            if (!valid(system, 64) || !valid(producer, 64) || !valid(keyId, 32) || encodedKey == null) return null;
            byte[] key = Base64.getDecoder().decode(encodedKey);
            return key.length < 32 ? null : new ProductInteractionIssuer(system, producer, keyId, key);
        } catch (IllegalArgumentException invalid) { return null; }
    }

    public synchronized List<Map<String, Object>> attach(List<Map<String, Object>> cards, String session, String turn,
                                                         String intent) {
        return attach(cards, session, turn, intent, null);
    }

    public synchronized List<Map<String, Object>> attach(List<Map<String, Object>> cards, String session, String turn,
                                                         String intent, String demoUserId) {
        if (cards == null) return null;
        String visitUser = demoUserId != null && demoUserId.matches("[A-Za-z0-9_-]{1,64}") ? demoUserId : null;
        boolean eligible = ("WEALTH_FILTER".equals(intent) || "WEALTH_RECOMMEND".equals(intent))
                && valid(session, 64) && valid(turn, 128);
        try {
            List<Map<String, Object>> output = new ArrayList<>();
            int cardIndex = 0;
            for (Map<String, Object> card : cards) {
                if (!"products".equals(card.get("kind")) || !(card.get("products") instanceof List<?> products)) {
                    output.add(card); cardIndex++; continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>(card);
                List<Object> rows = new ArrayList<>();
                int position = 0;
                for (Object raw : products) {
                    if (!(raw instanceof Map<?, ?> product)) { rows.add(raw); position++; continue; }
                    Map<String, Object> row = new LinkedHashMap<>();
                    product.forEach((k, v) -> row.put(String.valueOf(k), v));
                    // Never carry an upstream or client supplied capability through this boundary.
                    row.remove("interaction");
                    String code = row.get("code") instanceof String s ? s : null;
                    if (eligible && valid(code, 128)) {
                        String cacheKey = session + "\0" + turn + "\0" + cardIndex + "\0" + position + "\0" + code
                                + "\0" + (visitUser == null ? "" : visitUser);
                        final int p = position;
                        row.put("interaction", issued.computeIfAbsent(cacheKey,
                                unused -> issue(session, turn, code, p, visitUser)));
                    }
                    rows.add(row); position++;
                }
                copy.put("products", rows); output.add(copy); cardIndex++;
            }
            return output;
        } catch (RuntimeException failed) { return cards; }
    }

    private String issue(String session, String turn, String code, int position, String demoUserId) {
        String nonce = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schema", "2"); payload.put("keyId", keyId); payload.put("systemKey", system);
        payload.put("producer", producer); payload.put("sessionId", session); payload.put("turnId", turn);
        payload.put("cardId", "card-" + nonce); payload.put("flowId", "flow-" + nonce);
        payload.put("actions", List.of("shown", "clicked")); payload.put("nonce", nonce);
        payload.put("issuedAt", now); payload.put("expiresAt", now + 300_000L);
        payload.put("searchId", searchId); payload.put("exposureId", "exposure-" + nonce);
        payload.put("productCode", code);
        if (demoUserId != null) payload.put("demoUserId", demoUserId);
        payload.put("cardType", "WEALTH_PRODUCT"); payload.put("position", position);
        return sign("OBS_INTERACTION_BINDING_V2.", payload, false);
    }

    String signPurchase(Map<String, Object> stage) {
        var payload = new LinkedHashMap<>(stage);
        payload.put("keyId", keyId);
        payload.put("systemKey", system);
        payload.put("producer", producer);
        return sign("OBS_PURCHASE_FLOW_V1.", payload, true);
    }

    private String sign(String prefix, Map<String, Object> payload, boolean scoped) {
        try {
            var encoder = Base64.getUrlEncoder().withoutPadding();
            String encoded = encoder.encodeToString(JSON.writeValueAsBytes(payload));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            String signed = scoped ? prefix + encoded : encoded;
            return prefix + encoded + "." + encoder.encodeToString(mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static boolean valid(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.chars().noneMatch(Character::isISOControl);
    }
}
