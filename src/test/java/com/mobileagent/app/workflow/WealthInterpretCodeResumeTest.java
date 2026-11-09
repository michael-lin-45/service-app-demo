package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.*;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class WealthInterpretCodeResumeTest {
    @ParameterizedTest @ValueSource(strings={"VALID","UNKNOWN","CANCEL"})
    void realInterruptedGraphResumesByCodeOrRejectsItWhileCancellationWins(String mode) throws Exception {
        var extract=mock(ChatModel.class);
        when(extract.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("{\"productName\":null}")))));
        var generate=mock(ChatModel.class);
        when(generate.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("selected English answer"))))));
        var service=mock(RagKnowledgeService.class);String selected=ProductCatalog.find("WL-XNY-JJ").orElseThrow().name();
        when(service.retrieve(any(),any())).thenReturn(ProductCatalogRagKnowledgeService.catalogFallbackOnly(selected));
        @SuppressWarnings("unchecked") ObjectProvider<RagKnowledgeService> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        var registry=new SubGraphRegistry(new SubGraphProperties());
        registry.register("WEALTH_INTERPRET","controlled interpretation","{}",false,"CONSULTATION",null);
        var definition=new WealthInterpretGraphConfig(extract,MemorySaver::new,new com.mobileagent.app.mock.MockBankingService(),ChatClient.builder(generate).build(),
                new ObjectMapper(),registry,null,provider,true);
        var graph=definition.wealthInterpretGraph();
        var engine=new GraphExecutionEngine(registry,mock(ObservabilityMetrics.class),mock(MetricsRegistry.class));
        String session="code-resume-"+mode, thread=session+"-graph";
        var first=new TurnContext.Frozen(session+"-first","en-US",null);TurnContext.open(session,first);TurnContext.bindCurrent(first);
        try {
            var firstChunks=engine.executeGraph(graph,"WEALTH_INTERPRET",new HashMap<>(Map.of("messages","Explain a wealth product")),thread)
                    .collectList().block(Duration.ofSeconds(10));
            assertThat(firstChunks.get(firstChunks.size()-1).getType()).isEqualTo(ChunkType.INTERRUPTED);
            verifyNoInteractions(service);verify(generate,never()).stream(any(Prompt.class));
            TurnContext.close(session,first.turnId());
            var second=new TurnContext.Frozen(session+"-second","en-US",mode.equals("UNKNOWN")?"FAKE-CODE":"WL-XNY-JJ");
            TurnContext.open(session,second);TurnContext.bindCurrent(second);
            try {
                if(mode.equals("UNKNOWN")) {
                    var chunks=engine.resumeGraph(graph,"WEALTH_INTERPRET","this one",thread).collectList().block(Duration.ofSeconds(10));
                    assertThat(chunks.get(chunks.size()-1).getType()).isEqualTo(ChunkType.ERROR);
                    assertThat(chunks).noneMatch(c->c.getType()==ChunkType.COMPLETE);
                    verifyNoInteractions(service);verify(generate,never()).stream(any(Prompt.class));
                } else {
                    var chunks=(mode.equals("CANCEL")?engine.cancelGraph(graph,"WEALTH_INTERPRET",thread,"cancel")
                            :engine.resumeGraph(graph,"WEALTH_INTERPRET","this one",thread)).collectList().block(Duration.ofSeconds(10));
                    assertThat(chunks.get(chunks.size()-1).getType()).isEqualTo(ChunkType.COMPLETE);
                    if(mode.equals("VALID")) {
                        verify(service).retrieve(eq(selected),any());
                        assertThat(chunks).anyMatch(c->"selected English answer".equals(c.getContent()));
                    } else {verifyNoInteractions(service);verify(generate,never()).stream(any(Prompt.class));}
                }
                verify(extract,times(1)).call(any(Prompt.class));
            } finally {TurnContext.close(session,second.turnId());}
        } finally {TurnContext.close(session,first.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear();}
    }
}
