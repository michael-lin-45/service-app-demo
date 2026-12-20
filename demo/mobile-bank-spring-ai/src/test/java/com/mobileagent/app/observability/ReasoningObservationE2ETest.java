package com.mobileagent.app.observability;

import com.mobileagent.app.observability.metrics.MetricRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * R 轨真实正控（默认不跑）：一次真实供应商调用 → ObsChatModel 产出 MODEL_STAGE/REASONING_OBSERVED
 * → 真实 OTel span 事件 → 以 OTLP JSON 发到本地观测后端。
 *
 * <p>运行条件（缺一即 SKIP，不会假装通过）：
 * <ul>
 *   <li>{@code REASONING_E2E=1}</li>
 *   <li>{@code REASONING_API_KEY} / {@code REASONING_BASE_URL} / {@code REASONING_MODEL}</li>
 *   <li>{@code OBS_INGEST_ENDPOINT} / {@code OBS_INGEST_TOKEN}</li>
 * </ul></p>
 *
 * <p>生产进程目前没有装配 OTLP span exporter（已列为缺口），本测试用 SDK 的
 * InMemory 捕捉真实 span 后按 OTLP JSON 落地，导出环节是夹具而非产品链路。</p>
 */
class ReasoningObservationE2ETest {

    @Test
    void realCallProducesReasoningMetadataSpanEventAndIngests() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("REASONING_E2E")), "REASONING_E2E!=1, skip");
        String apiKey = System.getenv("REASONING_API_KEY");
        String baseUrl = System.getenv("REASONING_BASE_URL");
        String model = System.getenv("REASONING_MODEL");
        String obsEndpoint = System.getenv("OBS_INGEST_ENDPOINT");
        String ingestToken = System.getenv("OBS_INGEST_TOKEN");
        Assumptions.assumeTrue(apiKey != null && baseUrl != null && model != null
                && obsEndpoint != null && ingestToken != null, "missing env, skip");

        List<SpanData> exported = new ArrayList<>();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
                    @Override
                    public CompletableResultCode export(Collection<SpanData> spans) {
                        spans.forEach(exported::add);
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();

        ReasoningCapture capture = new ReasoningCapture();
        SseRecorder recorder = new SseRecorder();
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .restClientBuilder(RestClient.builder().requestInterceptor(capture.restClientInterceptor()))
                .webClientBuilder(WebClient.builder().filter(capture.webClientFilter()).filter(recorder))
                .build();
        ChatModel delegate = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .extraBody(Map.of("enable_thinking", true))
                        .build())
                .build();

        ObsChatModel observed = new ObsChatModel(delegate, new SimpleMeterRegistry(), model, "LLM", "wealth-recommend",
                false, false, metricsRegistry(), true, capture, System.getenv("MODEL_WEALTH_RECOMMEND_SUMMARY_IMPLEMENTATION_REF"));
        ObsChatModel.installReasoningTracer(provider.get("saa-wealth-recommend", "1"));
        try (provider) {

            StringBuilder text = new StringBuilder();
            int[] chunkCount = {0};
            long[] firstTextMs = {-1};
            long t0 = System.nanoTime();
            observed.stream(new Prompt(new UserMessage(
                    "请只用一句话说明：为稳健型客户推荐低波动理财产品时应关注哪两个指标。")))
                    .doOnNext(r -> {
                        chunkCount[0]++;
                        String chunkText = r.getResult() != null && r.getResult().getOutput() != null
                                ? r.getResult().getOutput().getText() : null;
                        if (chunkText != null) {
                            if (!chunkText.isEmpty() && firstTextMs[0] < 0) {
                                firstTextMs[0] = (System.nanoTime() - t0) / 1_000_000;
                            }
                            text.append(chunkText);
                        }
                    })
                    .blockLast(Duration.ofSeconds(90));

            provider.forceFlush();
            System.out.println("[R-E2E] chunks=" + chunkCount[0] + " textChars=" + text.length()
                    + " firstTextMs=" + firstTextMs[0]
                    + " elapsedMs=" + (System.nanoTime() - t0) / 1_000_000);
            assertFalse(text.isEmpty(), "正文流为空，无法证明正文未受影响");

            SpanData reasoningSpan = exported.stream()
                    .filter(s -> s.getEvents().stream().anyMatch(e -> "obs.process.record.v1".equals(e.getName())))
                    .findFirst()
                    .orElse(null);
            if (reasoningSpan == null) {
                recorder.writeEvidence(evidenceDirectory(), "{\"evidence_kind\":\"real_provider_call_without_event\"}");
            }
            assertNotNull(reasoningSpan, "未产出 MODEL_STAGE/REASONING_OBSERVED 事件");

            String payload = null;
            long eventNanos = 0;
            for (EventData event : reasoningSpan.getEvents()) {
                if ("obs.process.record.v1".equals(event.getName())) {
                    payload = event.getAttributes().get(AttributeKey.stringKey("obs.process.payload"));
                    eventNanos = event.getEpochNanos();
                }
            }
            assertNotNull(payload, "事件缺少 obs.process.payload");
            System.out.println("[R-E2E] model=" + model + " textChars=" + text.length());
            System.out.println("[R-E2E] payload=" + payload);
            System.out.println("[R-E2E] traceId=" + reasoningSpan.getSpanContext().getTraceId()
                    + " spanId=" + reasoningSpan.getSpanContext().getSpanId());

            int status = postOtlp(obsEndpoint, ingestToken, reasoningSpan, payload, eventNanos);
            System.out.println("[R-E2E] ingest http=" + status);

            String recordId = extractJsonString(payload, "record_id");
            String invocationId = extractJsonString(payload, "invocation_id");
            String meta = "{"
                    + "\"evidence_kind\":\"real_provider_call\","
                    + "\"harness\":\"ReasoningObservationE2ETest#realCallProducesReasoningMetadataSpanEventAndIngests\","
                    + "\"model\":\"" + model + "\","
                    + "\"stream\":true,"
                    + "\"trace_id\":\"" + reasoningSpan.getSpanContext().getTraceId() + "\","
                    + "\"span_id\":\"" + reasoningSpan.getSpanContext().getSpanId() + "\","
                    + "\"record_id\":\"" + recordId + "\","
                    + "\"invocation_id\":\"" + invocationId + "\","
                    + "\"ingest_http\":" + status + ","
                    + "\"first_text_ms\":" + firstTextMs[0] + "}";
            recorder.writeEvidence(evidenceDirectory(), meta);
            org.junit.jupiter.api.Assertions.assertEquals(200, status);
        } finally {
            ObsChatModel.installReasoningTracer(null);
        }
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String evidenceDirectory() {
        return System.getProperty("constructs.evidence.dir",
                System.getProperty("user.dir") + "/tmp/test/reasoning-sse-shapes");
    }

    /** Archives only allowlisted frame structure, lengths and timing. */
    static final class SseRecorder implements ExchangeFilterFunction {
        private static final int MAX_RECORDED_FRAMES = 2048;
        private final List<ReasoningCapture.FrameShape> frames = new ArrayList<>();
        private final ReasoningCapture.Sink sink = new ReasoningCapture.Sink(
                ReasoningCapture.Provider.SENSENOVA, true, false, shape -> {
                    if (frames.size() < MAX_RECORDED_FRAMES) frames.add(shape);
                });
        private long bytes;

        @Override
        public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
            return next.exchange(request).map(response -> response.mutate().body(body -> body.doOnNext(buffer -> {
                try (var views = buffer.readableByteBuffers()) {
                    while (views.hasNext()) {
                        ByteBuffer view = views.next().asReadOnlyBuffer();
                        byte[] data = new byte[view.remaining()];
                        view.get(data);
                        bytes += data.length;
                        sink.feed(data);
                    }
                }
            })).build());
        }

        void writeEvidence(String dir, String meta) throws IOException {
            var snapshot = sink.snapshot();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var archive = mapper.createObjectNode();
            archive.set("run", mapper.readTree(meta));
            archive.put("response_bytes", bytes);
            archive.put("observed_fragments", snapshot.fragments());
            archive.put("empty_fragments", snapshot.emptyFragments());
            archive.put("first_offset_ms", snapshot.firstOffsetMs());
            archive.put("last_offset_ms", snapshot.lastOffsetMs());
            archive.put("frame_limit_reached", frames.size() == MAX_RECORDED_FRAMES);
            archive.set("sse_data_frame_shapes", mapper.valueToTree(frames));
            Path folder = Files.createDirectories(Path.of(dir));
            Path target = folder.resolve("reasoning-sse-shape-" + java.util.UUID.randomUUID() + ".json");
            Files.writeString(target, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(archive),
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);
            System.out.println("[R-E2E] evidence=" + target.toAbsolutePath());
        }
    }

    private static int postOtlp(String endpoint, String token, SpanData span,
                                String payload, long eventNanos) throws Exception {
        long startNanos = span.getStartEpochNanos();
        long endNanos = span.getEndEpochNanos();
        String json = "{\"resourceSpans\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\","
                + "\"value\":{\"stringValue\":\"mobile-ai-bank-agent\"}}]},"
                + "\"scopeSpans\":[{\"scope\":{\"name\":\"saa-wealth-recommend\",\"version\":\"1\"},"
                + "\"spans\":[{\"traceId\":\"" + span.getSpanContext().getTraceId()
                + "\",\"spanId\":\"" + span.getSpanContext().getSpanId()
                + "\",\"parentSpanId\":\"\",\"name\":\"" + span.getName()
                + "\",\"kind\":" + otlpKind(span.getKind())
                + ",\"startTimeUnixNano\":\"" + startNanos
                + "\",\"endTimeUnixNano\":\"" + Math.max(endNanos, eventNanos)
                + "\",\"status\":{\"code\":1},\"attributes\":[],\"events\":[{\"name\":\"obs.process.record.v1\""
                + ",\"timeUnixNano\":\"" + eventNanos + "\",\"attributes\":[{\"key\":\"obs.process.payload\""
                + ",\"value\":{\"stringValue\":" + jsonString(payload) + "}}]}]}]}]}]}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/v1/traces"))
                .header("content-type", "application/json")
                .header("authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }

    private static int otlpKind(SpanKind kind) {
        return switch (kind) {
            case INTERNAL -> 1;
            case SERVER -> 2;
            case CLIENT -> 3;
            case PRODUCER -> 4;
            case CONSUMER -> 5;
        };
    }

    private static String jsonString(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static com.mobileagent.app.observability.MetricsRegistry metricsRegistry() {
        MetricRecorder noop = new MetricRecorder() {
            @Override
            public void increment(String metricId, double amount,
                                  com.mobileagent.app.observability.metrics.MetricTags tags) {
            }

            @Override
            public void setGauge(String metricId, double value,
                                 com.mobileagent.app.observability.metrics.MetricTags tags) {
            }

            @Override
            public void recordDuration(String metricId, Duration duration,
                                       com.mobileagent.app.observability.metrics.MetricTags tags) {
            }

            @Override
            public void recordValue(String metricId, double value,
                                    com.mobileagent.app.observability.metrics.MetricTags tags) {
            }
        };
        return new com.mobileagent.app.observability.MetricsRegistry(new SimpleMeterRegistry(), noop);
    }

    @SuppressWarnings("unused")
    private static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
