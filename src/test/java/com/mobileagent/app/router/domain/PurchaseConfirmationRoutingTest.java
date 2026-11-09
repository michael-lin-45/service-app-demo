package com.mobileagent.app.router.domain;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.ObservabilityMetrics;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.client.ChatClient;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PurchaseConfirmationRoutingTest {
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
        // Same broad words as the production YAML, including the historical collision on 账户.
        var properties = new SubGraphProperties();
        var domains = new LinkedHashMap<String, SubGraphProperties.DomainProps>();
        domains.put("BILL", keywords("账户", "余额", "账单"));
        domains.put("WEALTH", keywords("基金", "购买", "买入"));
        domains.put("TRANSFER", keywords("转账", "付款"));
        domains.put("UNSUPPORTED", keywords("贷款")); properties.setDomains(domains);
        var client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        var router = new DomainRouter(client, mock(MemorySessionStateStoreAdapter.class), mock(ObservabilityMetrics.class),
                properties, new ObjectMapper(), 10, 5, mock(CompiledGraph.class));
        assertThat(router.route("purchase-confirmation", input, Set.of()).domain()).isEqualTo(domain);
        verify(client, never()).prompt();
        if (!domain.equals("ORCHESTRATION") && !domain.equals("UNSUPPORTED"))
            assertThat(router.findDomainsInInput(input)).containsExactly(domain);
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
