package com.mobileagent.app.observability;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.mobileagent.app.observability.ReasoningFrameDecoder.Form;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Part;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Profile;

/** One Responses attempt. Receives every JSON event in transport order, including business events. */
final class ReasoningResponsesStream {
    enum Sequence { CONTIGUOUS, INCREASING }
    enum Failure { MALFORMED, BAD_START, GAP, OUT_OF_ORDER, CONFLICTING_REPLAY, AFTER_TERMINAL,
        RESPONSE_FAILED, RESPONSE_MISMATCH, CONTENT_MISMATCH, INTERRUPTED, UNCONFIRMED_CONTENT, LIMIT }

    record Limits(int eventCount, int eventBytes, int textBytes) {
        Limits {
            if (eventCount < 1 || eventBytes < 1 || textBytes < 1) throw new IllegalArgumentException("Invalid limits");
        }
    }

    record Result(Failure failure, List<Part> parts) {}

    private record PartKey(Kind kind, String item, int index) {}

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final class TextPart {
        final StringBuilder text = new StringBuilder();
        boolean confirmed;
    }

    private final Profile profile;
    private final Sequence sequence;
    private final Limits limits;
    private final String expectedModel;
    private final MessageDigest digest = sha256();
    private final Map<Long, byte[]> seen = new HashMap<>();
    private final Map<PartKey, TextPart> content = new LinkedHashMap<>();
    private List<PartKey> terminalOrder = List.of();
    private long lastSequence = -1;
    private int textBytes;
    private String responseId;
    private boolean terminal;
    private boolean sealed;
    private Failure failure;

    ReasoningResponsesStream(Profile profile, Sequence sequence, Limits limits) {
        this(profile, sequence, limits, null);
    }

    ReasoningResponsesStream(Profile profile, Sequence sequence, Limits limits, String expectedModel) {
        switch (profile) {
            case DEEPSEEK_RESPONSES, QWEN_RESPONSES_UNCLASSIFIED, OPENAI_RESPONSES, ARK_SUMMARIZED_RESPONSES -> { }
            default -> throw new IllegalArgumentException("Responses profile required");
        }
        this.profile = profile;
        this.sequence = java.util.Objects.requireNonNull(sequence);
        this.limits = java.util.Objects.requireNonNull(limits);
        this.expectedModel = expectedModel;
    }

    void accept(byte[] wire) {
        if (sealed || failure != null) return;
        if (wire == null) {
            fail(Failure.MALFORMED);
            return;
        }
        if (wire.length > limits.eventBytes()) {
            fail(Failure.LIMIT);
            return;
        }
        try {
            JsonNode event = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString());
            if (event == null || !event.isObject()) {
                fail(Failure.MALFORMED);
                return;
            }
            String type = event.path("type").asText("");
            JsonNode number = event.path("sequence_number");
            if (type.isEmpty() || !number.isIntegralNumber() || !number.canConvertToLong() || number.longValue() < 0) {
                fail(Failure.MALFORMED);
                return;
            }
            if (!acceptSequence(number.longValue(), wire)) return;
            if (expectedModel != null && !ReasoningFrameDecoder.matchesResponseModel(event, expectedModel)) {
                fail(Failure.RESPONSE_MISMATCH);
                return;
            }
            if (responseId == null) {
                if (!start(event, type)) return;
            } else if ("response.created".equals(type) || !matchesResponse(event)) {
                fail(Failure.RESPONSE_MISMATCH);
                return;
            }
            if ("response.failed".equals(type) || "response.incomplete".equals(type) || "error".equals(type)
                    || ("incomplete".equals(event.path("status").asText()) && type.startsWith("response.reasoning_"))) {
                fail(Failure.RESPONSE_FAILED);
                return;
            }
            if ("response.completed".equals(type)) {
                JsonNode response = event.path("response");
                if (!responseId.equals(response.path("id").asText()) || !"completed".equals(response.path("status").asText())) {
                    fail(Failure.RESPONSE_MISMATCH);
                    return;
                }
                terminal = true;
            }
            List<Part> decoded = ReasoningFrameDecoder.decode(profile, true, event).stream()
                    .filter(part -> part.text() != null).toList();
            for (Part part : decoded) {
                if (type.startsWith("response.reasoning_") && !event.path("item_id").isTextual()) {
                    fail(Failure.MALFORMED);
                    return;
                }
                if (!append(part)) return;
            }
            if (terminal) {
                terminalOrder = decoded.stream().map(ReasoningResponsesStream::key).toList();
                if (new LinkedHashSet<>(terminalOrder).size() != terminalOrder.size()) fail(Failure.CONTENT_MISMATCH);
            }
        } catch (IOException invalid) {
            fail(Failure.MALFORMED);
        }
    }

    private boolean acceptSequence(long number, byte[] wire) {
        byte[] hash = digest.digest(wire);
        byte[] previous = seen.get(number);
        if (previous != null) return Arrays.equals(previous, hash) ? false : fail(Failure.CONFLICTING_REPLAY);
        if (terminal) return fail(Failure.AFTER_TERMINAL);
        if (number <= lastSequence) return fail(Failure.OUT_OF_ORDER);
        if (sequence == Sequence.CONTIGUOUS && lastSequence >= 0 && number != lastSequence + 1) return fail(Failure.GAP);
        if (seen.size() >= limits.eventCount()) return fail(Failure.LIMIT);
        seen.put(number, hash);
        lastSequence = number;
        return true;
    }

    private boolean start(JsonNode event, String type) {
        JsonNode id = event.path("response").path("id");
        if (!"response.created".equals(type) || !id.isTextual() || id.textValue().isBlank()) return fail(Failure.BAD_START);
        responseId = id.textValue();
        return true;
    }

    private boolean matchesResponse(JsonNode event) {
        JsonNode id = event.path("response").path("id");
        JsonNode idReference = event.path("response_id");
        return (id.isMissingNode() || responseId.equals(id.asText()))
                && (idReference.isMissingNode() || responseId.equals(idReference.asText()));
    }

    private boolean append(Part part) throws IOException {
        if (part.item().isBlank() || part.index() < 0) return fail(Failure.MALFORMED);
        TextPart accumulated = content.computeIfAbsent(key(part), ignored -> new TextPart());
        boolean done = part.form() == Form.DONE;
        if (accumulated.confirmed || (done && accumulated.text.length() > 0)) {
            if (!done || !part.text().contentEquals(accumulated.text)) return fail(Failure.CONTENT_MISMATCH);
        } else {
            int length = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(part.text())).remaining();
            if (length > limits.textBytes() - textBytes) return fail(Failure.LIMIT);
            accumulated.text.append(part.text());
            textBytes += length;
        }
        accumulated.confirmed = done;
        return true;
    }

    private static PartKey key(Part part) {
        return new PartKey(part.kind(), part.item(), part.index());
    }

    void abort() {
        if (!sealed && failure == null) fail(Failure.INTERRUPTED);
    }

    /** Called at transport end. The result is handed off at most once and buffers are cleared. */
    Optional<Result> finish() {
        if (sealed) return Optional.empty();
        sealed = true;
        if (failure == null && !terminal) fail(Failure.INTERRUPTED);
        if (failure == null && content.values().stream().anyMatch(part -> !part.confirmed)) fail(Failure.UNCONFIRMED_CONTENT);
        var ordered = new LinkedHashSet<>(terminalOrder);
        ordered.addAll(content.keySet());
        List<Part> result = failure == null ? ordered.stream()
                .filter(part -> content.get(part).text.length() > 0)
                .map(part -> new Part(part.kind(), part.item(), part.index(), Form.DONE, content.get(part).text.toString()))
                .toList() : List.of();
        clear();
        return Optional.of(new Result(failure, result));
    }

    private boolean fail(Failure cause) {
        failure = cause;
        clear();
        return false;
    }

    private void clear() {
        for (TextPart value : content.values()) {
            for (int i = 0; i < value.text.length(); i++) value.text.setCharAt(i, '\0');
        }
        content.clear();
        seen.clear();
        terminalOrder = List.of();
        textBytes = 0;
        responseId = null;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
