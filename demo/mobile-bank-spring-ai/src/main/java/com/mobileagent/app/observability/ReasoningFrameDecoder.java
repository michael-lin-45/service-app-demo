package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** Decodes one bounded provider frame using the dialect selected by a trusted model binding. */
final class ReasoningFrameDecoder {
    enum Kind { RAW_REASONING, VENDOR_SUMMARY, OPAQUE, UNCLASSIFIED }
    enum Form { VALUE, DELTA, DONE }

    enum Profile {
        SENSENOVA_CHAT("reasoning", Kind.RAW_REASONING),
        QWEN_CHAT("reasoning_content", Kind.RAW_REASONING),
        DEEPSEEK_CHAT("reasoning_content", Kind.RAW_REASONING),
        GLM_CHAT("reasoning_content", Kind.RAW_REASONING),
        KIMI_CHAT("reasoning_content", Kind.RAW_REASONING),
        ARK_SUMMARIZED_CHAT("reasoning_content", Kind.VENDOR_SUMMARY),
        DEEPSEEK_RESPONSES,
        QWEN_RESPONSES_UNCLASSIFIED,
        OPENAI_RESPONSES,
        ARK_SUMMARIZED_RESPONSES,
        CLAUDE_SUMMARIZED_MESSAGES,
        CLAUDE_OMITTED_MESSAGES,
        GEMINI_GENERATE_CONTENT,
        GEMINI_INTERACTIONS;

        final String chatField;
        final Kind chatKind;

        Profile() { this(null, null); }

        Profile(String chatField, Kind chatKind) {
            this.chatField = chatField;
            this.chatKind = chatKind;
        }
    }

    /** Text is in-process only. Opaque and unclassified results carry no text. */
    record Part(Kind kind, String item, int index, Form form, String text) {
        @Override public String toString() {
            return "Part[kind=" + kind + ", index=" + index + ", form=" + form + "]";
        }
    }

    private ReasoningFrameDecoder() {}

    static JsonNode chatChoiceField(JsonNode root, int choice, boolean streaming, Profile profile) {
        return root.path("choices").path(choice).path(streaming ? "delta" : "message").get(profile.chatField);
    }

    static boolean matchesResponseModel(JsonNode frame, String expectedModel) {
        return matchesModel(frame.path("model"), expectedModel)
                && matchesModel(frame.path("response").path("model"), expectedModel);
    }

    private static boolean matchesModel(JsonNode value, String expectedModel) {
        return value.isMissingNode() || value.isNull() || (value.isTextual() && expectedModel.equals(value.textValue()));
    }

    static List<Part> decode(Profile profile, boolean streaming, JsonNode frame) {
        List<Part> parts = new ArrayList<>();
        if (profile.chatField != null) {
            decodeChat(profile, streaming, frame, parts);
        } else {
            switch (profile) {
                case DEEPSEEK_RESPONSES, QWEN_RESPONSES_UNCLASSIFIED, OPENAI_RESPONSES, ARK_SUMMARIZED_RESPONSES ->
                        decodeResponses(profile, frame, parts);
                case CLAUDE_SUMMARIZED_MESSAGES, CLAUDE_OMITTED_MESSAGES -> decodeClaude(profile, frame, parts);
                case GEMINI_GENERATE_CONTENT -> decodeGemini(streaming, frame, parts);
                case GEMINI_INTERACTIONS -> decodeInteractions(frame, parts);
                default -> throw new IllegalArgumentException("Unexpected non-chat dialect");
            }
        }
        return List.copyOf(parts);
    }

    private static void decodeChat(Profile profile, boolean streaming, JsonNode frame, List<Part> parts) {
        JsonNode choices = frame.path("choices");
        Form form = streaming ? Form.DELTA : Form.VALUE;
        for (int index = 0; index < choices.size(); index++) {
            JsonNode choice = choices.path(index);
            String item = Integer.toString(choice.path("index").asInt(index));
            add(parts, profile.chatKind, item, 0, form, chatChoiceField(frame, index, streaming, profile));
            if (profile == Profile.ARK_SUMMARIZED_CHAT) {
                add(parts, Kind.OPAQUE, item, 0, form,
                        choice.path(streaming ? "delta" : "message").path("encrypted_content"));
            }
        }
    }

    private static void decodeResponses(Profile profile, JsonNode frame, List<Part> parts) {
        String type = frame.path("type").asText();
        Kind raw = profile == Profile.DEEPSEEK_RESPONSES ? Kind.RAW_REASONING : Kind.UNCLASSIFIED;
        Kind summary = switch (profile) {
            case OPENAI_RESPONSES, ARK_SUMMARIZED_RESPONSES -> Kind.VENDOR_SUMMARY;
            default -> Kind.UNCLASSIFIED;
        };
        String item = frame.path("item_id").asText(frame.path("output_index").asText());
        switch (type) {
            case "response.reasoning_text.delta", "response.reasoning_text.done" ->
                    responseText(parts, raw, item, frame.path("content_index").asInt(-1), type, frame);
            case "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done" ->
                    responseText(parts, summary, item, frame.path("summary_index").asInt(-1), type, frame);
            case "response.reasoning_summary_part.done" -> {
                JsonNode part = frame.path("part");
                if ("summary_text".equals(part.path("type").asText())) {
                    add(parts, summary, item, frame.path("summary_index").asInt(-1), Form.DONE, part.path("text"));
                }
            }
            case "response.completed" -> responseItems(parts, frame.path("response").path("output"), raw, summary, Form.DONE);
            case "" -> responseItems(parts, frame.path("output"), raw, summary, Form.VALUE);
            default -> { } // Business and response lifecycle remain in the caller's original stream.
        }
    }

    private static void responseText(List<Part> parts, Kind kind, String item, int index, String type, JsonNode frame) {
        boolean delta = type.endsWith(".delta");
        add(parts, kind, item, index, delta ? Form.DELTA : Form.DONE, frame.path(delta ? "delta" : "text"));
    }

    private static void responseItems(List<Part> parts, JsonNode output, Kind raw, Kind summary, Form form) {
        for (int index = 0; index < output.size(); index++) {
            JsonNode entry = output.path(index);
            if (!"reasoning".equals(entry.path("type").asText())) continue;
            String item = entry.path("id").asText(Integer.toString(index));
            typedTexts(parts, entry.path("content"), "reasoning_text", raw, item, form);
            typedTexts(parts, entry.path("summary"), "summary_text", summary, item, form);
            add(parts, Kind.OPAQUE, item, 0, form, entry.path("encrypted_content"));
        }
    }

    private static void typedTexts(List<Part> parts, JsonNode values, String type, Kind kind, String item, Form form) {
        for (int index = 0; index < values.size(); index++) {
            JsonNode value = values.path(index);
            if (type.equals(value.path("type").asText())) add(parts, kind, item, index, form, value.path("text"));
        }
    }

    private static void decodeClaude(Profile profile, JsonNode frame, List<Part> parts) {
        Kind summary = profile == Profile.CLAUDE_SUMMARIZED_MESSAGES ? Kind.VENDOR_SUMMARY : Kind.UNCLASSIFIED;
        switch (frame.path("type").asText()) {
            case "content_block_start" -> claudeBlock(parts, summary, frame.path("content_block"), frame.path("index").asInt(-1));
            case "content_block_delta" -> {
                JsonNode delta = frame.path("delta");
                int index = frame.path("index").asInt(-1);
                switch (delta.path("type").asText()) {
                    case "thinking_delta" -> add(parts, summary, "", index, Form.DELTA, delta.path("thinking"));
                    case "signature_delta" -> add(parts, Kind.OPAQUE, "", index, Form.DELTA, delta.path("signature"));
                    default -> { }
                }
            }
            case "message", "" -> {
                JsonNode content = frame.path("content");
                for (int index = 0; index < content.size(); index++) claudeBlock(parts, summary, content.path(index), index);
            }
            default -> { }
        }
    }

    private static void claudeBlock(List<Part> parts, Kind summary, JsonNode block, int index) {
        switch (block.path("type").asText()) {
            case "thinking" -> {
                add(parts, summary, "", index, Form.VALUE, block.path("thinking"));
                add(parts, Kind.OPAQUE, "", index, Form.VALUE, block.path("signature"));
            }
            case "redacted_thinking" -> add(parts, Kind.OPAQUE, "", index, Form.VALUE, block.path("data"));
            default -> { }
        }
    }

    private static void decodeGemini(boolean streaming, JsonNode frame, List<Part> parts) {
        JsonNode candidates = frame.path("candidates");
        Form form = streaming ? Form.DELTA : Form.VALUE;
        for (int candidate = 0; candidate < candidates.size(); candidate++) {
            JsonNode entry = candidates.path(candidate);
            String item = Integer.toString(entry.path("index").asInt(candidate));
            JsonNode values = entry.path("content").path("parts");
            for (int index = 0; index < values.size(); index++) {
                JsonNode value = values.path(index);
                if (value.path("thought").isBoolean() && value.path("thought").booleanValue()) {
                    add(parts, Kind.VENDOR_SUMMARY, item, index, form, value.path("text"));
                }
                add(parts, Kind.OPAQUE, item, index, form, value.path("thoughtSignature"));
            }
        }
    }

    private static void decodeInteractions(JsonNode frame, List<Part> parts) {
        if (!"step.delta".equals(frame.path("event_type").asText())) return;
        JsonNode delta = frame.path("delta");
        int step = frame.path("index").asInt(-1);
        switch (delta.path("type").asText()) {
            case "thought_summary" -> add(parts, Kind.VENDOR_SUMMARY, "", step, Form.DELTA,
                    delta.path("content").path("text"));
            case "thought_signature" -> add(parts, Kind.OPAQUE, "", step, Form.DELTA, delta.path("signature"));
            default -> { }
        }
    }

    private static void add(List<Part> parts, Kind kind, String item, int index, Form form, JsonNode value) {
        if (value == null || !value.isTextual() || (value.textValue().isEmpty() && form != Form.DONE)) return;
        String text = kind == Kind.OPAQUE || kind == Kind.UNCLASSIFIED ? null : value.textValue();
        parts.add(new Part(kind, item, index, form, text));
    }
}
