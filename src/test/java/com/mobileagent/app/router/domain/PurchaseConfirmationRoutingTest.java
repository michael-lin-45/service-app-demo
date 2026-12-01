package com.mobileagent.app.router.domain;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.memory.model.ActiveAgentInfo;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.observability.ObservabilityMetrics;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PurchaseConfirmationRoutingTest {
    private static final String SESSION_ID = "purchase-confirmation";
    private static final String R21_REPLY = "基金名称：汇添富稳健债券，购买金额：10000元，扣款账户：尾号****1234 储蓄卡";
    private static final String R21_PREVIEW = """
            请确认以下购买信息：
            基金名称: 汇添富稳健债券
            基金代码: HTF-WJ
            风险等级: R2
            购买金额: 10000.0 元
            扣款账户: 尾号****1234 储蓄卡
            净值: 1.25
            预计份额: 8000.0
            回复「确认」，或复述基金名称、购买金额和扣款账户尾号。
            """;
    private static final String R21_MARKDOWN_PREVIEW = """
            📋 **基金购买交易预览**

            您即将购买的基金详情如下：
            • **基金名称**：汇添富稳健债券 (HTF-WJ)
            • **风险等级**：R2（中低风险）
            • **购买金额**：10,000.00 元
            • **扣款账户**：尾号 ****1234 储蓄卡
            • **最新净值**：1.25
            • **预计确认份额**：约 8,000.00 份

            ⚠️ **请完整复述以下三项信息进行最终确认（必须完全匹配）：**
            1. 基金名称：**汇添富稳健债券**
            2. 购买金额：**10,000.0 元**
            3. 扣款账户：**尾号 ****1234 储蓄卡**

            请回复您的复述内容，核对无误后将为您提交订单。
            """;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "确认购买基金519066金额10000元扣款账户尾号1234|WEALTH",
            "购买基金519066金额10000元支付账户尾号1234|WEALTH",
            "请帮我买入基金519066金额10000元付款账户尾号1234|WEALTH",
            "转账500元扣款账户尾号1234|TRANSFER",
            "查询扣款账户|BILL",
            "查询付款账户|BILL",
            "查询购买基金的扣款账户|ORCHESTRATION",
            "确认购买基金519066金额10000元扣款账户尾号1234然后查询账户|ORCHESTRATION",
            "先查询扣款账户余额然后购买基金519066|ORCHESTRATION",
            "购买基金519066再购买基金000001|ORCHESTRATION",
            "我要贷款然后购买基金519066|UNSUPPORTED"
    })
    void paymentAccountIsATransactionArgumentAndIndependentOperationsStillOrchestrate(String input, String domain) {
        var client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        var router = newRouter(client, mock(MemorySessionStateStoreAdapter.class), mock(CompiledGraph.class));
        assertThat(router.route(SESSION_ID, input, Set.of()).domain()).isEqualTo(domain);
        verify(client, never()).prompt();
        if (!domain.equals("ORCHESTRATION") && !domain.equals("UNSUPPORTED"))
            assertThat(router.findDomainsInInput(input)).containsExactly(domain);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            R21_REPLY,
            "基金名称: 汇添富稳健债券\n购买金额: 10,000.00 元\n扣款账户: 尾号****1234 储蓄卡"
    })
    void completeMatchingReplyStaysWithTheActivePurchase(String reply) {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var client = mock(ChatClient.class);
        var state = pendingPurchase(R21_PREVIEW);
        when(store.getDomainState(SESSION_ID, "_wealthState")).thenReturn(state);
        var router = newRouter(client, store, mock(CompiledGraph.class));

        var result = router.route(SESSION_ID, reply, Set.of());
        assertThat(result.domain()).isEqualTo("WEALTH");
        assertThat(result.rawResponse()).isEqualTo("DETERMINISTIC:slot_fill");
        verifyNoInteractions(client);
        assertThat(state.getActiveAgent().getThreadId()).isEqualTo(SESSION_ID + "-WEALTH_PURCHASE-original");
    }

    @Test
    void markdownPreviewMatchesOnlyWhenItsRepeatedFieldsAgree() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var client = mock(ChatClient.class);
        var router = newRouter(client, store, mock(CompiledGraph.class));
        when(store.getDomainState(SESSION_ID, "_wealthState")).thenReturn(
                pendingPurchase(R21_MARKDOWN_PREVIEW),
                pendingPurchase(R21_MARKDOWN_PREVIEW.replace("**10,000.0 元**", "**10,001.0 元**")));

        var matching = router.route(SESSION_ID, R21_REPLY, Set.of());
        assertThat(matching.domain()).isEqualTo("WEALTH");
        assertThat(matching.rawResponse()).isEqualTo("DETERMINISTIC:slot_fill");
        assertThat(router.route(SESSION_ID, R21_REPLY, Set.of()).domain()).isEqualTo("ORCHESTRATION");
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "基金名称：其他债券，购买金额：10000元，扣款账户：尾号****1234 储蓄卡|ORCHESTRATION",
            "基金名称：汇添富稳健债券，购买金额：10001元，扣款账户：尾号****1234 储蓄卡|ORCHESTRATION",
            "基金名称：汇添富稳健债券，购买金额：10000元，扣款账户：尾号****5678 理财户|ORCHESTRATION",
            "基金名称：汇添富稳健债券，扣款账户：尾号****1234 储蓄卡|ORCHESTRATION",
            "基金名称：汇添富稳健债券，购买金额：10000元|WEALTH",
            "查询扣款账户余额|BILL",
            R21_REPLY + "，查询账单|ORCHESTRATION",
            R21_REPLY + "然后查询账户余额|ORCHESTRATION",
            R21_REPLY + "再购买基金519066|ORCHESTRATION",
            R21_REPLY + "，转人工|CHAT"
    })
    void otherInputsRetainOrdinaryRoutingWhilePurchaseWaits(String reply, String domain) {
        var store = mock(MemorySessionStateStoreAdapter.class);
        when(store.getDomainState(SESSION_ID, "_wealthState")).thenReturn(pendingPurchase(R21_PREVIEW));
        var router = newRouter(mock(ChatClient.class), store, mock(CompiledGraph.class));

        var result = router.route(SESSION_ID, reply, Set.of());
        assertThat(result.domain()).isEqualTo(domain);
        assertThat(result.rawResponse()).isNotEqualTo("DETERMINISTIC:slot_fill");
    }

    @Test
    void onlyTheCurrentUnexpiredPurchaseConfirmationThreadCanUseTheSpecialRoute() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var router = newRouter(mock(ChatClient.class), store, mock(CompiledGraph.class));
        var expired = pendingPurchase(R21_PREVIEW);
        expired.getActiveAgent().setExpiresAt(0);
        var choosingAccount = pendingPurchase("请选择扣款账户：\n1. 尾号****1234 储蓄卡");
        var differentIntention = pendingPurchase(R21_PREVIEW);
        differentIntention.getActiveAgent().setIntent("WEALTH_INTERPRET");
        var missingThread = pendingPurchase(R21_PREVIEW);
        missingThread.getActiveAgent().setThreadId("");
        when(store.getDomainState(SESSION_ID, "_wealthState"))
                .thenReturn(null, expired, choosingAccount, differentIntention, missingThread);
        when(store.getDomainState("other-session", "_wealthState")).thenReturn(pendingPurchase(R21_PREVIEW));

        for (int i = 0; i < 5; i++) {
            assertThat(router.route(SESSION_ID, R21_REPLY, Set.of()).domain()).isEqualTo("ORCHESTRATION");
        }
        verify(store, never()).getDomainState("other-session", "_wealthState");
    }

    @Test
    void excludedWealthAndWaitingOrchestrationKeepPriority() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var orchestration = mock(CompiledGraph.class);
        var router = newRouter(mock(ChatClient.class), store, orchestration);
        when(store.getDomainState(SESSION_ID, "_wealthState")).thenReturn(pendingPurchase(R21_PREVIEW));

        assertThat(router.route(SESSION_ID, R21_REPLY, Set.of("WEALTH")).domain()).isEqualTo("ORCHESTRATION");
        when(store.readOrchStatus(SESSION_ID, orchestration)).thenReturn("WAITING_USER");
        assertThat(router.route(SESSION_ID, R21_REPLY, Set.of()).rawResponse()).isEqualTo("ORCHESTRATION:active");
        assertThat(router.route(SESSION_ID, R21_REPLY + "，转人工", Set.of()).domain()).isEqualTo("CHAT");
        verify(store, never()).getDomainState(SESSION_ID, "_wealthState");
    }

    private static DomainState pendingPurchase(String question) {
        long now = System.currentTimeMillis();
        var active = new ActiveAgentInfo("WEALTH_PURCHASE",
                SESSION_ID + "-WEALTH_PURCHASE-original", now, now + 60_000);
        active.setLastQuestion(question);
        var state = new DomainState("WEALTH");
        state.setActiveAgent(active);
        return state;
    }

    private static DomainRouter newRouter(ChatClient client, MemorySessionStateStoreAdapter store,
                                          CompiledGraph orchestrationGraph) {
        // Same broad words as the production YAML, including the historical collision on 账户.
        var properties = new SubGraphProperties();
        var domains = new LinkedHashMap<String, SubGraphProperties.DomainProps>();
        domains.put("BILL", keywords("账户", "余额", "账单"));
        domains.put("WEALTH", keywords("基金", "购买", "买入"));
        domains.put("TRANSFER", keywords("转账", "付款"));
        domains.put("UNSUPPORTED", keywords("贷款")); properties.setDomains(domains);
        return new DomainRouter(client, store, mock(ObservabilityMetrics.class),
                properties, new ObjectMapper(), 10, 5, orchestrationGraph);
    }

    private static SubGraphProperties.DomainProps keywords(String... values) {
        var props = new SubGraphProperties.DomainProps(); props.setKeywords(List.of(values)); return props;
    }

    @Test void excludingWealthStillAppliesToTheNormalizedTransaction() {
        var properties = new SubGraphProperties();
        properties.setDomains(Map.of("WEALTH", keywords("基金", "购买"), "BILL", keywords("账户")));
        var client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(client.prompt().messages(anyList()).call().content()).thenReturn("{\"domain\":\"CHAT\"}");
        clearInvocations(client);
        var router = new DomainRouter(client, mock(MemorySessionStateStoreAdapter.class), mock(ObservabilityMetrics.class),
                properties, new ObjectMapper(), 10, 5, mock(CompiledGraph.class));
        assertThat(router.route("excluded-purchase", "确认购买基金519066金额10000元扣款账户尾号1234", Set.of("WEALTH")).domain())
                .isEqualTo("CHAT");
        verify(client).prompt();
    }
}
