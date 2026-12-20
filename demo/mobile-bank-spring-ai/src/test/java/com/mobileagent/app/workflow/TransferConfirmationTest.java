package com.mobileagent.app.workflow;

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
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.Test;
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
        verifyFlow("zh-CN", "确认", false);
    }

    @Test
    void cancellationAfterPreviewNeverExecutes() throws Exception {
        verifyFlow("en-US", "Cancel", true);
    }

    private void verifyFlow(String locale, String finalAnswer, boolean cancelled) throws Exception {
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
                bank, new ObjectMapper(), registry, null);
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

        assertThat(previewCapture.forTerminal(session + "-first")).isNull();

        var reviewCapture = new SpringTransferReceipt.Capture(session + "-review");
        StreamChunk stillPending = terminal(session, "review", locale, reviewCapture,
                () -> engine.resumeGraph(graph, "TRANSFER", "Confirm nothing yet", thread));
        assertThat(stillPending.getType()).isEqualTo(ChunkType.INTERRUPTED);
        verifyNoInteractions(bank);

        assertThat(reviewCapture.forTerminal(session + "-review")).isNull();

        var confirmationCapture = new SpringTransferReceipt.Capture(session + "-last");
        StreamChunk completed = terminal(session, "last", locale, confirmationCapture,
                () -> engine.resumeGraph(graph, "TRANSFER", finalAnswer, thread));
        assertThat(completed.getType()).isEqualTo(ChunkType.COMPLETE);
        if (cancelled) {
            verifyNoInteractions(bank);
            assertThat(completed.getBusinessResultCode()).isNull();
            assertThat(confirmationCapture.forTerminal(session + "-last")).isNull();
        } else {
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
