package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static com.mobileagent.app.observability.ReasoningFrameDecoder.Form.DONE;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind.RAW_REASONING;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind.VENDOR_SUMMARY;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Profile.*;
import static com.mobileagent.app.observability.ReasoningResponsesStream.Failure.*;
import static com.mobileagent.app.observability.ReasoningResponsesStream.Sequence.*;
import static org.assertj.core.api.Assertions.assertThat;

class ReasoningResponsesStreamTest {
    private static final ReasoningResponsesStream.Limits LIMITS = new ReasoningResponsesStream.Limits(32, 4096, 128);

    @Test
    void completeStreamKeepsBusinessEventsInSequenceAndReplaysExactBytesIdempotently() {
        var stream = stream(CONTIGUOUS);
        String first = summary(1, "r", 0, "delta", "one");
        String business = event(2, "response.output_text.delta", "\"delta\":\"answer\"");
        String terminal = completed(5, "call");
        feed(stream, created(0, "call"), first, business, first,
                summary(3, "r", 0, "delta", "one"), summary(4, "r", 0, "done", "oneone"), terminal, terminal);

        var result = stream.finish().orElseThrow();
        assertThat(result.failure()).isNull();
        assertThat(result.parts()).containsExactly(new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r", 0, DONE, "oneone"));
        assertThat(result.toString()).doesNotContain("oneone", "answer");
        assertThat(stream.finish()).isEmpty();
    }

    @Test
    void assemblesIndependentOutputItemsAndValidatesFinalSnapshots() {
        var stream = stream(CONTIGUOUS);
        feed(stream, created(0, "call"), summary(1, "r0", 1, "delta", "second"),
                summary(2, "r1", 0, "delta", "other"), summary(3, "r0", 0, "delta", "first"),
                event(4, "response.completed", """
                        "response":{"id":"call","status":"completed","output":[
                        {"type":"reasoning","id":"r0","summary":[{"type":"summary_text","text":"first"},{"type":"summary_text","text":"second"}]},
                        {"type":"reasoning","id":"r1","summary":[{"type":"summary_text","text":"other"}]}]}
                        """));
        var result = stream.finish().orElseThrow();
        assertThat(result.failure()).isNull();
        assertThat(result.parts()).containsExactly(
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r0", 0, DONE, "first"),
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r0", 1, DONE, "second"),
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r1", 0, DONE, "other"));
    }

    @Test
    void distinguishesPartDoneFromResponseCompletionAndHandlesExplicitCancellation() {
        var stream = stream(CONTIGUOUS);
        feed(stream, created(0, "call"), summary(1, "r", 0, "delta", "part"), summary(2, "r", 0, "done", "part"));
        assertFailure(stream, INTERRUPTED);

        var cancelled = stream(CONTIGUOUS);
        feed(cancelled, created(0, "call"), summary(1, "r", 0, "delta", "part"));
        cancelled.abort();
        feed(cancelled, completed(2, "call"));
        assertFailure(cancelled, INTERRUPTED);
    }

    @Test
    void rejectsConflictingReplayEvenWhenOnlyTheWireBytesDiffer() {
        var stream = stream(CONTIGUOUS);
        String delta = summary(1, "r", 0, "delta", "chunk");
        feed(stream, created(0, "call"), delta, delta + " ");
        assertFailure(stream, CONFLICTING_REPLAY);
    }

    @Test
    void contiguousSequenceRejectsGapsWhileIncreasingPolicyAllowsDocumentedGaps() {
        var strict = stream(CONTIGUOUS);
        feed(strict, created(10, "call"), summary(12, "r", 0, "done", "chunk"));
        assertFailure(strict, GAP);

        var allowed = stream(INCREASING);
        feed(allowed, created(10, "call"), summary(12, "r", 0, "done", "chunk"), completed(15, "call"));
        assertThat(allowed.finish().orElseThrow().parts()).hasSize(1);

        var backwards = stream(INCREASING);
        feed(backwards, created(10, "call"), summary(12, "r", 0, "done", "chunk"), completed(11, "call"));
        assertFailure(backwards, OUT_OF_ORDER);
    }

    @Test
    void rejectsWrongStartRepeatedStartAndCrossAttemptFinalResponse() {
        var missing = stream(CONTIGUOUS);
        feed(missing, summary(3, "r", 0, "done", "chunk"));
        assertFailure(missing, BAD_START);

        var repeated = stream(CONTIGUOUS);
        feed(repeated, created(0, "first"), created(1, "first"));
        assertFailure(repeated, RESPONSE_MISMATCH);

        var first = stream(CONTIGUOUS);
        var second = stream(CONTIGUOUS);
        feed(first, created(0, "first"), summary(1, "r", 0, "done", "first"));
        feed(second, created(0, "second"), summary(1, "r", 0, "done", "second"));
        feed(first, completed(2, "second"));
        feed(second, completed(2, "second"));
        assertFailure(first, RESPONSE_MISMATCH);
        assertThat(second.finish().orElseThrow().parts()).containsExactly(
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r", 0, DONE, "second"));
    }

    @Test
    void rejectsExplicitFailureIncompletePartAndUnconfirmedDeltas() {
        var failed = stream(CONTIGUOUS);
        feed(failed, created(0, "call"), summary(1, "r", 0, "done", "part"),
                event(2, "response.incomplete", "\"response\":{\"id\":\"call\",\"status\":\"incomplete\"}"));
        assertFailure(failed, RESPONSE_FAILED);

        var incompletePart = stream(CONTIGUOUS);
        feed(incompletePart, created(0, "call"), event(1, "response.reasoning_summary_part.done", """
                "item_id":"r","summary_index":0,"part":{"type":"summary_text","text":"part"},"status":"incomplete"
                """));
        assertFailure(incompletePart, RESPONSE_FAILED);

        var unconfirmed = stream(CONTIGUOUS);
        feed(unconfirmed, created(0, "call"), summary(1, "r", 0, "delta", "part"), completed(2, "call"));
        assertFailure(unconfirmed, UNCONFIRMED_CONTENT);
    }

    @Test
    void refusesConflictingFinalTextAndEventsAfterTerminal() {
        for (String wrong : new String[]{"different", ""}) {
            var stream = stream(CONTIGUOUS);
            feed(stream, created(0, "call"), summary(1, "r", 0, "delta", "part"), summary(2, "r", 0, "done", wrong));
            assertFailure(stream, CONTENT_MISMATCH);
        }

        var stream = stream(CONTIGUOUS);
        feed(stream, created(0, "call"), completed(1, "call"), summary(2, "r", 0, "done", "late"));
        assertFailure(stream, AFTER_TERMINAL);
    }

    @Test
    void supportsSummaryPartDoneAndDeepSeekRawDoneWithoutConflatingSemantics() {
        var summaryStream = stream(CONTIGUOUS);
        feed(summaryStream, created(0, "call"), summary(1, "r", 0, "delta", "part"),
                event(2, "response.reasoning_summary_part.done", """
                        "item_id":"r","summary_index":0,"part":{"type":"summary_text","text":"part"}
                        """), completed(3, "call"));
        assertThat(summaryStream.finish().orElseThrow().parts()).containsExactly(
                new ReasoningFrameDecoder.Part(VENDOR_SUMMARY, "r", 0, DONE, "part"));

        var rawStream = new ReasoningResponsesStream(DEEPSEEK_RESPONSES, CONTIGUOUS, LIMITS);
        feed(rawStream, created(0, "call"), event(1, "response.reasoning_text.done", """
                "item_id":"r","content_index":0,"text":"原文"
                """), completed(2, "call"));
        assertThat(rawStream.finish().orElseThrow().parts()).containsExactly(
                new ReasoningFrameDecoder.Part(RAW_REASONING, "r", 0, DONE, "原文"));

        var unknown = new ReasoningResponsesStream(QWEN_RESPONSES_UNCLASSIFIED, CONTIGUOUS, LIMITS);
        feed(unknown, created(0, "call"), summary(1, "r", 0, "done", "unclassified"), completed(2, "call"));
        assertThat(unknown.finish().orElseThrow().parts()).isEmpty();
    }

    @Test
    void byteAndEventBudgetsFailClosedWithoutTruncation() {
        var limitedText = new ReasoningResponsesStream(OPENAI_RESPONSES, CONTIGUOUS,
                new ReasoningResponsesStream.Limits(8, 1024, 5));
        feed(limitedText, created(0, "call"), summary(1, "r", 0, "delta", "🙂"), summary(2, "r", 0, "delta", "中"));
        assertFailure(limitedText, LIMIT);

        var limitedFrames = new ReasoningResponsesStream(OPENAI_RESPONSES, CONTIGUOUS,
                new ReasoningResponsesStream.Limits(1, 1024, 128));
        feed(limitedFrames, created(0, "call"), completed(1, "call"));
        assertFailure(limitedFrames, LIMIT);

        var limitedEvent = new ReasoningResponsesStream(OPENAI_RESPONSES, CONTIGUOUS,
                new ReasoningResponsesStream.Limits(2, 24, 128));
        feed(limitedEvent, created(0, "call"));
        assertFailure(limitedEvent, LIMIT);
    }

    @Test
    void rejectsMalformedWireDuplicateKeysAndUnpairedUnicode() {
        for (String wire : new String[]{"{", "{} {}", "{\"type\":\"a\",\"type\":\"b\"}",
                summary(1, "r", 0, "done", "\\ud800")}) {
            var stream = stream(CONTIGUOUS);
            feed(stream, created(0, "call"), wire);
            assertFailure(stream, MALFORMED);
        }
        var invalid = stream(CONTIGUOUS);
        invalid.accept(new byte[]{(byte) 0xc3, 0x28});
        assertFailure(invalid, MALFORMED);
    }

    private static ReasoningResponsesStream stream(ReasoningResponsesStream.Sequence sequence) {
        return new ReasoningResponsesStream(OPENAI_RESPONSES, sequence, LIMITS);
    }

    private static void assertFailure(ReasoningResponsesStream stream, ReasoningResponsesStream.Failure failure) {
        var result = stream.finish().orElseThrow();
        assertThat(result.failure()).isEqualTo(failure);
        assertThat(result.parts()).isEmpty();
        assertThat(stream.finish()).isEmpty();
    }

    private static void feed(ReasoningResponsesStream stream, String... events) {
        for (String event : events) stream.accept(event.getBytes(StandardCharsets.UTF_8));
    }

    private static String event(int sequence, String type, String fields) {
        return "{\"sequence_number\":" + sequence + ",\"type\":\"" + type + "\"," + fields + "}";
    }

    private static String created(int sequence, String id) {
        return event(sequence, "response.created", "\"response\":{\"id\":\"" + id + "\"}");
    }

    private static String completed(int sequence, String id) {
        return event(sequence, "response.completed", "\"response\":{\"id\":\"" + id + "\",\"status\":\"completed\"}");
    }

    private static String summary(int sequence, String item, int index, String stage, String text) {
        return event(sequence, "response.reasoning_summary_text." + stage, "\"item_id\":\"" + item
                + "\",\"summary_index\":" + index + ",\"" + ("delta".equals(stage) ? "delta" : "text") + "\":\"" + text + "\"");
    }
}
