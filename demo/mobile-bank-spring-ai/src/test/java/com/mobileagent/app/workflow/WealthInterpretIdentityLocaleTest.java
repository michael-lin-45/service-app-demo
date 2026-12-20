package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class WealthInterpretIdentityLocaleTest {
    @SuppressWarnings("unchecked")
    private Map<String,Object> invoke(WealthInterpretGraphConfig graph,String method,OverAllState state) throws Exception {
        Method m=WealthInterpretGraphConfig.class.getDeclaredMethod(method,OverAllState.class);m.setAccessible(true);
        return (Map<String,Object>)m.invoke(graph,state);
    }
    @Test void explicitCodeWinsBeforeExtractionAndPreservesCancellation() throws Exception {
        var model=mock(ChatModel.class);
        var graph=new WealthInterpretGraphConfig(model,null,null,null,new ObjectMapper(),null,null,null,false);
        String name=ProductCatalog.find("WL-XNY-JJ").orElseThrow().name();
        var state=new OverAllState(Map.of("turn.productCode","WL-XNY-JJ","wealthInterpret.productName","another old product"));
        assertThat(invoke(graph,"extractParamsNode",state)).containsEntry("wealthInterpret.productName",name);
        assertThat(invoke(graph,"extractParamsNode",new OverAllState(Map.of("turn.productCode","WL-XNY-JJ","_cancelSignal",true))))
                .containsEntry("_cancelSignal",true).doesNotContainKey("wealthInterpret.productName");
        verifyNoInteractions(model);
    }
    @Test void unknownOrNameDisguisedAsCodeCannotFallThroughToAnotherProduct() throws Exception {
        var model = mock(ChatModel.class);
        var graph = new WealthInterpretGraphConfig(model, null, null, null, new ObjectMapper(), null, null, null, false);
        for (String code : List.of("FAKE-CODE", ProductCatalog.find("WL-XNY-JJ").orElseThrow().name())) {
            var state = new OverAllState(Map.of("turn.productCode", code, "wealthInterpret.productName", "旧会话产品"));
            assertThat(invoke(graph, "executeWealthInterpretNode", state)).containsEntry(
                    "_outputContent", WealthInterpretGraphConfig.buildNoEvidenceAnswer(code));
        }
        verifyNoInteractions(model);
    }

    @Test void typedFundCodeOverridesOldCheckpointAndRetainsKnownCodeResolution() throws Exception {
        var model = mock(ChatModel.class);
        var graph = new WealthInterpretGraphConfig(model, null, null, null, new ObjectMapper(), null, null, null, false);
        for (String code : List.of("519066", "123456")) {
            var state = new OverAllState(Map.of("_latestUserInput", "基金" + code + "的最新收益",
                    "wealthInterpret.productName", "稳利宝", "wealthInterpret.productCode", "WLB"));
            var extracted = invoke(graph, "extractParamsNode", state);
            assertThat(extracted).containsEntry("wealthInterpret.productCode", code);
            if (code.equals("519066")) {
                assertThat(extracted).containsEntry("wealthInterpret.productName", "汇添富蓝筹稳健混合");
            } else {
                assertThat(invoke(graph, "executeWealthInterpretNode", new OverAllState(extracted)))
                        .containsEntry("_outputContent", WealthInterpretGraphConfig.buildNoEvidenceAnswer("123456"))
                        .containsEntry("_knowledgeEvidence", Map.of());
            }
        }
        verifyNoInteractions(model);
    }
    @ParameterizedTest
    @CsvSource({"en-US, Code WL-XNY-JJ, Purchase availability PURCHASABLE",
                "zh-CN, 产品代码 WL-XNY-JJ, 购买能力 PURCHASABLE"})
    void actualExecutionUsesSelectedIdentityAndLocalizedProductCard(String locale, String codeLabel, String capabilityLabel) throws Exception {
        var model=mock(ChatModel.class);var prompts=new ArrayList<Prompt>();
        when(model.stream(any(Prompt.class))).thenAnswer(call->{prompts.add(call.getArgument(0));
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("controlled answer")))));});
        var service=mock(RagKnowledgeService.class);
        String name=ProductCatalog.find("WL-XNY-JJ").orElseThrow().name();
        when(service.retrieve(any(),any())).thenReturn(ProductCatalogRagKnowledgeService.catalogFallbackOnly(name));
        @SuppressWarnings("unchecked") ObjectProvider<RagKnowledgeService> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        var graph=new WealthInterpretGraphConfig(null,null,new com.mobileagent.app.mock.MockBankingService(),ChatClient.builder(model).build(),new ObjectMapper(),null,null,provider,true);
        var state=new OverAllState(Map.of("turn.productCode","WL-XNY-JJ","turn.locale",locale,
                "wealthInterpret.productName","old wrong product","_latestUserInput","Tell me more about the first one"));
        var output=invoke(graph,"executeWealthInterpretNode",state);
        @SuppressWarnings("unchecked") var stream=(Flux<ChatResponse>)output.get("streaming_output");
        var chunks = stream.collectList().block();
        assertThat(chunks).isNotEmpty();
        String card = chunks.get(0).getResult().getOutput().getText().lines().findFirst().orElseThrow();
        assertThat(card).startsWith("- ").contains(codeLabel, capabilityLabel);
        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(1).getResult().getOutput().getText()).isEqualTo("controlled answer");
        assertThat(chunks.get(2).getResult().getOutput().getText()).contains("product:WL-XNY-JJ");
        verify(service).retrieve(eq(name),any());
        assertThat(prompts).hasSize(1);
        String system=prompts.get(0).getSystemMessage().getText();
        assertThat(system).contains("WL-XNY-JJ");
        if ("en-US".equals(locale)) {
            assertThat(system).contains("Not available", "Reply in English").doesNotContain("该信息暂未获取");
        }
        assertThat(state.value("wealthInterpret.productName").orElse("")).isEqualTo("old wrong product");
    }

    @ParameterizedTest
    @CsvSource({"zh-CN, 补充解读生成超时", "en-US, The additional explanation timed out"})
    void timedOutSupplementDiscardsIncompleteOutputAndCancelsModel(String locale, String notice) {
        var partial = new ChatResponse(List.of(new Generation(new AssistantMessage("unfinished text"))));
        AtomicBoolean cancelled = new AtomicBoolean();
        StepVerifier.withVirtualTime(() -> WealthInterpretGraphConfig.boundedSupplement(
                        Flux.just(partial).concatWith(Flux.never()).doOnCancel(() -> cancelled.set(true)), locale))
                .expectSubscription()
                .expectNoEvent(Duration.ofSeconds(29))
                .thenAwait(Duration.ofSeconds(1))
                .assertNext(response -> assertThat(response.getResult().getOutput().getText()).startsWith(notice))
                .verifyComplete();
        assertThat(cancelled).isTrue();
    }
}
