package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.i18n.CatalogRecommendationCards;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.ProductInteractionIssuer;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RecommendationCardsSourceTest {
    private static final String INTENT = "WEALTH_FILTER";
    private static final String SESSION = "recommend-shortcut-session";
    private static final String THREAD = SESSION + "-filter";

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "zh-CN | 看看有什么理财产品 | 基金 | 您想了解哪方面的产品",
            "en-US | I'd like to explore wealth products. | fund | What products"
    }, quoteCharacter = '"')
    void browseShortcutWaitsForARealFundSelectionAndSignsItsCatalogCard(
            String locale, String initial, String answer, String expectedQuestion) throws Exception {
        var run = newFilter();
        // With the previous graph this exact model response filled the type and skipped askClarify.
        when(run.model().call(any(Prompt.class))).thenReturn(modelAnswer("理财"));
        var first = new TurnContext.Frozen("shortcut-entry", locale, null);
        TurnContext.open(SESSION, first);
        try {
            var result = start(run, initial, false);
            assertThat(result.getType()).isEqualTo(ChunkType.INTERRUPTED);
            assertThat(result.getQuestion()).startsWith(expectedQuestion);
            assertThat(result.getCards()).isNullOrEmpty();
            verifyNoInteractions(run.model());
        } finally {
            TurnContext.close(SESSION, first.turnId());
        }

        var selected = new TurnContext.Frozen("shortcut-selected-fund", locale, null);
        TurnContext.open(SESSION, selected);
        try {
            var result = run.engine().resumeGraph(run.graph(), INTENT, answer, THREAD).blockLast(Duration.ofSeconds(10));
            assertThat(result.getType()).isEqualTo(ChunkType.COMPLETE);
            var signerKey = new byte[32];
            var issuer = ProductInteractionIssuer.fromConfiguration("mbank-demo", "mobile-ai-bank-agent",
                    "test-key", Base64.getEncoder().encodeToString(signerKey));
            var cards = issuer.attach(result.getCards(), SESSION, selected.turnId(), INTENT);
            var product = firstProduct(cards);
            assertThat(product.get("code")).isEqualTo("HTF-WJ");
            assertThat(product.get("buyEnabled")).isEqualTo(true);
            verifyCatalogSignature((String) product.get("interaction"), signerKey, selected.turnId());
            // Exact product-type selections use the deterministic branch in WealthFilter.
            verifyNoInteractions(run.model());
        } finally {
            TurnContext.close(SESSION, selected.turnId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"理财", "看看有什么固收理财产品", "给我看看有哪些财富产品"})
    void inputsOtherThanTheShortcutStillUseTheExistingFilterFlow(String input) throws Exception {
        var run = newFilter();
        when(run.model().call(any(Prompt.class))).thenReturn(modelAnswer("理财"));
        var turn = new TurnContext.Frozen("explicit-wealth", "zh-CN", null);
        TurnContext.open(SESSION, turn);
        try {
            var result = start(run, input, false);
            assertThat(result.getType()).isEqualTo(ChunkType.COMPLETE);
            assertThat(firstProduct(result.getCards()).get("code")).isEqualTo("WLB-WJ");
            if ("理财".equals(input)) {
                verifyNoInteractions(run.model());
            } else {
                verify(run.model()).call(any(Prompt.class));
            }
        } finally {
            TurnContext.close(SESSION, turn.turnId());
        }
    }

    @Test
    void cancelSignalStillWinsOverBrowseShortcut() throws Exception {
        var run = newFilter();
        var turn = new TurnContext.Frozen("cancelled-shortcut", "zh-CN", null);
        TurnContext.open(SESSION, turn);
        try {
            var result = start(run, "看看有什么理财产品", true);
            assertThat(result.getContent()).contains("取消");
            assertThat(result.getCards()).isNullOrEmpty();
            verifyNoInteractions(run.model());
        } finally {
            TurnContext.close(SESSION, turn.turnId());
        }
    }

    private static FilterRun newFilter() throws Exception {
        var model = mock(ChatModel.class);
        var registry = new SubGraphRegistry(new SubGraphProperties());
        registry.register(INTENT, "filter", "{}", false, "CONSULTATION", null);
        var graph = new WealthFilterGraphConfig(model, MemorySaver::new, new MockBankingService(), new ObjectMapper(),
                registry, null, new SharedProductCatalogReader()).wealthFilterGraph();
        var engine = new GraphExecutionEngine(registry, mock(ObservabilityMetrics.class), mock(MetricsRegistry.class));
        return new FilterRun(model, engine, graph);
    }

    private static StreamChunk start(FilterRun run, String input, boolean cancelled) {
        var state = new HashMap<String, Object>(Map.of("messages", input, "_latestUserInput", input,
                "_sessionId", SESSION, "_cancelSignal", cancelled));
        return run.engine().executeGraph(run.graph(), INTENT, state, THREAD).blockLast(Duration.ofSeconds(10));
    }

    private static ChatResponse modelAnswer(String productType) {
        String json = productType == null ? "{\"productType\":null}" : "{\"productType\":\"" + productType + "\"}";
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }

    private static Map<?, ?> firstProduct(List<Map<String, Object>> cards) {
        assertThat(cards).isNotEmpty();
        return (Map<?, ?>) ((List<?>) cards.get(0).get("products")).get(0);
    }

    private static void verifyCatalogSignature(String token, byte[] key, String turn) throws Exception {
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);
        assertThat(parts[0]).isEqualTo("OBS_INTERACTION_BINDING_V2");
        var decoder = Base64.getUrlDecoder();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        assertThat(decoder.decode(parts[2])).isEqualTo(mac.doFinal(parts[1].getBytes(StandardCharsets.US_ASCII)));
        var binding = new ObjectMapper().readTree(decoder.decode(parts[1]));
        assertThat(binding.path("productCode").asText()).isEqualTo("HTF-WJ");
        assertThat(binding.path("sessionId").asText()).isEqualTo(SESSION);
        assertThat(binding.path("turnId").asText()).isEqualTo(turn);
    }

    private record FilterRun(ChatModel model, GraphExecutionEngine engine, CompiledGraph graph) {}

    @Test void realFilterNodeCarriesOnlyItsServerSelectedCatalogProduct() {
        var service = new MockBankingService();
        var graph = new WealthFilterGraphConfig(null, null, service, null, null, null, new SharedProductCatalogReader());
        var state = new OverAllState(Map.of("wealthFilter_riskLevel", "稳健", "wealthFilter_productType", "基金", "wealthFilter_focusArea", "全部"));
        Map<?,?> output = ReflectionTestUtils.invokeMethod(graph, "executeWealthFilterNode", state);
        var cards = (List<?>) output.get("__readonlyCards");
        var row = (Map<?,?>) ((List<?>) ((Map<?,?>) cards.get(0)).get("products")).get(0);
        assertEquals("HTF-WJ", row.get("code"));
        assertTrue(String.valueOf(output.get("_outputContent")).contains("汇添富稳健债券"));
        assertEquals(com.mobileagent.app.mock.ProductCatalog.capabilityOf("HTF-WJ") == com.mobileagent.app.mock.ProductCatalog.PurchaseCapability.PURCHASABLE, row.get("buyEnabled"));
        var issuer = com.mobileagent.app.observability.ProductInteractionIssuer.fromConfiguration("mbank-demo", "mobile-ai-bank-agent", "key", Base64.getEncoder().encodeToString(new byte[32]));
        @SuppressWarnings("unchecked") var bound = issuer.attach((List<Map<String,Object>>) cards, "session", "turn", "WEALTH_FILTER");
        assertTrue(String.valueOf(((Map<?,?>)((List<?>)bound.get(0).get("products")).get(0)).get("interaction")).startsWith("OBS_INTERACTION_BINDING_V2."));
    }
    @Test void unknownOrMissingSelectedIdentityIsNoData() {
        var catalog = new SharedProductCatalogReader().snapshot().products();
        assertTrue(CatalogRecommendationCards.from(List.of("forged-code"), catalog, "zh-CN").isEmpty());
        assertTrue(CatalogRecommendationCards.from(List.of(), catalog, "zh-CN").isEmpty());
        var result = new MockBankingService().wealthFilter("稳健", "理财", "不存在的投向", "zh-CN");
        assertTrue(result.selectedCodes().isEmpty());
        assertTrue(result.cards().isEmpty());
    }
}
