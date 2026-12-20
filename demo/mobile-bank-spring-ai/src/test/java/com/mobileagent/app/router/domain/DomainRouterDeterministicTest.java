package com.mobileagent.app.router.domain;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.ObservabilityMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomainRouterDeterministicTest {

    private ChatClient chatClient;
    private MemorySessionStateStoreAdapter sessionStore;
    private DomainRouter router;

    @BeforeEach
    void setUp() {
        chatClient = mock(ChatClient.class, Answers.RETURNS_DEEP_STUBS);
        sessionStore = mock(MemorySessionStateStoreAdapter.class);
        when(sessionStore.readOrchStatus(anyString(), any(CompiledGraph.class))).thenReturn(null);
        when(sessionStore.formatChatHistoryAsMessages(anyString(), anyInt())).thenReturn(List.of());
        when(sessionStore.formatChatHistoryAsMessages(anyString(), anyInt(), any())).thenReturn(List.of());
        when(chatClient.prompt()
                .messages(anyList())
                .call()
                .content()).thenReturn("{\"domain\":\"CHAT\"}");
        clearInvocations(chatClient);

        router = new DomainRouter(
                chatClient,
                sessionStore,
                mock(ObservabilityMetrics.class),
                routingProperties(),
                new ObjectMapper(),
                10,
                5,
                mock(CompiledGraph.class));
    }

    @Test
    void unambiguousKeywordHitsReturnImmediatelyAndUpdateLastDomain() {
        assertThat(router.route("s1", "我要转账", Set.of()).domain()).isEqualTo("TRANSFER");
        assertThat(router.route("s2", "查账单", Set.of()).domain()).isEqualTo("BILL");

        verify(chatClient, never()).prompt();
        verify(sessionStore).setLastDomain(eq("s1"), eq("TRANSFER"), anyLong());
        verify(sessionStore).setLastDomain(eq("s2"), eq("BILL"), anyLong());
    }

    @Test
    void humanServiceRequestWinsOverGenericTransferKeyword() {
        DomainRouter.DomainResult result = router.route("s1", "转人工", Set.of());

        assertThat(result.domain()).isEqualTo("CHAT");
        assertThat(result.rawResponse()).isEqualTo("DETERMINISTIC:handoff");
        verify(chatClient, never()).prompt();
        verify(sessionStore, never()).setLastDomain(eq("s1"), eq("TRANSFER"), anyLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"人工", "转人工", "转客服", "转人工客服", "人工客服", "human agent", "customer service", "Transfer me to a HUMAN AGENT"})
    void allExplicitHumanServicePhrasesStayInChat(String input) {
        DomainRouter.DomainResult result = router.route("s1", input, Set.of());

        assertThat(result.domain()).isEqualTo("CHAT");
        assertThat(result.rawResponse()).isEqualTo("DETERMINISTIC:handoff");
        verify(chatClient, never()).prompt();
    }

    @Test
    void financialTransferWithRecipientAndAmountStillRoutesToTransfer() {
        assertThat(router.route("s1", "我要转账给张三500元", Set.of()).domain())
                .isEqualTo("TRANSFER");
        verify(chatClient, never()).prompt();
    }

    @Test
    void l0PromptDeclaresHumanServicePrecedenceOverTransferKeyword() throws Exception {
        String prompt;
        try (var stream = getClass().getClassLoader()
                .getResourceAsStream("prompts/l0-domain-rules.st")) {
            assertThat(stream).isNotNull();
            prompt = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(prompt).contains("人工客服请求优先于转账");
        assertThat(prompt).contains("“转人工”中的“转”不是资金转账");
    }

    @Test
    void multipleDomainsRemainOrchestrationWithoutCallingTheModel() {
        assertThat(router.route("s1", "转账理财", Set.of()).domain()).isEqualTo("ORCHESTRATION");

        verify(chatClient, never()).prompt();
    }

    @Test
    void excludedDeterministicDomainFallsThroughWithoutReturningIt() {
        assertThat(router.route("s1", "我要转账", Set.of("TRANSFER")).domain())
                .isNotEqualTo("TRANSFER");

        verify(chatClient).prompt();
    }

    @Test
    void loanKeywordRoutesToUnsupportedWithoutCallingTheModel() {
        assertThat(router.route("s1", "我想贷款", Set.of()).domain()).isEqualTo("UNSUPPORTED");
        verify(chatClient, never()).prompt();
        verify(sessionStore, never()).setLastDomain(eq("s1"), eq("UNSUPPORTED"), anyLong());
    }

    @Test
    void sameDomainIndependentOpsRouteToOrchestration() {
        assertThat(router.route("s1", "转账给妈，再转账给爸", Set.of()).domain())
                .isEqualTo("ORCHESTRATION");
        verify(chatClient, never()).prompt();
    }

    @Test
    void balanceThenWealthPurchaseRoutesToOrchestration() {
        assertThat(router.route("s1", "先查询余额，然后再买1万的汇添富理财产品。", Set.of()).domain())
                .isEqualTo("ORCHESTRATION");
        verify(chatClient, never()).prompt();
    }

    @Test
    void wealthPlanningRoutesToOrchestration() {
        assertThat(router.route("s1", "帮我做一个理财规划", Set.of()).domain())
                .isEqualTo("ORCHESTRATION");
        verify(chatClient, never()).prompt();
    }

    @Test
    void shortAnswerUsesLastDomainWithoutCallingTheModel() {
        when(sessionStore.getLastDomain("s1")).thenReturn("TRANSFER");

        assertThat(router.route("s1", "90", Set.of()).domain()).isEqualTo("TRANSFER");

        verify(chatClient, never()).prompt();
    }

    @Test
    void slotFillAfterAssistantQuestionStaysOnLastDomainWithoutCallingTheModel() {
        when(sessionStore.getLastDomain("s1")).thenReturn("TRANSFER");
        when(sessionStore.formatChatHistoryAsMessages(eq("s1"), anyInt())).thenReturn(List.of(
                new UserMessage("我要转账"),
                new AssistantMessage("请问您要转给谁？")));

        DomainRouter.DomainResult result = router.route("s1", "奥特曼", Set.of());

        assertThat(result.domain()).isEqualTo("TRANSFER");
        assertThat(result.rawResponse()).isEqualTo("DETERMINISTIC:slot_fill");
        verify(chatClient, never()).prompt();
    }

    @Test
    void llmOrchestrationOnSlotLikeInputIsCoercedToLastDomain() {
        when(sessionStore.getLastDomain("s1")).thenReturn("TRANSFER");
        when(sessionStore.formatChatHistoryAsMessages(eq("s1"), anyInt())).thenReturn(List.of(
                new UserMessage("我要转账")));
        when(chatClient.prompt()
                .messages(anyList())
                .call()
                .content()).thenReturn("{\"domain\":\"ORCHESTRATION\"}");

        DomainRouter.DomainResult result = router.route("s1", "奥特曼", Set.of());

        assertThat(result.domain()).isEqualTo("TRANSFER");
        assertThat(result.rawResponse()).isEqualTo("LLM:coerced_from_orchestration");
    }

    private static SubGraphProperties routingProperties() {
        SubGraphProperties properties = new SubGraphProperties();
        Map<String, SubGraphProperties.DomainProps> domains = new LinkedHashMap<>();
        // Keep the production broad single-character keyword here so the
        // regression reproduces the historical "转人工" -> TRANSFER bug.
        domains.put("TRANSFER", domain("转账", "转给", "转"));
        domains.put("BILL", domain("账单", "支出", "余额"));
        domains.put("WEALTH", domain("理财", "基金"));
        domains.put("UNSUPPORTED", domain("贷款"));
        properties.setDomains(domains);
        SubGraphProperties.DeterministicProps deterministic =
                new SubGraphProperties.DeterministicProps();
        deterministic.setShortAnswerPattern(
                "^\\d+(\\.\\d+)?(元|块|万)?$|^(确认|好的|是的|对|继续|可以)$");
        properties.setDeterministic(deterministic);
        return properties;
    }

    private static SubGraphProperties.DomainProps domain(String... keywords) {
        SubGraphProperties.DomainProps domain = new SubGraphProperties.DomainProps();
        domain.setKeywords(List.of(keywords));
        return domain;
    }
}
