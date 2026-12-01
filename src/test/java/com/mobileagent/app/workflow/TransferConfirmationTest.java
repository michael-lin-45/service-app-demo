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
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.math.BigDecimal;
import java.time.Duration;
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
                new MockBankingService.TransferResult(true, "Alex", AMOUNT, null, "TXN-test", "ok"));
        SubGraphRegistry registry = new SubGraphRegistry(new SubGraphProperties());
        registry.register("TRANSFER", "simulated transfer", "{}", false, "TRANSACTION", null);
        TransferGraphConfig definition = new TransferGraphConfig(extract, MemorySaver::new,
                bank, new ObjectMapper(), registry, null);
        var graph = definition.transferGraph();
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
        String session = "transfer-confirm-" + locale;
        String thread = session + "-graph";

        StreamChunk preview = terminal(session, "first", locale,
                () -> engine.executeGraph(graph, "TRANSFER",
                        new HashMap<>(Map.of("messages", "Transfer CNY 500 to Alex")), thread));
        assertThat(preview.getType()).isEqualTo(ChunkType.INTERRUPTED);
        assertThat(preview.getQuestion()).contains("Alex", "CNY 500");
        verifyNoInteractions(bank);

        StreamChunk stillPending = terminal(session, "review", locale,
                () -> engine.resumeGraph(graph, "TRANSFER", "Confirm nothing yet", thread));
        assertThat(stillPending.getType()).isEqualTo(ChunkType.INTERRUPTED);
        verifyNoInteractions(bank);

        StreamChunk completed = terminal(session, "last", locale,
                () -> engine.resumeGraph(graph, "TRANSFER", finalAnswer, thread));
        assertThat(completed.getType()).isEqualTo(ChunkType.COMPLETE);
        if (cancelled) {
            verifyNoInteractions(bank);
            assertThat(completed.getBusinessResultCode()).isNull();
        } else {
            verify(bank).executeTransfer("Alex", AMOUNT, null);
            verifyNoMoreInteractions(bank);
            assertThat(completed.getBusinessResultCode()).isEqualTo("SUCCESS");
        }
    }

    private StreamChunk terminal(String session, String turn, String locale, Supplier<Flux<StreamChunk>> call) {
        var context = new TurnContext.Frozen(session + "-" + turn, locale, null);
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
