package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BankLayeredIntentRouterTest {
    private static final BankLayeredIntentRouter.Context EMPTY = new BankLayeredIntentRouter.Context(null, null, null, List.of());
    private BankLayeredIntentRouter router(Model model) {
        return new BankLayeredIntentRouter(() -> model, GlobalOpenTelemetry.getTracer("router-test"),
                Map.of("WEALTH", Set.of("基金"), "ACCOUNT", Set.of("余额")),
                Map.of("WEALTH", Set.of("WEALTH_INTERPRET", "WEALTH_FILTER"), "ACCOUNT", Set.of("ACCOUNT_QUERY")));
    }
    private Model response(String json) {
        var model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                AssistantMessage.builder().content(json).build()));
        return model;
    }
    @Test void explicitSingleDomainAndInactiveContextNeedNoModel() {
        var model = mock(Model.class);
        var router = router(model);
        assertEquals("WEALTH", router.domain("基金519066怎么样？", EMPTY));
        assertEquals(BankLayeredIntentRouter.ContextDecision.SWITCH, router.context("基金519066怎么样？", EMPTY));
        verifyNoInteractions(model);
    }
    @Test void conflictingDomainsUseModelInsteadOfFirstKeyword() {
        var model = response("{\"domain\":\"WEALTH\"}");
        assertEquals("WEALTH", router(model).domain("先查余额再看基金", EMPTY));
        verify(model).invoke(any(List.class));
    }
    @Test void followDecisionReceivesTheActualPendingQuestion() {
        var model = response("{\"route_type\":\"FOLLOW\"}");
        var context = new BankLayeredIntentRouter.Context("WEALTH_INTERPRET", "WEALTH", "请提供产品代码", List.of("想了解一只基金"));
        assertEquals(BankLayeredIntentRouter.ContextDecision.FOLLOW, router(model).context("519066", context));
        @SuppressWarnings("unchecked") ArgumentCaptor<List<BaseMessage>> messages = ArgumentCaptor.forClass(List.class);
        verify(model).invoke(messages.capture());
        assertTrue(messages.getValue().get(0).getContentAsString().contains("请提供产品代码"));
        assertEquals("519066", messages.getValue().get(messages.getValue().size() - 1).getContentAsString());
    }
    @Test void foreignIntentCannotDispatchOutsideRegisteredDomain() {
        var model = response("{\"intent_name\":\"TRANSFER\",\"rewritten_input\":\"转账\"}");
        assertThrows(IllegalStateException.class, () -> router(model).intent("WEALTH", "基金519066怎么样？", EMPTY));
    }
    @Test void blankRewritePreservesOriginalQuestion() {
        var model = response("{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"\"}");
        var result = router(model).intent("WEALTH", "基金519066怎么样？", EMPTY);
        assertEquals("WEALTH_INTERPRET", result.name());
        assertEquals("基金519066怎么样？", result.rewrittenInput());
    }

    @Test void classifierReceivesBalanceBillAndAnalysisBoundariesFromTheSharedRegistry() {
        var model = response("{\"intent_name\":\"BILL_ACCOUNT_QUERY\",\"rewritten_input\":\"查一下我的账户余额\"}");
        var router = new BankLayeredIntentRouter(() -> model, GlobalOpenTelemetry.getTracer("router-test"),
                Map.of("BILL", Set.of("余额")), Map.of("BILL", Set.of("BILL_QUERY", "BILL_ACCOUNT_QUERY", "ACCOUNT_ASSET_ANALYSIS")),
                Map.of("BILL_ACCOUNT_QUERY", "查询当前客户账户的可用余额；不查流水明细",
                        "BILL_QUERY", "按时间段查询收支流水明细",
                        "ACCOUNT_ASSET_ANALYSIS", "综合分析用户账户资产配置、收支模式、储蓄能力与风险承受力"));
        assertEquals("BILL_ACCOUNT_QUERY", router.route("查一下我的账户余额", EMPTY).intent().name());
        @SuppressWarnings("unchecked") ArgumentCaptor<List<BaseMessage>> messages = ArgumentCaptor.forClass(List.class);
        verify(model).invoke(messages.capture());
        String system = messages.getValue().get(0).getContentAsString();
        assertTrue(system.contains("可用余额；不查流水明细"));
        assertTrue(system.contains("按时间段查询收支流水明细"));
        assertTrue(system.contains("综合分析用户账户资产配置"));
        assertTrue(system.contains("如果用户当前消息已自洽"));
        assertTrue(system.contains("belongs_to_domain"));
        assertTrue(system.startsWith("你是意图识别与改写器。从指定领域子意图"));
        assertFalse(system.contains("{domain_name}"));
        assertFalse(system.contains("{intent_scope_list}"));
    }

    @Test void skillOnlyAnalysisCannotBeReturnedAsAnExecutableBalanceRoute() {
        var model = response("{\"intent_name\":\"ACCOUNT_ASSET_ANALYSIS\",\"rewritten_input\":\"综合分析资产\"}");
        var router = new BankLayeredIntentRouter(() -> model, GlobalOpenTelemetry.getTracer("router-test"),
                Map.of("BILL", Set.of("余额")), Map.of("BILL", Set.of("BILL_QUERY", "BILL_ACCOUNT_QUERY")));
        assertThrows(IllegalStateException.class, () -> router.route("查一下我的账户余额", EMPTY));
    }

    @Test void ambiguousOrOutsideDomainOutputCannotInvokeAnL2() {
        var model = response("{\"intent_name\":\"WEALTH_INTERPRET\",\"belongs_to_domain\":false}");
        assertFalse(router(model).intent("WEALTH", "基金是什么", EMPTY).belongsToDomain());
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"intent_name\":\"WEALTH\",\"is_ambiguous\":true,\"candidate_intents\":[\"WEALTH_FILTER\",\"WEALTH_INTERPRET\"]}").build()));
        var ambiguous = router(model).intent("WEALTH", "基金", EMPTY);
        assertTrue(ambiguous.ambiguous());
        assertEquals(List.of("WEALTH_FILTER", "WEALTH_INTERPRET"), ambiguous.candidates());
    }

    @Test void anotherDomainCannotResumeAnUnrelatedActiveIntent() {
        var model = response("{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"基金519066怎么样？\"}");
        var context = new BankLayeredIntentRouter.Context("ACCOUNT_QUERY", "ACCOUNT", "请选择账户", List.of());
        var result = router(model).route("基金519066怎么样？", context);
        assertEquals(BankLayeredIntentRouter.ContextDecision.SWITCH, result.contextDecision());
        assertEquals("WEALTH_INTERPRET", result.intent().name());
        verify(model, times(1)).invoke(any(List.class));
    }

    @Test void activeFollowKeepsTheIntentWithoutClassifyingItAgain() {
        var model = response("{\"route_type\":\"FOLLOW\"}");
        var context = new BankLayeredIntentRouter.Context("WEALTH_INTERPRET", "WEALTH", "哪只基金？", List.of());
        var result = router(model).route("基金519066", context);
        assertEquals(BankLayeredIntentRouter.ContextDecision.FOLLOW, result.contextDecision());
        assertEquals("WEALTH_INTERPRET", result.intent().name());
        verify(model, times(1)).invoke(any(List.class));
    }

    @Test void intentRoutingEmitsQlt024MetricsForNormalAmbiguousUnknownAndLowConfidence() {
        var reader = InMemoryMetricReader.create();
        try (var provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
             var meters = WorkflowLifecycleMeters.create(provider.get("router-qlt024"), () -> true)) {
            Model model = mock(Model.class);
            when(model.invoke(any(List.class))).thenReturn(
                    CompletableFuture.completedFuture(AssistantMessage.builder()
                            .content("{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"基金519066怎么样？\",\"confidence\":0.95}")
                            .build()),
                    CompletableFuture.completedFuture(AssistantMessage.builder()
                            .content("{\"intent_name\":\"WEALTH\",\"is_ambiguous\":true,\"candidate_intents\":[\"WEALTH_FILTER\",\"WEALTH_INTERPRET\"]}")
                            .build()),
                    CompletableFuture.completedFuture(AssistantMessage.builder()
                            .content("{\"domain\":\"UNKNOWN\"}")
                            .build()),
                    CompletableFuture.completedFuture(AssistantMessage.builder()
                            .content("{\"intent_name\":\"WEALTH_FILTER\",\"rewritten_input\":\"推荐理财\",\"confidence\":0.42}")
                            .build()));
            var router = new BankLayeredIntentRouter(
                    layer -> model,
                    GlobalOpenTelemetry.getTracer("router-test"),
                    Map.of("WEALTH", Set.of("基金"), "ACCOUNT", Set.of("余额")),
                    Map.of("WEALTH", Set.of("WEALTH_INTERPRET", "WEALTH_FILTER"), "ACCOUNT", Set.of("ACCOUNT_QUERY")),
                    Map.of(),
                    35_000L,
                    role -> {},
                    () -> meters);

            assertEquals("WEALTH_INTERPRET", router.route("基金519066怎么样？", EMPTY).intent().name());
            assertTrue(router.route("基金", EMPTY).intent().ambiguous());
            assertEquals("UNKNOWN", router.route("今天天气如何", EMPTY).intent().name());
            assertEquals("WEALTH_FILTER", router.route("基金买哪个好", EMPTY).intent().name());

            MetricData metric = reader.collectAllMetrics().stream()
                    .filter(m -> WorkflowLifecycleMeters.INTENT_ROUTING_TOTAL_METRIC.equals(m.getName()))
                    .findFirst().orElseThrow();
            assertEquals("1", metric.getUnit());
            List<LongPointData> points = metric.getLongSumData().getPoints().stream().toList();
            assertEquals(4L, points.stream().mapToLong(LongPointData::getValue).sum());

            AttributeKey<String> bucketKey = AttributeKey.stringKey("confidence_bucket");
            AttributeKey<String> ambiguousKey = AttributeKey.stringKey("ambiguous");
            AttributeKey<String> systemKey = AttributeKey.stringKey("system_key");

            assertEquals(1L, points.stream()
                    .filter(p -> "normal".equals(p.getAttributes().get(bucketKey))
                            && "false".equals(p.getAttributes().get(ambiguousKey))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(systemKey)))
                    .mapToLong(LongPointData::getValue).sum());
            assertEquals(1L, points.stream()
                    .filter(p -> "low".equals(p.getAttributes().get(bucketKey))
                            && "true".equals(p.getAttributes().get(ambiguousKey))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(systemKey)))
                    .mapToLong(LongPointData::getValue).sum());
            assertEquals(2L, points.stream()
                    .filter(p -> "low".equals(p.getAttributes().get(bucketKey))
                            && "false".equals(p.getAttributes().get(ambiguousKey))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(systemKey)))
                    .mapToLong(LongPointData::getValue).sum());
        }
    }
}
