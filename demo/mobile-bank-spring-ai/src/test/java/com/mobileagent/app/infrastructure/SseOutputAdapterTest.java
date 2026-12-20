package com.mobileagent.app.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class SseOutputAdapterTest {

    @Test
    void sendsDoneAndCompletesExactlyOnce() {
        TestEmitter emitter = new TestEmitter();
        SseOutputAdapter adapter = adapter(emitter);

        adapter.toSse(
                Flux.just(StreamChunk.complete("CHAT", "hello")),
                new MockHttpServletResponse());

        assertThat(emitter.sent).hasSize(2);
        assertThat(emitter.sent.get(1)).isEqualTo("[DONE]");
        assertThat(emitter.completeCount).isEqualTo(1);
        assertThat(emitter.errorCount).isZero();
    }

    @Test
    void jsonModeAggregatesStreamingChunksIntoTheFinalContent() {
        SseOutputAdapter adapter = new SseOutputAdapter(new ObjectMapper());

        WorkflowOutput output = (WorkflowOutput) adapter.toJson(
                Flux.just(
                        StreamChunk.chunk("WEALTH_INTERPRET", "朝朝盈是"),
                        StreamChunk.chunk("WEALTH_INTERPRET", "低风险产品"),
                        StreamChunk.streamingDone("WEALTH_INTERPRET")));

        assertThat(output.getStatus()).isEqualTo(com.mobileagent.app.data.WorkflowStatus.COMPLETED);
        assertThat(output.getIntent()).isEqualTo("WEALTH_INTERPRET");
        assertThat(output.getContent()).isEqualTo("朝朝盈是低风险产品");
    }

    @Test
    void accountCardsAppearOnlyInCompleteAndSurviveJsonTextAggregation() throws Exception {
        TestEmitter emitter = new TestEmitter();
        SseOutputAdapter adapter = adapter(emitter);
        ObjectMapper mapper = new ObjectMapper();
        List<Map<String, Object>> cards = List.of(Map.of("kind", "account", "account",
                Map.of("accountLabel", "demo account", "currency", "CNY", "available", "10.20")));
        var text = StreamChunk.chunk("BILL_ACCOUNT_QUERY", "available");
        var finalChunk = StreamChunk.streamingDone("BILL_ACCOUNT_QUERY").toBuilder().cards(cards).build();

        adapter.toSse(Flux.just(text, finalChunk), new MockHttpServletResponse());

        assertThat(emitter.sent).hasSize(3);
        assertThat(mapper.readTree((String) emitter.sent.get(0)).has("cards")).isFalse();
        var complete = mapper.readTree((String) emitter.sent.get(1));
        assertThat(complete.path("type").asText()).isEqualTo("COMPLETE");
        assertThat(complete.path("cards")).isEqualTo(mapper.valueToTree(cards));
        assertThat(emitter.sent.get(2)).isEqualTo("[DONE]");

        var json = (WorkflowOutput) adapter.toJson(Flux.just(text, finalChunk));
        assertThat(json.getContent()).isEqualTo("available");
        assertThat(json.getCards()).isEqualTo(cards);
        assertThat(mapper.valueToTree(json).path("cards")).isEqualTo(mapper.valueToTree(cards));
        assertThat(mapper.valueToTree(WorkflowOutput.completed("CHAT", "hello").withCards(List.of())).has("cards"))
                .isFalse();
    }

    @Test
    void completionTimeoutAndContainerErrorDisposeTheUpstream() {
        assertContainerCallbackCancels(TestEmitter::fireCompletion);
        assertContainerCallbackCancels(TestEmitter::fireTimeout);
        assertContainerCallbackCancels(emitter -> emitter.fireError(new IOException("disconnect")));
    }

    @Test
    void opensASilentSseStreamWithAnImmediateHeartbeat() {
        TestEmitter emitter = new TestEmitter();
        SseOutputAdapter adapter = adapter(emitter);

        adapter.toSse(Flux.never(), new MockHttpServletResponse());

        assertThat(emitter.sent).containsExactly("heartbeat");
        emitter.fireCompletion();
    }

    @Test
    void sendFailureCompletesWithErrorAndCancelsWithoutDone() {
        TestEmitter emitter = new TestEmitter();
        emitter.failNextSend = true;
        SseOutputAdapter adapter = adapter(emitter);
        AtomicBoolean cancelled = new AtomicBoolean();

        adapter.toSse(
                Flux.concat(
                                Flux.just(StreamChunk.chunk("CHAT", "hello")),
                                Flux.never())
                        .doOnCancel(() -> cancelled.set(true)),
                new MockHttpServletResponse());

        assertThat(cancelled).isTrue();
        assertThat(emitter.errorCount).isEqualTo(1);
        assertThat(emitter.sent).doesNotContain("[DONE]");
        assertThat(emitter.completeCount).isZero();
    }

    @Test
    void heartbeatSendFailureCancelsAnOtherwiseSilentUpstream() throws Exception {
        TestEmitter emitter = new TestEmitter();
        emitter.failNextSend = true;
        SseOutputAdapter adapter = adapter(emitter);
        CountDownLatch cancelled = new CountDownLatch(1);

        adapter.toSse(
                Flux.<StreamChunk>never().doOnCancel(cancelled::countDown),
                new MockHttpServletResponse());

        assertThat(cancelled.await(4, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.errorCount).isEqualTo(1);
        assertThat(emitter.sent).doesNotContain("[DONE]");
    }

    private static void assertContainerCallbackCancels(Consumer<TestEmitter> callback) {
        TestEmitter emitter = new TestEmitter();
        SseOutputAdapter adapter = adapter(emitter);
        AtomicBoolean cancelled = new AtomicBoolean();

        adapter.toSse(
                Flux.<StreamChunk>never().doOnCancel(() -> cancelled.set(true)),
                new MockHttpServletResponse());
        callback.accept(emitter);

        assertThat(cancelled).isTrue();
    }

    private static SseOutputAdapter adapter(TestEmitter emitter) {
        return new SseOutputAdapter(new ObjectMapper()) {
            @Override
            protected SseEmitter createEmitter() {
                return emitter;
            }
        };
    }

    private static final class TestEmitter extends SseEmitter {
        private final List<Object> sent = new ArrayList<>();
        private Runnable completionCallback;
        private Runnable timeoutCallback;
        private Consumer<Throwable> errorCallback;
        private boolean failNextSend;
        private int completeCount;
        private int errorCount;

        private TestEmitter() {
            super(0L);
        }

        @Override
        public synchronized void send(Object object, MediaType mediaType) throws IOException {
            if (failNextSend) {
                failNextSend = false;
                throw new IOException("unsafe send detail");
            }
            sent.add(object);
        }

        @Override
        public synchronized void send(SseEmitter.SseEventBuilder builder) throws IOException {
            if (failNextSend) {
                failNextSend = false;
                throw new IOException("unsafe heartbeat detail");
            }
            sent.add("heartbeat");
        }

        @Override
        public synchronized void complete() {
            completeCount++;
        }

        @Override
        public synchronized void completeWithError(Throwable ex) {
            errorCount++;
        }

        @Override
        public synchronized void onCompletion(Runnable callback) {
            completionCallback = callback;
        }

        @Override
        public synchronized void onTimeout(Runnable callback) {
            timeoutCallback = callback;
        }

        @Override
        public synchronized void onError(Consumer<Throwable> callback) {
            errorCallback = callback;
        }

        private void fireCompletion() {
            completionCallback.run();
        }

        private void fireTimeout() {
            timeoutCallback.run();
        }

        private void fireError(Throwable error) {
            errorCallback.accept(error);
        }
    }
}
