package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.mobileagent.app.observability.ReasoningFrameDecoder.Form.*;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind.*;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Profile.*;
import static org.assertj.core.api.Assertions.assertThat;

class ReasoningFrameDecoderTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void senseNovaMatchesOnlyItsOwnFieldAndKeepsChoiceIdentity() throws Exception {
        String sync = """
                {"choices":[{"index":2,"message":{"reasoning":"原文","content":"answer"}},
                {"index":9,"message":{"reasoning_content":"wrong-dialect"}}]}
                """;
        assertThat(decode(SENSENOVA_CHAT, false, sync))
                .containsExactly(new ReasoningFrameDecoder.Part(RAW_REASONING, "2", 0, VALUE, "原文"));
        assertThat(decode(SENSENOVA_CHAT, true, """
                {"choices":[{"delta":{"reasoning":"保留空格 "}},{"delta":{"reasoning":null}},
                {"delta":{"reasoning":""}},{"delta":{"content":"ordinary"}},{"delta":{"reasoning":false}}]}
                """)).containsExactly(new ReasoningFrameDecoder.Part(RAW_REASONING, "0", 0, DELTA, "保留空格 "));
    }

    @Test
    void knownChatDialectsSeparateRawAndArkSummaryWithoutCopyingBusinessFields() throws Exception {
        for (var dialect : List.of(QWEN_CHAT, DEEPSEEK_CHAT, GLM_CHAT, KIMI_CHAT, ARK_SUMMARIZED_CHAT)) {
            var kind = dialect == ARK_SUMMARIZED_CHAT ? VENDOR_SUMMARY : RAW_REASONING;
            for (boolean streaming : List.of(false, true)) {
                String container = streaming ? "delta" : "message";
                String wire = """
                        {"choices":[{"index":3,"%s":{"reasoning_content":"known","content":"ordinary",
                        "tool_calls":[{"function":{"arguments":"synthetic-tool-argument"}}]}}]}
                        """.formatted(container);
                assertThat(decode(dialect, streaming, wire)).containsExactly(new ReasoningFrameDecoder.Part(
                        kind, "3", 0, streaming ? DELTA : VALUE, "known"));
                assertThat(decode(dialect, streaming, wire.replace("reasoning_content", "reasoning"))).isEmpty();
            }
        }
    }

    @Test
    void deepSeekResponsesDistinguishesRawIncrementFromItemCompletion() throws Exception {
        assertThat(decode(DEEPSEEK_RESPONSES, true, """
                {"type":"response.reasoning_text.delta","item_id":"r1","content_index":2,"delta":"开始"}
                """)).containsExactly(new ReasoningFrameDecoder.Part(RAW_REASONING, "r1", 2, DELTA, "开始"));
        assertThat(decode(DEEPSEEK_RESPONSES, true, """
                {"type":"response.reasoning_text.done","item_id":"r1","content_index":2,"text":"开始，完成"}
                """)).containsExactly(new ReasoningFrameDecoder.Part(RAW_REASONING, "r1", 2, DONE, "开始，完成"));
        assertThat(decode(DEEPSEEK_RESPONSES, false, """
                {"object":"response","reasoning":{"summary":"auto"},"output":[{"id":"r1","type":"reasoning",
                 "summary":[],"content":[{"type":"reasoning_text","text":"raw"}]}]}
                """)).containsExactly(new ReasoningFrameDecoder.Part(RAW_REASONING, "r1", 0, VALUE, "raw"));
    }

    @Test
    void openAiResponsesIdentifiesSummaryIndicesAndOmitsOpaquePayloads() throws Exception {
        assertThat(decode(OPENAI_RESPONSES, true, """
                {"type":"response.reasoning_summary_text.delta","item_id":"r1","summary_index":4,"delta":"short"}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r1", 4, DELTA, "short"));
        assertThat(decode(OPENAI_RESPONSES, true, """
                {"type":"response.completed","response":{"output":[{"id":"r1","type":"reasoning",
                "summary":[{"type":"summary_text","text":"one"},{"type":"summary_text","text":"two"}],
                "encrypted_content":"opaque-fixture"},{"type":"message","content":[{"type":"output_text","text":"answer"}]}]}}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r1", 0, DONE, "one"),
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r1", 1, DONE, "two"),
                new ReasoningFrameDecoder.Part(OPAQUE, "r1", 0, DONE, null));
    }

    @Test
    void qwenResponsesDoesNotTrustEitherReasoningFieldName() throws Exception {
        assertThat(decode(QWEN_RESPONSES_UNCLASSIFIED, false, """
                {"output":[{"id":"r1","type":"reasoning","summary":[{"type":"summary_text","text":"unknown"}]}]}
                """)).containsExactly(new ReasoningFrameDecoder.Part(UNCLASSIFIED, "r1", 0, VALUE, null));
        assertThat(decode(QWEN_RESPONSES_UNCLASSIFIED, true, """
                {"type":"response.reasoning_text.done","item_id":"r1","content_index":0,"text":"unknown"}
                """)).containsExactly(new ReasoningFrameDecoder.Part(UNCLASSIFIED, "r1", 0, DONE, null));
        assertThat(decode(QWEN_RESPONSES_UNCLASSIFIED, false, """
                {"output":[{"type":"reasoning","summary":[]}]}
                """)).isEmpty();
    }

    @Test
    void arkSummaryDialectsSeparateEncryptedContinuityState() throws Exception {
        assertThat(decode(ARK_SUMMARIZED_CHAT, false, """
                {"choices":[{"message":{"reasoning_content":"summary","encrypted_content":"opaque-fixture"}}]}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "0", 0, VALUE, "summary"),
                new ReasoningFrameDecoder.Part(OPAQUE, "0", 0, VALUE, null));
        assertThat(decode(ARK_SUMMARIZED_RESPONSES, true, """
                {"type":"response.reasoning_summary_text.done","item_id":"r1","summary_index":0,"text":"summary"}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r1", 0, DONE, "summary"));
    }

    @Test
    void claudeDisplayModeGatesReadableTextAndKeepsSignaturesOpaque() throws Exception {
        String message = """
                {"type":"message","content":[{"type":"thinking","thinking":"summary","signature":"signature"},
                  {"type":"redacted_thinking","data":"encrypted"},{"type":"text","text":"answer"}]}
                """;
        assertThat(decode(CLAUDE_SUMMARIZED_MESSAGES, false, message)).containsExactly(
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "", 0, VALUE, "summary"),
                new ReasoningFrameDecoder.Part(OPAQUE, "", 0, VALUE, null),
                new ReasoningFrameDecoder.Part(OPAQUE, "", 1, VALUE, null));
        assertThat(decode(CLAUDE_OMITTED_MESSAGES, false, message.replace("\"summary\"", "\"\"")))
                .extracting(ReasoningFrameDecoder.Part::kind).containsExactly(OPAQUE, OPAQUE);
        String delta = """
                {"type":"content_block_delta","index":5,"delta":{"type":"thinking_delta","thinking":"piece"}}
                """;
        assertThat(decode(CLAUDE_SUMMARIZED_MESSAGES, true, delta))
                .containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "", 5, DELTA, "piece"));
        assertThat(decode(CLAUDE_OMITTED_MESSAGES, true, delta))
                .containsExactly(new ReasoningFrameDecoder.Part(UNCLASSIFIED, "", 5, DELTA, null));
    }

    @Test
    void geminiThoughtPartsAndInteractionsAreSeparatedFromNormalText() throws Exception {
        assertThat(decode(GEMINI_GENERATE_CONTENT, true, """
                {"candidates":[{"index":4,"content":{"parts":[{"text":"answer"},{"text":"not-boolean","thought":"true"},
                {"thought":true,"text":"thought","thoughtSignature":"opaque-fixture"},{"functionCall":{"name":"tool"}}]}}]}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "4", 2, DELTA, "thought"),
                new ReasoningFrameDecoder.Part(OPAQUE, "4", 2, DELTA, null));
        assertThat(decode(GEMINI_INTERACTIONS, true, """
                {"event_type":"step.delta","index":2,"delta":{"type":"thought_summary","content":{"type":"text","text":"thought"}}}
                """)).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "", 2, DELTA, "thought"));
        assertThat(decode(GEMINI_INTERACTIONS, true, """
                {"event_type":"step.delta","index":2,"delta":{"type":"thought_signature","signature":"opaque-fixture"}}
                """)).containsExactly(new ReasoningFrameDecoder.Part(OPAQUE, "", 2, DELTA, null));
    }

    @Test
    void unhandledBusinessFramesAndDiagnosticRenderingDoNotExposePayload() throws Exception {
        assertThat(decode(OPENAI_RESPONSES, true, """
                {"type":"response.output_text.delta","delta":"answer"}
                """)).isEmpty();
        var decoded = decode(SENSENOVA_CHAT, true, """
                {"choices":[{"delta":{"reasoning":"private-marker"}}]}
                """);
        assertThat(decoded.toString()).doesNotContain("private-marker");
    }

    private List<ReasoningFrameDecoder.Part> decode(ReasoningFrameDecoder.Profile profile, boolean stream,
                                                    String wire) throws Exception {
        var frame = json.readTree(wire);
        var original = frame.deepCopy();
        var result = ReasoningFrameDecoder.decode(profile, stream, frame);
        assertThat(frame).isEqualTo(original);
        return result;
    }
}
