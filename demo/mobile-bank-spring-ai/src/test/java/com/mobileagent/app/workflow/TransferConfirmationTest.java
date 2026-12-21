package com.mobileagent.app.workflow;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.SpringTransferReceipt;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TransferConfirmationTest {
    private static final BigDecimal AMOUNT = new BigDecimal("500");
    private static final BigDecimal EXECUTED_AMOUNT = new BigDecimal("500.25");

    @Test
    void completeDetailsAndUnrelatedReplyCannotExecuteBeforeExplicitConfirmation() throws Exception {
        verifyFlow("zh-CN", "确认", false, true);
    }

    @Test
    void cancellationAfterPreviewNeverExecutes() throws Exception {
        verifyFlow("en-US", "Cancel", true, true);
    }

    @Test
    void unsampledConfirmationDoesNotInventAnEdgeAndStillExecutes() throws Exception {
        verifyFlow("en-US", "Confirm", false, false);
    }

    private void verifyFlow(String locale, String finalAnswer, boolean cancelled, boolean sampled) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(TransferGraphConfig.class);
        var previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder()
                .setSampler(sampled ? Sampler.alwaysOn() : Sampler.alwaysOff())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            verifyFlow(locale, finalAnswer, cancelled, sampled, appender, provider, exporter);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    private void verifyFlow(String locale, String finalAnswer, boolean cancelled, boolean sampled,
                            ListAppender<ILoggingEvent> appender, SdkTracerProvider provider,
                            InMemorySpanExporter exporter) throws Exception {
        ChatModel extract = mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("{\"receiver\":\"Alex\",\"amount\":500}")))));
        BankingPort bank = mock(BankingPort.class);
        when(bank.executeTransfer("Alex", AMOUNT, null)).thenReturn(
                new MockBankingService.TransferResult(true, "Alex", EXECUTED_AMOUNT, null, "TXN-test", "ok",
                        "summary", Currency.getInstance("CNY")));
        SubGraphRegistry registry = new SubGraphRegistry(new SubGraphProperties());
        registry.register("TRANSFER", "simulated transfer", "{}", false, "TRANSACTION", null);
        TransferGraphConfig definition = new TransferGraphConfig(extract, MemorySaver::new,
                bank, new ObjectMapper(), registry, null) {
            @Override
            protected CompileConfig createCompileConfig(String... interrupts) {
                var config = super.createCompileConfig(interrupts);
                // Keep the real graph listener and configuration, with a test-owned recording provider.
                config.lifecycleListeners().removeIf(GraphTraceLifecycleListener.class::isInstance);
                config.lifecycleListeners().add(new GraphTraceLifecycleListener(
                        provider.get("test.transfer.graph"), getGraphName()));
                return config;
            }
        };
        var graph = definition.transferGraph();
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
        String session = "transfer-confirm-" + locale;
        String thread = session + "-graph";

        var previewCapture = new SpringTransferReceipt.Capture(session + "-first");
        StreamChunk preview = terminal(session, "first", locale, previewCapture,
                () -> engine.executeGraph(graph, "TRANSFER",
                        new HashMap<>(Map.of("messages", "Transfer CNY 500 to Alex")), thread));
        assertThat(preview.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(preview.getQuestion()).contains("Alex", "CNY 500");
        verifyNoInteractions(bank);

        assertThat(observations(appender)).isEmpty();
        assertThat(confirmedEdges(appender)).isEmpty();
        assertThat(previewCapture.forTerminal(session + "-first")).isNull();

        var reviewCapture = new SpringTransferReceipt.Capture(session + "-review");
        StreamChunk stillPending = terminal(session, "review", locale, reviewCapture,
                () -> engine.resumeGraph(graph, "TRANSFER", "Confirm nothing yet", thread));
        assertThat(stillPending.getType()).isEqualTo(ChunkType.INTERRUPTED);
        verifyNoInteractions(bank);

        var review = observations(appender);
        assertThat(review).singleElement().satisfies(event -> {
            assertThat(event.stage()).isEqualTo("route_selected");
            assertThat(event.node()).isEqualTo("askConfirm");
            assertThat(event.route()).isEqualTo("REVIEW");
            assertThat(event.runId()).isNotBlank().isNotEqualTo(thread);
        });
        assertThat(confirmedEdges(appender)).isEmpty();
        assertThat(reviewCapture.forTerminal(session + "-review")).isNull();

        var confirmationCapture = new SpringTransferReceipt.Capture(session + "-last");
        StreamChunk completed = terminal(session, "last", locale, confirmationCapture,
                () -> engine.resumeGraph(graph, "TRANSFER", finalAnswer, thread));
        assertThat(completed.getType()).isEqualTo(ChunkType.COMPLETE);
        var events = observations(appender);
        var lastTurn = events.subList(review.size(), events.size());
        if (cancelled) {
            assertThat(lastTurn).singleElement().satisfies(event -> {
                assertThat(event.stage()).isEqualTo("route_selected");
                assertThat(event.node()).isEqualTo("askConfirm");
                assertThat(event.route()).isEqualTo("CANCEL");
                assertThat(event.runId()).isNotBlank().isNotEqualTo(thread).isNotEqualTo(review.get(0).runId());
            });
            assertThat(confirmedEdges(appender)).isEmpty();
            verifyNoInteractions(bank);
            assertThat(completed.getBusinessResultCode()).isNull();
            assertThat(confirmationCapture.forTerminal(session + "-last")).isNull();
        } else {
            assertThat(lastTurn).hasSize(2);
            var decision = lastTurn.get(0);
            assertThat(decision.stage()).isEqualTo("route_selected");
            assertThat(decision.node()).isEqualTo("askConfirm");
            assertThat(decision.route()).isEqualTo("CONFIRM");
            assertThat(decision.runId()).isNotBlank().isNotEqualTo(thread).isNotEqualTo(review.get(0).runId());
            var entry = lastTurn.get(1);
            assertThat(entry).isEqualTo(new GraphObservation(decision.runId(), "execute_entered", "executeTransfer", null));
            if (!sampled) {
                assertThat(exporter.getFinishedSpanItems()).isEmpty();
                assertThat(confirmedEdges(appender)).isEmpty();
            } else {
                assertThat(confirmedEdges(appender)).singleElement().satisfies(edge ->
                        assertRecordedEdge(edge, decision, review.get(0), exporter.getFinishedSpanItems()));
            }
            verify(bank).executeTransfer("Alex", AMOUNT, null);
            verifyNoMoreInteractions(bank);
            assertThat(completed.getBusinessType()).isEqualTo("TRANSFER");
            assertThat(completed.getBusinessResultCode()).isEqualTo("SUCCESS");
            var receipt = confirmationCapture.forTerminal(session + "-last");
            assertThat(receipt).isNotNull();
            var operation = (Map<?, ?>) ((List<?>) receipt.businessResult().get("operations")).get(0);
            assertThat(operation.get("receipt")).isEqualTo(
                    Map.of("amount", EXECUTED_AMOUNT, "currency", "CNY", "transferId", "TXN-test"));
            assertThat(confirmationCapture.forTerminal(session + "-first")).isNull();
            assertThat(new ObjectMapper().writeValueAsString(completed))
                    .doesNotContain("spring-transfer-op", "spring-transfer-call", "business_result");
        }
    }

    private static List<GraphObservation> observations(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(event -> "TransferGraph runtime observation".equals(event.getMessage()))
                .map(event -> {
                    var fields = new HashMap<String, Object>();
                    for (KeyValuePair pair : event.getKeyValuePairs()) {
                        fields.put(pair.key, pair.value);
                    }
                    assertThat(fields.get("graph.id")).isEqualTo("TransferGraph");
                    return new GraphObservation((String) fields.get("graph.run.id"), (String) fields.get("stage"),
                            (String) fields.get("graph.node.id"), (String) fields.get("route"));
                })
                .toList();
    }

    private record GraphObservation(String runId, String stage, String node, String route) {
    }

    private static List<Map<String, Object>> confirmedEdges(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(event -> "TransferGraph confirmation edge observed".equals(event.getMessage()))
                .map(event -> {
                    var fields = new HashMap<String, Object>();
                    for (KeyValuePair pair : event.getKeyValuePairs()) {
                        fields.put(pair.key, pair.value);
                    }
                    return (Map<String, Object>) fields;
                })
                .toList();
    }

    private static void assertRecordedEdge(Map<String, Object> edge, GraphObservation decision,
                                           GraphObservation review, List<SpanData> spans) {
        var run = AttributeKey.stringKey("graph.run.id");
        var node = AttributeKey.stringKey("graph.node.id");
        var fromSpans = spans.stream().filter(span -> decision.runId().equals(span.getAttributes().get(run))
                && "askConfirm".equals(span.getAttributes().get(node))).toList();
        var toSpans = spans.stream().filter(span -> decision.runId().equals(span.getAttributes().get(run))
                && "executeTransfer".equals(span.getAttributes().get(node))).toList();
        assertThat(fromSpans).hasSize(1);
        assertThat(toSpans).hasSize(1);
        var from = fromSpans.get(0);
        var to = toSpans.get(0);
        assertThat(from.getTraceId()).isEqualTo(to.getTraceId());
        assertThat(from.getSpanId()).isNotEqualTo(to.getSpanId());
        assertThat(spans).anySatisfy(prior -> {
            assertThat(prior.getAttributes().get(run)).isEqualTo(review.runId());
            assertThat(prior.getAttributes().get(node)).isEqualTo("askConfirm");
            assertThat(prior.getSpanId()).isNotEqualTo(from.getSpanId());
        });
        assertThat(edge).isEqualTo(Map.of(
                "graph.id", "TransferGraph", "graph.run.id", decision.runId(),
                "trace.id", to.getTraceId(), "from.node.id", "askConfirm", "from.span.id", from.getSpanId(),
                "to.node.id", "executeTransfer", "to.span.id", to.getSpanId()));
    }

    private StreamChunk terminal(String session, String turn, String locale, SpringTransferReceipt.Capture capture,
            Supplier<Flux<StreamChunk>> call) {
        var context = new TurnContext.Frozen(session + "-" + turn, locale, null, List.of(), null, null, capture);
        TurnContext.open(session, context);
        TurnContext.bindCurrent(context);
        try {
            return call.get().blockLast(Duration.ofSeconds(10));
        } finally {
            TurnContext.close(session, context.turnId());
            TurnContext.bindCurrent(null);
        }
    }
}
