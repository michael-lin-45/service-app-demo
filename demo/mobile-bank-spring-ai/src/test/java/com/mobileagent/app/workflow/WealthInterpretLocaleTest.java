package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.rag.RagKnowledgeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WealthInterpretLocaleTest {
    @Test
    void noEvidenceUsesFrozenEnglishLocaleOnBothOutputChannels() throws Exception {
        Map<String, Object> result = execute("Unlisted ETF", "en-US");
        String answer = (String) result.get("_outputContent");
        assertThat(answer).isEqualTo("I cannot provide an evidence-based explanation of “Unlisted ETF” at this time. Please check the product name or choose another product currently offered by this bank.");
        @SuppressWarnings("unchecked")
        List<ChatResponse> responses = ((Flux<ChatResponse>) result.get("streaming_output")).collectList().block();
        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).getResult().getOutput().getText()).isEqualTo(answer);
        assertThat(result).containsEntry("_outputType", "TEXT").containsEntry("_isFinal", true);
    }

    @Test
    void chineseAndAbsentLocaleKeepOriginalAnswer() throws Exception {
        for (String locale : new String[] { "zh-CN", null }) {
            assertThat(execute("火星度假理财", locale).get("_outputContent"))
                    .isEqualTo(WealthInterpretGraphConfig.buildNoEvidenceAnswer("火星度假理财"));
        }
    }

    @Test
    void englishNoEvidenceProjectsChineseTokensInTheProductName() {
        assertThat(WealthInterpretGraphConfig.buildNoEvidenceAnswer("黄金 ETH A", "en-US"))
                .contains("Gold ETH A")
                .doesNotContain("黄金");
        assertThat(WealthInterpretGraphConfig.buildNoEvidenceAnswer("稳利宝稳健版", "en-US"))
                .contains("Steady Gain Balanced")
                .doesNotContain("稳利宝");
    }

    @Test
    void blankProductNameUsesEnglishPlaceholder() {
        assertThat(WealthInterpretGraphConfig.buildNoEvidenceAnswer(null, "en-US"))
                .contains("“this product”").doesNotContain("该产品");
    }

    @Test
    void missingProductQuestionUsesStateLocale() throws Exception {
        OverAllState state = mock(OverAllState.class);
        when(state.value("turn.locale")).thenReturn(Optional.of("en-US"));
        WealthInterpretGraphConfig graph = new WealthInterpretGraphConfig(null, null, null, null, null, null, null, null, false);
        Method method = WealthInterpretGraphConfig.class.getDeclaredMethod("paramRouterNode", OverAllState.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) method.invoke(graph, state);
        assertThat(result).containsEntry("_paramName", "ASK_PRODUCT_NAME");
        assertThat(result.get("_question").toString()).startsWith("Which wealth product would you like me to explain?");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> execute(String name, String locale) throws Exception {
        OverAllState state = mock(OverAllState.class);
        when(state.value("wealthInterpret.productName")).thenReturn(Optional.of(name));
        when(state.value("turn.locale")).thenReturn(Optional.ofNullable(locale));
        ObjectProvider<RagKnowledgeService> provider = mock(ObjectProvider.class);
        WealthInterpretGraphConfig graph = new WealthInterpretGraphConfig(null, null, null, null, null, null, null, provider, false);
        Method method = WealthInterpretGraphConfig.class.getDeclaredMethod("executeWealthInterpretNode", OverAllState.class);
        method.setAccessible(true);
        Map<String, Object> result = (Map<String, Object>) method.invoke(graph, state);
        verify(provider).getIfAvailable();
        return result;
    }
}
