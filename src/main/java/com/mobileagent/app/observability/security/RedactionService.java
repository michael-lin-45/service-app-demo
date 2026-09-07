package com.mobileagent.app.observability.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/** Applies structured allow-listing first and regular-expression masking only as a fallback. */
public final class RedactionService {

    private static final int MAX_ATTRIBUTE_LENGTH = 512;
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");
    private static final Pattern LONG_IDENTIFIER = Pattern.compile("(?<!\\d)\\d{8,26}(\\d{4})(?!\\d)");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(password|secret|api[-_ ]?key|authorization)\\s*[:=]\\s*[^\\s,;]+" );
    /** 技术时间戳属性 key（epoch ms 数值）：非个人标识符，豁免长数字打码（0905：RUN-003/RUN-004 依赖原始值）。 */
    private static final Pattern TIMESTAMP_ATTRIBUTE_KEY = Pattern.compile(
            "(?i)(^|[.( _-])(first[_ ]?token[_ ]?time|first[_ ]?visible[_ ]?time|time[_ ]?to[_ ]?first|start[_ ]?time|end[_ ]?time"
                    + "|timestamp|epoch)([_ ]?ms)?($|[.)])" );
    private static final Pattern PURE_DIGITS = Pattern.compile("\\d{10,20}");
    private static final Pattern CONTENT_LABEL = Pattern.compile(
            "(?i)(^|[\\s\\[])"
                    + "(prompt|completion|response|input(?!chars)|output|question|waitingquestion|"
                    + "userinput|user_input|rewritteninput|cachedinput|actualinput|message|content|raw|"
                    + "error|exception|sessionid|session_id|userid|user_id|replaninput|"
                    + "threadid|graphthreadid|l2threadid|cachekey|originalrequest|"
                    + "graph[._ -]?state|originalquery|original_query|"
                    + "rag[._ -]?query)\\s*[:=]" );

    private final DataClassificationPolicy policy;

    public RedactionService(DataClassificationPolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException("policy must not be null");
        }
        this.policy = policy;
    }

    /** Returns an exportable string only for explicitly governed, scalar span attributes. */
    public Optional<String> sanitizeSpanAttribute(String key, Object value) {
        if (!policy.allowsSpanAttribute(key) || value == null) {
            return Optional.empty();
        }
        if (!(value instanceof CharSequence)
                && !(value instanceof Number)
                && !(value instanceof Boolean)
                && !(value instanceof Enum<?>)) {
            return Optional.empty();
        }
        String text = String.valueOf(value).trim();
        // 技术时间戳豁免：纯数字 epoch 供 RUN-003/RUN-004 时延计算使用，不适用长标识符打码
        if (TIMESTAMP_ATTRIBUTE_KEY.matcher(key).find() && PURE_DIGITS.matcher(text).matches()) {
            return Optional.of(text);
        }
        String sanitized = redactFreeText(text);
        if (sanitized.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(sanitized.length() > MAX_ATTRIBUTE_LENGTH
                ? sanitized.substring(0, MAX_ATTRIBUTE_LENGTH)
                : sanitized);
    }

    public String redactFreeText(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String redacted = SECRET.matcher(value).replaceAll("$1=[REDACTED]");
        redacted = PHONE.matcher(redacted).replaceAll("$1****$2");
        return LONG_IDENTIFIER.matcher(redacted).replaceAll("****$1");
    }

    /**
     * Log appenders cannot safely rewrite parameter arrays. Deny the entire event when its rendered
     * body looks content-bearing or contains a bank identifier; structured identifier-only events
     * continue to flow.
     */
    public boolean containsUnsafeLogPayload(String renderedMessage) {
        if (renderedMessage == null || renderedMessage.isBlank()) {
            return false;
        }
        return CONTENT_LABEL.matcher(renderedMessage).find()
                || PHONE.matcher(renderedMessage).find()
                || LONG_IDENTIFIER.matcher(renderedMessage).find()
                || SECRET.matcher(renderedMessage).find();
    }

    /** Stable pseudonymous token for cross-plane correlation without exporting the source ID. */
    public String stableToken(String namespace, String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] value = digest.digest((namespace + ':' + source.trim())
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(value, 0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
