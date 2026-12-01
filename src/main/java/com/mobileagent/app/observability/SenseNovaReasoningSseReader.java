package com.mobileagent.app.observability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.ResolvableType;
import org.springframework.http.MediaType;
import org.springframework.http.ReactiveHttpInputMessage;
import org.springframework.http.codec.ServerSentEventHttpMessageReader;
import reactor.core.publisher.Flux;

import java.util.Map;

/** Adapts the SenseNova streaming field before Spring AI decodes the completion chunk. */
public final class SenseNovaReasoningSseReader extends ServerSentEventHttpMessageReader {
    static final String SDK_REASONING_PROPERTY = "reasoningContent";
    private static final String SDK_DELTA_FIELD = "reasoning_content";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final boolean adaptWithoutCapture;

    public SenseNovaReasoningSseReader() {
        this(false);
    }

    public SenseNovaReasoningSseReader(boolean adaptWithoutCapture) {
        this.adaptWithoutCapture = adaptWithoutCapture;
    }

    @Override
    public boolean canRead(ResolvableType type, MediaType mediaType) {
        return type.resolve() == String.class && mediaType != null && MediaType.TEXT_EVENT_STREAM.includes(mediaType);
    }

    @Override
    public Flux<Object> read(ResolvableType type, ReactiveHttpInputMessage message, Map<String, Object> hints) {
        return super.read(type, message, hints)
                .transformDeferredContextual((data, context) -> {
                    boolean capturing = context.hasKey(ReasoningCapture.CONTEXT_KEY);
                    if (!adaptWithoutCapture && !capturing) return data;
                    return data.map(event -> {
                        String value = (String) event;
                        if (capturing && "[DONE]".equals(value.trim())) {
                            ReasoningCapture.sdkTerminalConsumed(context);
                        }
                        return alias(value);
                    });
                });
    }

    private static String alias(String event) {
        if (!event.contains("\"reasoning\"")) {
            return event;
        }
        try {
            JsonNode root = JSON.readTree(event);
            if (root == null || !root.path("choices").isArray()) {
                return event;
            }
            boolean changed = false;
            for (JsonNode choice : root.path("choices")) {
                if (choice.path("delta") instanceof ObjectNode delta) {
                    changed |= aliasReasoning(delta);
                }
            }
            return changed ? JSON.writeValueAsString(root) : event;
        } catch (JsonProcessingException invalid) {
            return event;
        }
    }

    static boolean aliasReasoning(ObjectNode message) {
        if (!message.path("reasoning").isTextual() || message.has(SDK_DELTA_FIELD)) {
            return false;
        }
        message.set(SDK_DELTA_FIELD, message.remove("reasoning"));
        return true;
    }
}
