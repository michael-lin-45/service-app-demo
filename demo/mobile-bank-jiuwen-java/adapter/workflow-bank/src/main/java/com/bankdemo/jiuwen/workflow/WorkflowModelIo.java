package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.Span;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Ordinary model messages use the same governed IO keys as the Spring Demo. */
final class WorkflowModelIo {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_CHARS = 32768;
    private static final List<String> PRIVATE_FIELDS =
            List.of("reasoning_content", "reasoningContent", "reasoning", "response_string");
    private static final Pattern KEY = Pattern.compile("(?i)(?<![A-Za-z0-9_])(?:sk|ak)-[A-Za-z0-9_\\-]{8,}");
    private static final Pattern ID = Pattern.compile("(?<![0-9Xx])(\\d{3})\\d{11}(\\d{3}[\\dXx])(?![0-9Xx])");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");
    private static final Pattern CARD = Pattern.compile("(?<!\\d)([3-6]\\d{3})\\d{7,10}(\\d{4})(?!\\d)");

    private WorkflowModelIo() { }

    static Object ordinaryPayload(Object value) {
        if (value == null) return null;
        try {
            JsonNode tree = MAPPER.valueToTree(value);
            strip(tree);
            // Mask after decoding JSON strings, before serialization and export.
            return MAPPER.convertValue(mask(tree), Object.class);
        } catch (RuntimeException | StackOverflowError unavailable) {
            return null;
        }
    }

    private static void strip(JsonNode node) {
        if (node instanceof ObjectNode object) object.remove(PRIVATE_FIELDS);
        node.forEach(WorkflowModelIo::strip);
    }

    private static JsonNode mask(JsonNode node) {
        if (node.isTextual()) return MAPPER.getNodeFactory().textNode(maskText(node.asText()));
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) object.set(name, mask(object.get(name)));
        } else if (node.isArray()) {
            var array = (com.fasterxml.jackson.databind.node.ArrayNode) node;
            for (int i = 0; i < array.size(); i++) array.set(i, mask(array.get(i)));
        }
        return node;
    }

    static String maskText(String text) {
        if (text == null) return null;
        String safe = KEY.matcher(text).replaceAll("[REDACTED_KEY]");
        safe = ID.matcher(safe).replaceAll("$1***********$2");
        safe = PHONE.matcher(safe).replaceAll("$1****$2");
        return CARD.matcher(safe).replaceAll("$1 **** **** $2");
    }

    static void write(Span span, String key, Object ordinary) {
        if (ordinary == null) return;
        try {
            JsonNode node = MAPPER.valueToTree(ordinary);
            if (node.has("inputs")) node = node.get("inputs");
            if (node.has("outputs")) node = node.get("outputs");
            if (node.has("messages")) node = node.get("messages");
            StringBuilder text = new StringBuilder();
            appendMessages(text, node);
            if (text.length() == 0) return;
            String value = text.toString().stripTrailing();
            if (value.length() > MAX_CHARS) {
                int end = Character.isHighSurrogate(value.charAt(MAX_CHARS - 1)) ? MAX_CHARS - 1 : MAX_CHARS;
                value = value.substring(0, end) + "\n[truncated]";
            }
            span.setAttribute(key, value);
        } catch (RuntimeException unavailable) {
            // Observation must not change the model or business result.
        }
    }

    /** Writes masked JSON payload for graph node input/output spans. */
    static void writeJson(Span span, String key, Object payload) {
        if (span == null || payload == null) return;
        try {
            Object sanitized = ordinaryPayload(payload);
            if (sanitized == null) return;
            String json = MAPPER.writeValueAsString(sanitized);
            if (json == null || json.isBlank()) return;
            if (json.length() > MAX_CHARS) {
                int end = Character.isHighSurrogate(json.charAt(MAX_CHARS - 1)) ? MAX_CHARS - 1 : MAX_CHARS;
                json = json.substring(0, end) + "\n[truncated]";
            }
            span.setAttribute(key, json);
        } catch (Exception unavailable) {
            // Observation must not change the model or business result.
        }
    }

    private static void appendMessages(StringBuilder text, JsonNode node) {
        if (node == null || node.isNull()) return;
        if (node.isArray()) {
            node.forEach(message -> appendMessages(text, message));
            return;
        }
        if (node.isTextual()) {
            text.append(node.asText()).append('\n');
            return;
        }
        if (!node.isObject() || !node.path("role").isTextual()) return;
        JsonNode content = node.get("content");
        if (content != null && !content.isNull()) {
            String value = content.isTextual() ? content.asText() : content.toString();
            if (!value.isBlank()) text.append('[').append(node.path("role").asText().toUpperCase(Locale.ROOT))
                    .append("] ").append(value).append('\n');
        }
        JsonNode calls = node.has("tool_calls") ? node.get("tool_calls") : node.get("toolCalls");
        if (calls == null || !calls.isArray()) return;
        for (JsonNode call : calls) {
            JsonNode function = call.has("function") ? call.get("function") : call;
            if (!function.path("name").isTextual()) continue;
            text.append("[TOOL] ").append(function.path("name").asText());
            JsonNode arguments = function.get("arguments");
            if (arguments != null && !arguments.isNull()) {
                text.append(' ').append(arguments.isTextual() ? arguments.asText() : arguments.toString());
            }
            text.append('\n');
        }
    }
}
