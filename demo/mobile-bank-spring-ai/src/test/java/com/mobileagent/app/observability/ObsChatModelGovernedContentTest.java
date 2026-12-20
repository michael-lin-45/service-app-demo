package com.mobileagent.app.observability;

import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import com.mobileagent.app.observability.metrics.MetricCatalog;
import com.mobileagent.app.observability.metrics.MetricCatalogLoader;
import com.mobileagent.app.observability.metrics.MetricRecorder;
import com.mobileagent.app.observability.metrics.MicrometerMetricRecorder;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ObsChatModelGovernedContentTest {

    private static final String RUN_004_TIMER = "gen_ai.client.operation.time_to_first_chunk";
    private static final String MODEL = "test-model";

    @Test void actualInterruptedModelErrorRemainsErrorRatherThanBeingRepaintedAsSuccess() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenThrow(new org.springframework.retry.backoff.BackOffInterruptedException(
                "interrupted", new InterruptedException()));
        ObsChatModel model = new ObsChatModel(delegate, meterRegistry, "fixture", "L2", "ParameterExtraction");
        assertThatThrownBy(() -> model.call(new Prompt("test")))
                .isInstanceOf(org.springframework.retry.backoff.BackOffInterruptedException.class);
        assertThat(exporter.getFinishedSpanItems()).anySatisfy(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        });
    }

    private static final String CANARY = "GOVERNED_CONTENT_CANARY_NEVER_EXPORT_BY_DEFAULT";

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;
    private OpenTelemetrySdk sdk;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .buildAndRegisterGlobal();
        meterRegistry = new SimpleMeterRegistry();
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        meterRegistry.close();
        sdk.close();
        exporter.close();
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void defaultConstructorExportsNeitherPromptNorCompletionContent() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn(CANARY);

        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent");
        model.call(new Prompt(new UserMessage(CANARY)));

        SpanData span = onlyFinishedSpan();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"))).isNull();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("ai.io.response"))).isNull();
        assertThat(span.getAttributes().asMap().values())
                .noneMatch(value -> String.valueOf(value).contains(CANARY));
        assertThat(meterRegistry.find("llm.token.output").counter()).isNotNull();
        assertThat(meterRegistry.find("llm.token.output").counter().count()).isPositive();
        assertThat(meterRegistry.find("llm.token.estimated").counter()).isNotNull();
        assertThat(meterRegistry.find("llm.token.estimated").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("llm.operation.duration").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.find("llm.first_token.latency").timer()).isNull();
    }

    @Test
    void synchronousEstimatedUsagePreservesDurationWithoutPublishingTtft() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        MetricRecorder recorder = new MicrometerMetricRecorder(meterRegistry, catalog, true);
        MetricsRegistry metricsRegistry = new MetricsRegistry(meterRegistry, recorder);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent",
                false, false, metricsRegistry);
        model.call(new Prompt(new UserMessage("hello")));

        assertThat(meterRegistry.get("gen_ai.client.operation.duration").tag("ai.metric.id", "RUN-005").timer().count())
                .isEqualTo(1);
        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).isEmpty();
        assertThat(meterRegistry.find("llm.first_token.latency").timer()).isNull();
    }

    @Test
    void exactUsageWritesStableCatalogIdentityForLlmMetrics() {
        ChatModel delegate = mock(ChatModel.class);
        Generation generation = new Generation(new AssistantMessage("ok"));
        ChatResponse response = new ChatResponse(
                List.of(generation),
                ChatResponseMetadata.builder()
                        .model("test-model")
                        .usage(new DefaultUsage(12, 7))
                        .build());
        when(delegate.call(any(Prompt.class))).thenReturn(response);

        MetricCatalog catalog = new MetricCatalogLoader().load(
                new ClassPathResource("observability/metric-catalog-v1.yaml"));
        MetricRecorder recorder = new MicrometerMetricRecorder(meterRegistry, catalog, true);
        MetricsRegistry metricsRegistry = new MetricsRegistry(meterRegistry, recorder);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent",
                false, false, metricsRegistry);

        model.call(new Prompt(new UserMessage("hello")));

        assertThat(meterRegistry.get("gen_ai.client.token.usage")
                .tag("model", "test-model")
                .tag("gen_ai.token.type", "input")
                .tag("ai.metric.id", "RUN-011")
                .counter().count()).isEqualTo(12.0);
        assertThat(meterRegistry.get("gen_ai.client.token.usage")
                .tag("model", "test-model")
                .tag("gen_ai.token.type", "output")
                .tag("ai.metric.id", "RUN-012")
                .counter().count()).isEqualTo(7.0);
        assertThat(meterRegistry.get("gen_ai.client.operation.duration")
                .tag("model", "test-model")
                .tag("ai.metric.id", "RUN-005")
                .timer().count()).isEqualTo(1);
        assertThat(meterRegistry.find("llm.token.input").counter()).isNull();
        assertThat(meterRegistry.find("llm.token.output").counter()).isNull();
        assertThat(meterRegistry.find("llm.operation.duration").timer()).isNull();
        assertThat(meterRegistry.get("llm.call.started")
                .tag("model", "test-model").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.find("llm.call.failed").counter()).isNull();
        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).isEmpty();
    }

    @Test
    void streamRecordsOneTtftAtTheFirstTextRatherThanUsageOrMetadata() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse metadata = new ChatResponse(List.of(), usageMetadata());
        ChatResponse text = new ChatResponse(List.of(new Generation(new AssistantMessage("first"))));
        var dispatchAt = new AtomicLong();
        var firstTextAt = new AtomicLong();
        when(delegate.stream(any(Prompt.class))).thenAnswer(ignored -> {
            dispatchAt.set(System.nanoTime());
            return Flux.just(metadata).concatWith(Mono.delay(Duration.ofMillis(40)).map(ignoredTick -> {
                firstTextAt.set(System.nanoTime());
                return text;
            })).concatWithValues(text);
        });

        var result = governedModel(delegate).stream(new Prompt("hello")).collectList().block(Duration.ofSeconds(5));
        assertThat(result).containsExactly(metadata, text, text);
        var timer = meterRegistry.get(RUN_004_TIMER).tags("ai.metric.id", "RUN-004", "model", MODEL, "streaming", "true").timer();
        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).hasSize(1);
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.NANOSECONDS) + TimeUnit.MILLISECONDS.toNanos(1))
                .isGreaterThanOrEqualTo(firstTextAt.get() - dispatchAt.get());
        assertThat(meterRegistry.get("gen_ai.client.operation.duration").tag("ai.metric.id", "RUN-005").timer().count())
                .isEqualTo(1);
        assertThat(meterRegistry.get("gen_ai.client.token.usage").tag("ai.metric.id", "RUN-011").counter().count())
                .isEqualTo(12.0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void streamAcceptsTheFirstNonBlankToolNameOrArguments(boolean nameFragment) {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse idOnly = toolChunk("", "");
        ChatResponse output = nameFragment ? toolChunk("lookup", "") : toolChunk("", "{\"query\":");
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(idOnly, output));

        governedModel(delegate).stream(new Prompt("hello")).blockLast(Duration.ofSeconds(5));

        assertThat(meterRegistry.get(RUN_004_TIMER).tag("streaming", "true").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.get("gen_ai.client.operation.duration").tag("ai.metric.id", "RUN-005").timer().count())
                .isEqualTo(1);
        assertThat(meterRegistry.find("gen_ai.client.token.usage").counters()).isEmpty();
    }

    @Test
    void streamWithOnlyNonOutputChunksPreservesUsageWithoutPublishingTtft() {
        ChatModel delegate = mock(ChatModel.class);
        var hidden = AssistantMessage.builder().content("   ")
                .properties(Map.of(SenseNovaReasoningSseReader.SDK_REASONING_PROPERTY, "private reasoning")).build();
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(hidden))), toolChunk("  ", ""),
                new ChatResponse(List.of(), usageMetadata())));

        governedModel(delegate).stream(new Prompt("hello")).blockLast(Duration.ofSeconds(5));

        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).isEmpty();
        assertThat(meterRegistry.find("llm.first_token.latency").timers()).isEmpty();
        assertThat(meterRegistry.get("gen_ai.client.operation.duration").tag("ai.metric.id", "RUN-005").timer().count())
                .isEqualTo(1);
        assertThat(meterRegistry.get("gen_ai.client.token.usage").tag("ai.metric.id", "RUN-012").counter().count())
                .isEqualTo(7.0);
    }

    @Test
    void emptyStreamDoesNotUseOverallLatencyForTtft() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.empty());

        governedModel(delegate).stream(new Prompt("hello")).blockLast(Duration.ofSeconds(5));

        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).isEmpty();
        assertThat(meterRegistry.get("llm.call.failed").tag("error_type", "empty_response").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void errorOrCancellationAfterAValidChunkDoesNotAddACompletedTtftSample() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse text = new ChatResponse(List.of(new Generation(new AssistantMessage("first"))));
        when(delegate.stream(any(Prompt.class))).thenReturn(
                Flux.just(text).concatWith(Flux.<ChatResponse>error(new IllegalStateException("controlled failure"))),
                Flux.just(text).concatWith(Flux.never()));
        var model = governedModel(delegate);

        assertThatThrownBy(() -> model.stream(new Prompt("failure")).blockLast(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(model.stream(new Prompt("cancel")).take(1).blockLast(Duration.ofSeconds(5))).isSameAs(text);

        assertThat(meterRegistry.find(RUN_004_TIMER).timers()).isEmpty();
        assertThat(meterRegistry.get("llm.call.failed").tag("error_type", "IllegalStateException").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void legacyMeterReceivesOnlyAValidStreamWithExplicitStreamingTag() {
        ChatModel delegate = mock(ChatModel.class);
        var text = new ChatResponse(List.of(new Generation(new AssistantMessage("first"))));
        when(delegate.call(any(Prompt.class))).thenReturn(text);
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(text));
        var model = new ObsChatModel(delegate, meterRegistry, MODEL, "L1", "test-agent");

        model.call(new Prompt("hello"));
        assertThat(meterRegistry.find("llm.first_token.latency").timers()).isEmpty();
        model.stream(new Prompt("hello")).blockLast(Duration.ofSeconds(5));

        assertThat(meterRegistry.find("llm.first_token.latency").timers()).hasSize(1);
        assertThat(meterRegistry.get("llm.first_token.latency").tag("streaming", "true").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.get("llm.operation.duration").timer().count()).isEqualTo(2);
    }

    private ObsChatModel governedModel(ChatModel delegate) {
        var catalog = new MetricCatalogLoader().load(new ClassPathResource("observability/metric-catalog-v1.yaml"));
        var recorder = new MicrometerMetricRecorder(meterRegistry, catalog, true);
        return new ObsChatModel(delegate, meterRegistry, MODEL, "L1", "test-agent", false, false,
                new MetricsRegistry(meterRegistry, recorder));
    }

    private static ChatResponse toolChunk(String name, String arguments) {
        var tool = new AssistantMessage.ToolCall("call-1", "function", name, arguments);
        var output = AssistantMessage.builder().content("").toolCalls(List.of(tool)).build();
        return new ChatResponse(List.of(new Generation(output)));
    }

    private static ChatResponseMetadata usageMetadata() {
        return ChatResponseMetadata.builder().model(MODEL).usage(new DefaultUsage(12, 7)).build();
    }

    @Test
    void toolCallOnlyAnswerIsNotEmptyResponse() {
        ChatModel delegate = mock(ChatModel.class);
        AssistantMessage.ToolCall toolCall = new AssistantMessage.ToolCall(
                "call-1", "function", "transferGraph", "{\"intent\":\"TRANSFER\"}");
        AssistantMessage output = mock(AssistantMessage.class);
        when(output.getText()).thenReturn("");
        when(output.hasToolCalls()).thenReturn(true);
        when(output.getToolCalls()).thenReturn(List.of(toolCall));
        ChatResponse response = new ChatResponse(List.of(new Generation(output)));
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L2", "transfer_agent",
                true, true);

        model.call(new Prompt(new UserMessage("转账理财")));

        SpanData span = onlyFinishedSpan();
        assertThat(span.getStatus().getStatusCode())
                .isNotEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type"))).isNull();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                .contains("[TOOL] transferGraph");
        assertThat(meterRegistry.find("llm.call.failed").counter()).isNull();
    }

    @Test
    void blankNonStreamingAnswerCountsAsFailedModelCall() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = new ChatResponse(List.of(
                new Generation(new AssistantMessage("   "))));
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent");

        model.call(new Prompt(new UserMessage("hello")));

        assertThat(meterRegistry.get("llm.call.started")
                .tag("model", "test-model").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("llm.call.failed")
                .tag("model", "test-model")
                .tag("error_type", "empty_response")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void nullNonStreamingAnswerCountsAsOneEmptyResponseFailure() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenReturn(null);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent");

        assertThat(model.call(new Prompt(new UserMessage("hello")))).isNull();

        assertThat(meterRegistry.get("llm.call.started")
                .tag("model", "test-model").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("llm.call.failed")
                .tag("model", "test-model")
                .tag("error_type", "empty_response")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void blankStreamingAnswerCountsAsFailedModelCall() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage(""))))));
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent");

        model.stream(new Prompt(new UserMessage("hello"))).blockLast();

        assertThat(meterRegistry.get("llm.call.started")
                .tag("model", "test-model").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("llm.call.failed")
                .tag("model", "test-model")
                .tag("error_type", "empty_response")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void exceptionMessageIsNotExportedAsSpanContent() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class)))
                .thenThrow(new IllegalStateException("provider echoed " + CANARY));
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L1", "test-agent");

        assertThatThrownBy(() -> model.call(new Prompt(new UserMessage("safe input"))))
                .isInstanceOf(IllegalStateException.class);

        SpanData span = onlyFinishedSpan();
        assertThat(span.getAttributes().asMap().values())
                .noneMatch(value -> String.valueOf(value).contains(CANARY));
        assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("IllegalStateException");
        assertThat(meterRegistry.get("llm.call.failed")
                .tag("model", "test-model")
                .tag("error_type", "IllegalStateException")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void spanNameUsesCallerNameNotResidualLayer() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        AgentSpanContext.set("L0", "extractParams", "TRANSFER", "sess-1", null);
        try {
            ObsChatModel model = new ObsChatModel(
                    delegate, meterRegistry, "qwen3-30b-a3b", "L0", "DomainRouter",
                    true, false);
            model.call(new Prompt(new UserMessage("hi")));
        } finally {
            AgentSpanContext.clear();
        }

        SpanData span = onlyFinishedSpan();
        assertThat(span.getName()).isEqualTo("extractParams-LLM:qwen3-30b-a3b");
        assertThat(span.getName()).doesNotContain("L0:");
    }

    @Test
    void promptToTextWritesSystemAndUserRoles() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L0", "DomainRouter",
                true, false);
        model.call(new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage("你是银行助手"),
                new UserMessage("今天天气不错"))));

        SpanData span = onlyFinishedSpan();
        String prompt = span.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("[SYSTEM]").contains("你是银行助手");
        assertThat(prompt).contains("[USER]").contains("今天天气不错");
    }

    @Test
    void preservesDelegateDefaultOptionsForToolCallingAgents() {
        ChatModel delegate = mock(ChatModel.class);
        ChatOptions options = OpenAiChatOptions.builder()
                .model("qwen3-30b-a3b")
                .build();
        when(delegate.getDefaultOptions()).thenReturn(options);
        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "qwen3-30b-a3b", "L2", "wealth-agent");

        assertThat(model.getDefaultOptions()).isSameAs(options);
    }

    @Test
    void promptToTextWritesSystemAndUserRolesWhenIncludePromptEnabled() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "qwen3-30b-a3b", "L0", "DomainRouter",
                true, false);
        model.call(new Prompt(List.of(
                new SystemMessage("你是一个专业的手机银行助手。"),
                new UserMessage("今天天气不错"))));

        SpanData span = onlyFinishedSpan();
        String prompt = span.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("[SYSTEM]").contains("手机银行助手");
        assertThat(prompt).contains("[USER]").contains("今天天气不错");
    }

    @Test
    void spanNameUsesCallerNotResidualLayer() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        AgentSpanContext.set("L0", "extractParams", "TRANSFER", "sess-1", null);
        try {
            ObsChatModel model = new ObsChatModel(
                    delegate, meterRegistry, "qwen3-30b-a3b", "L0", "DomainRouter",
                    false, false);
            model.call(new Prompt(new UserMessage("转100给张三")));
        } finally {
            AgentSpanContext.pop();
        }

        SpanData span = onlyFinishedSpan();
        assertThat(span.getName()).isEqualTo("extractParams-LLM:qwen3-30b-a3b");
        assertThat(span.getName()).doesNotContain("L0:");
    }

    @Test
    void promptToTextKeepsUserWhenSystemExceedsGovernedBudget() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L0", "DomainRouter",
                true, false);
        String hugeSystem = "规则".repeat(20000);
        model.call(new Prompt(List.of(
                new SystemMessage(hugeSystem),
                new UserMessage("我想转账"))));

        SpanData span = onlyFinishedSpan();
        String prompt = span.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("[USER]").contains("我想转账");
        assertThat(prompt).contains("truncated");
    }

    @Test
    void promptToTextFillsUserFromRouterContextWhenPromptLacksUser() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L0", "DomainRouter", "sess-1", null, "我想转账");
        try {
            ObsChatModel model = new ObsChatModel(
                    delegate, meterRegistry, "test-model", "L0", "DomainRouter",
                    true, false);
            model.call(new Prompt(List.of(new SystemMessage("你是银行助手"))));
        } finally {
            ctx.commitIntent("TRANSFER", Map.of());
        }

        SpanData llm = exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getName().contains("LLM"))
                .findFirst()
                .orElseThrow();
        String prompt = llm.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("[SYSTEM]").contains("银行助手");
        assertThat(prompt).contains("[USER]").contains("我想转账");
    }

    @Test
    void promptToTextStillFillsUserWhenInstructionsWereDumpedIntoUser() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                "L2", "WealthInterpret", "sess-1", null, "对比一下稳利宝");
        try {
            ObsChatModel model = new ObsChatModel(
                    delegate, meterRegistry, "test-model", "L2", "WealthInterpret",
                    true, false);
            model.call(new Prompt(List.of(new UserMessage(
                    "你是一位专业的银行理财产品分析师，请为用户详细解读以下理财产品。"))));
        } finally {
            ctx.commitIntent("WEALTH", Map.of());
        }

        SpanData llm = exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getName().contains("LLM"))
                .findFirst()
                .orElseThrow();
        String prompt = llm.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("银行理财产品分析师");
        assertThat(prompt).contains("[USER] 对比一下稳利宝");
    }

    @Test
    void promptToTextPromotesReactAgentInstructionUserToSystem() {
        ChatModel delegate = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        Generation generation = mock(Generation.class);
        AssistantMessage output = mock(AssistantMessage.class);
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        when(response.getResult()).thenReturn(generation);
        when(generation.getOutput()).thenReturn(output);
        when(output.getText()).thenReturn("ok");

        ObsChatModel model = new ObsChatModel(
                delegate, meterRegistry, "test-model", "L2", "planNode",
                true, false);
        model.call(new Prompt(List.of(
                new UserMessage("先查询余额，然后再买1万的汇添富理财产品。"),
                new UserMessage("你是多意图编排规划专家。根据用户输入，生成执行计划。"))));

        SpanData span = onlyFinishedSpan();
        String prompt = span.getAttributes().get(AttributeKey.stringKey("ai.io.prompt"));
        assertThat(prompt).contains("[SYSTEM] 你是多意图编排规划专家");
        assertThat(prompt).contains("[USER] 先查询余额");
        String lastUserLine = java.util.Arrays.stream(prompt.split("\n"))
                .filter(line -> line.startsWith("[USER] "))
                .reduce((a, b) -> b)
                .orElse("");
        assertThat(lastUserLine).contains("先查询余额");
        assertThat(lastUserLine).doesNotContain("规划专家");
    }

    private SpanData onlyFinishedSpan() {
        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).hasSize(1);
        return spans.get(0);
    }
}
