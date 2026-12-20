/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class WorkflowScenarioParityTest {

    @TempDir
    Path dataDir;

    @Test
    void purchaseTail1234RestatementCompletesWithSkillSpanAndKeepsGuards() throws Exception {
        try (var source = purchaseSource(); var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var controller = agentController(provider.get("test"));
            controller.setTracerForTest(provider.get("test"));
            try {
                Model routerModel = mock(Model.class);
                when(routerModel.invoke(any(List.class))).thenReturn(
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"WEALTH_PURCHASE\",\"rewritten_input\":\"我要购买汇添富稳健债券，金额10000元\"}")
                                .build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"route_type\":\"FOLLOW\"}").build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"route_type\":\"FOLLOW\"}").build()));
                controller.setLayeredRouterForTest(new BankLayeredIntentRouter(
                        () -> routerModel,
                        provider.get("test"),
                        Map.of("WEALTH", Set.of("基金", "购买"), "BILL", Set.of("余额", "账户"), "CHAT", Set.of()),
                        Map.of("WEALTH", Set.of("WEALTH_PURCHASE", "WEALTH_INTERPRET", "WEALTH_FILTER"),
                                "BILL", Set.of("BILL_ACCOUNT_QUERY"),
                                "CHAT", Set.of("CHAT"))));

                String sid = "purchase-1234";
                Object askAccount = executeRequest(controller, "我要购买汇添富稳健债券，金额10000元",
                        request(sid, provider.get("test")), List.of("HTF-WJ"));
                assertThat(component(askAccount, "question")).as("purchase response: %s", component(askAccount, "summary"))
                        .contains("尾号****1234 储蓄卡");

                Object askConfirm = executeRequest(controller, "尾号****1234 储蓄卡",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(askConfirm, "question")).contains("汇添富稳健债券", "10000", "尾号****1234 储蓄卡");

                exporter.reset();
                Object receipt = executeRequest(controller, "汇添富稳健债券，购买10000元，扣款账户尾号1234",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(receipt, "question")).isNull();
                assertThat(component(receipt, "summary")).contains("汇添富稳健债券", "10000", "尾号****1234 储蓄卡", "ACCEPTED")
                        .matches("(?s).*订单编号：ORD-[0-9a-f]{8}.*");

                SpanData skillSpan = exporter.getFinishedSpanItems().stream()
                        .filter(span -> "fund_purchase_confirmation".equals(
                                span.getAttributes().get(AttributeKey.stringKey("skill.name"))))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("Missing SKILL span: " + exporter.getFinishedSpanItems()));
                assertThat(skillSpan.getAttributes().get(AttributeKey.stringKey("ai.span.kind"))).isEqualTo("SKILL");
                assertThat(skillSpan.getAttributes().get(AttributeKey.stringKey("ai.io.prompt")))
                        .contains("汇添富稳健债券", "10000", "尾号1234");
                assertThat(skillSpan.getAttributes().get(AttributeKey.stringKey("ai.io.response")))
                        .contains("CONFIRM");
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    void purchaseAccountTailParsingSupports1234AndRejectsUnauthorizedOrWrongDetails() throws Exception {
        assertThat(BankWorkflowComponents.matchAccount("尾号****1234 储蓄卡")).containsEntry("accountId", "ACC_SHEN_01");
        assertThat(BankWorkflowComponents.matchAccount("尾号1234")).containsEntry("accountId", "ACC_SHEN_01");
        assertThat(BankWorkflowComponents.matchAccount("扣款账户尾号1234")).containsEntry("accountId", "ACC_SHEN_01");
        assertThat(BankWorkflowComponents.matchAccount("1234")).containsEntry("accountId", "ACC_SHEN_01");
        assertThat(BankWorkflowComponents.matchAccount("尾号9999")).isNull();
        assertThat(BankWorkflowComponents.matchAccount("尾号****9999 储蓄卡")).isNull();
        assertThat(BankWorkflowComponents.matchAccount("12345")).isNull();
        assertThat(BankWorkflowComponents.matchAccount("ACC_OTHER_01")).isNull();

        try (var source = purchaseSource(); var provider = SdkTracerProvider.builder().build()) {
            var controller = deterministicController();
            try {
                // Wrong product / wrong amount / wrong account guards remain enforced in legacy path too.
                String sid = "purchase-guards";
                Object askAccount = executeLegacyRequest(controller, "我要购买汇添富稳健债券，金额10000元",
                        request(sid, provider.get("test")), List.of("HTF-WJ"));
                assertThat(component(askAccount, "question")).as("purchase response: %s", component(askAccount, "summary"))
                        .contains("请选择扣款账户");

                // Selecting via "扣款账户尾号1234" should match ACC_SHEN_01 instead of throwing UNSUPPORTED_ACCOUNT.
                Object askConfirm = executeLegacyRequest(controller, "扣款账户尾号1234",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(askConfirm, "question")).contains("汇添富稳健债券", "10000", "尾号****1234 储蓄卡");

                Object wrongAmount = executeLegacyRequest(controller, "汇添富稳健债券，购买5000元，扣款账户尾号1234",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(wrongAmount, "summary")).contains("不一致").doesNotContain("ORD-");

                Object wrongAccount = executeLegacyRequest(controller, "汇添富稳健债券，购买10000元，扣款账户尾号9999",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(wrongAccount, "summary")).contains("不一致").doesNotContain("ORD-");

                Object wrongProduct = executeLegacyRequest(controller, "稳利宝稳健版，购买10000元，扣款账户尾号1234",
                        request(sid, provider.get("test")), List.of());
                assertThat(component(wrongProduct, "question")).contains("请确认以下交易信息");
                assertThat(component(wrongProduct, "summary")).doesNotContain("ORD-");
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    void weatherChatReturnsFixedRefusalWithoutChatModelCall() throws Exception {
        try (var exporter = InMemorySpanExporter.create();
             var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var controller = agentController(provider.get("test"));
            controller.setTracerForTest(provider.get("test"));
            try {
                Model routerModel = mock(Model.class);
                when(routerModel.invoke(any(List.class))).thenReturn(
                        CompletableFuture.completedFuture(AssistantMessage.builder().content("{\"domain\":\"CHAT\"}").build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"CHAT\",\"rewritten_input\":\"今天天气怎么样？\"}").build()));
                controller.setLayeredRouterForTest(new BankLayeredIntentRouter(
                        () -> routerModel,
                        provider.get("test"),
                        Map.of("WEALTH", Set.of("基金"), "CHAT", Set.of()),
                        Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "CHAT", Set.of("CHAT"))));

                Model chatModel = mock(Model.class);
                ModelRequestConfig cfg = ModelRequestConfig.builder().modelName("qwen3.6-flash").build();
                when(chatModel.getModelConfig()).thenReturn(cfg);
                controller.setChatModelSupplierForTest(() -> chatModel);

                Object reply = executeRequest(controller, "今天天气怎么样？",
                        request("weather-chat", provider.get("test")), List.of());
                assertThat(component(reply, "intent")).isEqualTo("CHAT");
                assertThat(component(reply, "businessType")).isEqualTo("chat");
                assertThat(component(reply, "question")).isNull();
                // 与 Spring AI ChatService.isUnavailableWeatherCapability 对齐：固定拒答话术。
                assertThat(component(reply, "summary"))
                        .isEqualTo(WorkflowBankChatController.WEATHER_UNAVAILABLE_REPLY);

                // 天气不再交给闲聊模型自由发挥：闲聊模型零调用，闲聊 GEN_AI span 不出现。
                verifyNoInteractions(chatModel);
                assertThat(exporter.getFinishedSpanItems().stream()
                        .noneMatch(span -> "L1-ChatService".equals(span.getName())))
                        .isTrue();
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    void handoffRequestsRouteToFriendlyHumanServiceWithoutTransferOrFailure() throws Exception {
        Model routerModel = mock(Model.class);
        var router = new BankLayeredIntentRouter(
                () -> routerModel,
                io.opentelemetry.api.GlobalOpenTelemetry.getTracer("handoff-test"),
                Map.of("TRANSFER", Set.of("转", "转账"), "CHAT", Set.of()),
                Map.of("TRANSFER", Set.of("TRANSFER"), "CHAT", Set.of("CHAT")));
        assertThat(router.domain("转人工", new BankLayeredIntentRouter.Context(null, null, null, List.of())))
                .isEqualTo("CHAT");
        assertThat(router.domain("人工客服", new BankLayeredIntentRouter.Context(null, null, null, List.of())))
                .isEqualTo("CHAT");
        assertThat(router.domain("Please connect me to a live agent",
                new BankLayeredIntentRouter.Context(null, null, null, List.of()))).isEqualTo("CHAT");
        verifyNoInteractions(routerModel);

        try (var provider = SdkTracerProvider.builder().build()) {
            var controller = agentController(provider.get("test"));
            controller.setTracerForTest(provider.get("test"));
            try {
                Model model = mock(Model.class);
                when(model.invoke(any(List.class))).thenReturn(
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"CHAT\",\"rewritten_input\":\"转人工\"}").build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"HUMAN_SERVICE\",\"rewritten_input\":\"人工客服\"}").build()));
                controller.setLayeredRouterForTest(new BankLayeredIntentRouter(
                        () -> model,
                        provider.get("test"),
                        Map.of("TRANSFER", Set.of("转", "转账"), "CHAT", Set.of()),
                        Map.of("TRANSFER", Set.of("TRANSFER"), "CHAT", Set.of("CHAT", "HUMAN_SERVICE", "TRANSFER_TO_HUMAN"))));

                for (String query : List.of("转人工", "人工客服", "Please connect me to a live agent",
                        "Can I talk to human support?")) {
                    Object legacy = executeLegacyRequest(controller, query,
                            request("legacy-handoff-" + query.hashCode(), provider.get("test")), List.of());
                    assertThat(component(legacy, "summary")).isEqualTo(WorkflowBankChatController.HANDSHAKE_REPLY);
                    Object reply = executeRequest(controller, query,
                            request("handoff-" + query.hashCode(), provider.get("test")), List.of());
                    assertThat(component(reply, "intent")).isEqualTo("CHAT");
                    assertThat(component(reply, "businessType")).isEqualTo("chat");
                    assertThat(component(reply, "question")).isNull();
                    assertThat(component(reply, "summary")).isEqualTo(WorkflowBankChatController.HANDSHAKE_REPLY);
                }
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceDenialAndConsultationDoNotClearPendingPurchaseOrTrustRewrittenHandoff() throws Exception {
        try (var provider = SdkTracerProvider.builder().build()) {
            var tracer = provider.get("handoff-regression");
            var controller = deterministicController();
            controller.setTracerForTest(tracer);
            try {
                var model = mock(Model.class);
                when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("""
                                {"intent_name":"HUMAN_SERVICE","rewritten_input":"Please connect me to a live agent"}
                                """).build()));
                var router = new BankLayeredIntentRouter(() -> model, tracer,
                        Map.of("CHAT", Set.of("balance", "hours", "取消转人工", "上班", "取消购买")),
                        Map.of("CHAT", Set.of("CHAT", "HUMAN_SERVICE")));
                var purchaseField = WorkflowBankChatController.class.getDeclaredField("purchaseSessions");
                purchaseField.setAccessible(true);
                var purchases = (Map<String, WorkflowBankChatController.PurchaseSession>) purchaseField.get(controller);
                var contextField = WorkflowBankChatController.class.getDeclaredField("layeredContexts");
                contextField.setAccessible(true);
                var contexts = (Map<String, BankLayeredIntentRouter.Context>) contextField.get(controller);
                var question = "请选择扣款账户";

                var messages = List.of("I do not want a human agent. Show my balance.",
                        "What are your customer service hours?", "取消转人工", "人工客服几点上班？");
                for (int index = 0; index < messages.size(); index++) {
                    String session = "pending-handoff-" + index;
                    var pending = new WorkflowBankChatController.PurchaseSession("fixture-product", "100");
                    purchases.put(session, pending);
                    contexts.put(session, new BankLayeredIntentRouter.Context(
                            "WEALTH_PURCHASE", "WEALTH", question, List.of()));
                    String message = messages.get(index);

                    Object legacy = executeLegacyRequest(controller, message, request(session, tracer), List.of());
                    assertThat(component(legacy, "summary")).isNotEqualTo(WorkflowBankChatController.HANDSHAKE_REPLY);
                    assertThat(purchases).containsEntry(session, pending);

                    controller.setLayeredRouterForTest(router);
                    Object layered = executeRequest(controller, message, request(session, tracer), List.of());
                    assertThat(component(layered, "summary")).isNotEqualTo(WorkflowBankChatController.HANDSHAKE_REPLY);
                    assertThat(purchases).containsEntry(session, pending);
                    assertThat(contexts.get(session).activeIntent()).isEqualTo("WEALTH_PURCHASE");
                    assertThat(contexts.get(session).pendingQuestion()).isEqualTo(question);
                }

                String cancel = "取消购买，不要转人工";
                for (boolean layered : List.of(false, true)) {
                    String session = "explicit-purchase-cancel-" + layered;
                    purchases.put(session, new WorkflowBankChatController.PurchaseSession("fixture-product", "100"));
                    Object result = layered ? executeRequest(controller, cancel, request(session, tracer), List.of())
                            : executeLegacyRequest(controller, cancel, request(session, tracer), List.of());
                    assertThat(component(result, "summary")).contains("已取消本次购买");
                    assertThat(purchases).doesNotContainKey(session);
                }
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void chineseHandoffRefusalStillAcceptsAnExplicitPurchaseAccountReply() throws Exception {
        try (var provider = SdkTracerProvider.builder().build()) {
            var tracer = provider.get("handoff-purchase-reply");
            var controller = deterministicController();
            controller.setTracerForTest(tracer);
            try {
                var model = mock(Model.class);
                when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("{\"route_type\":\"CANCEL\"}").build()));
                controller.setLayeredRouterForTest(new BankLayeredIntentRouter(() -> model, tracer,
                        Map.of("WEALTH", Set.of("购买")), Map.of("WEALTH", Set.of("WEALTH_PURCHASE"))));
                var purchaseField = WorkflowBankChatController.class.getDeclaredField("purchaseSessions");
                purchaseField.setAccessible(true);
                var purchases = (Map<String, WorkflowBankChatController.PurchaseSession>) purchaseField.get(controller);
                var contextField = WorkflowBankChatController.class.getDeclaredField("layeredContexts");
                contextField.setAccessible(true);
                var contexts = (Map<String, BankLayeredIntentRouter.Context>) contextField.get(controller);
                String session = "fixture-purchase-account-reply";
                var pending = new WorkflowBankChatController.PurchaseSession("fixture-product", "100");
                var account = new FundPurchaseSkill.Account("fixture-account", "尾号****1234 储蓄卡", "1234", "储蓄卡");
                pending.offer = new FundPurchaseSkill.Offer(session, "fixture-code", pending.product,
                        java.math.BigDecimal.valueOf(100), List.of(account));
                pending.skill = mock(FundPurchaseSkill.class);
                var preview = mock(FundPurchaseSkill.Preview.class);
                when(pending.skill.preview(pending.offer, account)).thenReturn(preview);
                purchases.put(session, pending);
                contexts.put(session, new BankLayeredIntentRouter.Context(
                        "WEALTH_PURCHASE", "WEALTH", "请选择扣款账户", List.of()));

                Object result = executeRequest(controller, "不要转人工，尾号****1234 储蓄卡",
                        request(session, tracer), List.of());

                assertThat(purchases).containsEntry(session, pending);
                assertThat(pending.preview).isSameAs(preview);
                assertThat(component(result, "question")).contains(account.label());
                verify(model).invoke(any(List.class));
                verify(pending.skill).preview(pending.offer, account);
                verify(pending.skill, times(0)).submit(any(), any());
            } finally {
                closeResources(controller);
            }
        }
    }

    @Test
    void unknownProductEtf0001ReturnsNoDataAndUnimplementedIntentReturnsFriendlyGuidance() throws Exception {
        var ragServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ragServer.createContext("/internal/bank/product-knowledge", exchange -> {
            byte[] bytes = ("{\"productName\":\"ETF 0001\",\"retrievalOutcome\":\"EMPTY\",\"businessOutcome\":\"EMPTY\","
                    + "\"knowledgeVersion\":\"kb-test-v1\",\"evidenceSource\":\"NONE\","
                    + "\"references\":[],\"evidenceText\":\"\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        ragServer.start();
        try (var provider = SdkTracerProvider.builder().build()) {
            var controller = new WorkflowBankChatController(false, "scenario-test", "", "", dataDir.toString(),
                    "", 1.0, "agent", "http://127.0.0.1:1/v1", "test-key", "test-model", "",
                    "http://127.0.0.1:" + ragServer.getAddress().getPort() + "/internal/bank/product-knowledge",
                    "local-test-token-000000000000", false, Optional.empty());
            try {
                Model routerModel = mock(Model.class);
                when(routerModel.invoke(any(List.class))).thenReturn(
                        CompletableFuture.completedFuture(AssistantMessage.builder().content("{\"domain\":\"WEALTH\"}").build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"WEALTH_INTERPRET\",\"rewritten_input\":\"ETF 0001怎样\"}").build()),
                        CompletableFuture.completedFuture(AssistantMessage.builder()
                                .content("{\"intent_name\":\"BILL_QUERY\",\"rewritten_input\":\"上个月消费流水\"}").build()));
                controller.setLayeredRouterForTest(new BankLayeredIntentRouter(
                        () -> routerModel,
                        provider.get("test"),
                        Map.of("WEALTH", Set.of("基金"), "BILL", Set.of("流水")),
                        Map.of("WEALTH", Set.of("WEALTH_INTERPRET"), "BILL", Set.of("BILL_QUERY", "BILL_ACCOUNT_QUERY"))));

                // Inject deterministic product extraction model returning "ETF 0001" into compiler's ProductInterpretationModel
                Field compilerField = WorkflowBankChatController.class.getDeclaredField("compiler");
                compilerField.setAccessible(true);
                Model extractModel = mock(Model.class);
                when(extractModel.invoke(any(List.class))).thenReturn(
                        CompletableFuture.completedFuture(AssistantMessage.builder().content("{\"productName\":\"ETF 0001\"}").build()));
                var productModel = new ProductInterpretationModel(() -> extractModel, provider.get("test"));
                var knowledge = SharedProductKnowledgeClient.configured(
                        "http://127.0.0.1:" + ragServer.getAddress().getPort() + "/internal/bank/product-knowledge",
                        "local-test-token-000000000000", provider.get("test"));
                compilerField.set(controller, new WorkflowPlanCompiler(
                        toolName -> BankWorkflowTools.resolve(toolName, null),
                        BankWorkflowPlans::require, null, knowledge, productModel));

                Object etfReply = executeRequest(controller, "ETF 0001怎样",
                        request("etf-0001", provider.get("test")), List.of());
                assertThat(component(etfReply, "intent")).isEqualTo("WEALTH_INTERPRET");
                assertThat(component(etfReply, "question")).isNull();
                assertThat(component(etfReply, "summary")).contains("暂无有依据的产品解读");

                // Unimplemented classified L2 (BILL_QUERY) returns friendly guidance instead of throwing L2_NOT_IMPLEMENTED.
                Object guidanceReply = executeRequest(controller, "查一下上个月消费流水",
                        request("bill-query", provider.get("test")), List.of());
                assertThat(component(guidanceReply, "intent")).isEqualTo("UNSUPPORTED");
                assertThat(component(guidanceReply, "businessType")).isEqualTo("unsupported");
                assertThat(component(guidanceReply, "question")).isNull();
                assertThat(component(guidanceReply, "summary")).isEqualTo(WorkflowBankChatController.UNSUPPORTED_GUIDANCE_REPLY);
            } finally {
                closeResources(controller);
            }
        } finally {
            ragServer.stop(0);
        }
    }

    @Test
    void configureLayeredRoutingBindsChatModelFromModelsChatWithBlankSafeFallback() throws Exception {
        var controller = agentController(io.opentelemetry.api.OpenTelemetry.noop().getTracer("test"));
        try {
            var environment = new org.springframework.core.env.StandardEnvironment();
            environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("chat-config", Map.ofEntries(
                    Map.entry("routing.domains.CHAT.description", "闲聊"),
                    Map.entry("routing.intents[0].name", "BILL_ACCOUNT_QUERY"),
                    Map.entry("routing.intents[0].domain", "BILL"),
                    Map.entry("routing.intents[0].graph-bean", "accountBalanceGraph"),
                    Map.entry("routing.intents[0].intent-type", "QUERY"),
                    Map.entry("models.domain.base-url", "http://127.0.0.1:1/v1"),
                    Map.entry("models.domain.api-key", "domain-key"),
                    Map.entry("models.domain.model", "domain-model"),
                    Map.entry("models.context.base-url", "http://127.0.0.1:1/v1"),
                    Map.entry("models.context.api-key", "context-key"),
                    Map.entry("models.context.model", "context-model"),
                    Map.entry("models.intent.base-url", "http://127.0.0.1:1/v1"),
                    Map.entry("models.intent.api-key", "intent-key"),
                    Map.entry("models.intent.model", "intent-model"),
                    Map.entry("models.chat.base-url", "http://127.0.0.1:2/v1"),
                    Map.entry("models.chat.api-key", ""),
                    Map.entry("models.chat.model", "qwen3.6-flash-chat"))));
            controller.configureLayeredRouting(environment);

            Field chatField = WorkflowBankChatController.class.getDeclaredField("chatModelSupplier");
            chatField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var supplier = (java.util.function.Supplier<Model>) chatField.get(controller);
            assertThat(supplier).isNotNull();
            assertThat(supplier.get().getModelConfig().getModelName()).isEqualTo("qwen3.6-flash-chat");
        } finally {
            closeResources(controller);
        }
    }

    private AutoCloseable purchaseSource() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !java.nio.file.Files.isRegularFile(root.resolve(FundPurchaseSkill.SCRIPT))) {
            root = root.getParent();
        }
        assertThat(root).as("shared fund purchase script root").isNotNull();
        Path db = AccountTestDatabase.seed(dataDir, "20500.00");
        String customer = AccountTruthProvider.DEMO_CUSTOMER_ID;
        for (String sql : List.of(
                "CREATE TABLE customer (customer_id TEXT, kyc_passed INTEGER, aml_passed INTEGER,"
                        + " agreements_signed INTEGER, customer_category TEXT)",
                "INSERT INTO customer VALUES ('" + customer + "', 1, 1, 1, 'NATURAL_RETAIL')",
                "CREATE TABLE customer_risk_assessment (customer_id TEXT, assessment_status TEXT, risk_level TEXT, expires_at TEXT)",
                "INSERT INTO customer_risk_assessment VALUES ('" + customer + "', 'valid', 'C3', '2099-12-31')",
                "CREATE TABLE fund_product (fund_code TEXT, fund_name TEXT, fund_short_name TEXT, fund_type TEXT,"
                        + " risk_level TEXT, is_on_sale INTEGER, sales_status TEXT, min_amount REAL, max_amount REAL, fee_rate REAL, nav REAL)",
                "INSERT INTO fund_product VALUES ('HTF-WJ', '汇添富稳健债券', '汇添富稳健', 'BOND',"
                        + " 'R2', 1, 'ON_SALE', 100.00, 50000.00, 0.005, 1.12)",
                "INSERT INTO fund_product VALUES ('WLB-WJ', '稳利宝稳健版', '稳利宝稳健', 'BOND',"
                        + " 'R2', 1, 'ON_SALE', 100.00, 50000.00, 0.005, 1.12)",
                "CREATE TABLE suitability_rule (customer_risk_level TEXT, fund_risk_level TEXT, result TEXT)",
                "INSERT INTO suitability_rule VALUES ('C3', 'R2', 'matched')")) {
            AccountTestDatabase.execute(db, sql);
        }
        String previousRoot = System.setProperty("app.project-root", root.toString());
        String previousDb = System.getProperty(AccountTruthProvider.DB_PROPERTY);
        String previousCustomer = System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, customer);
        AccountTestDatabase.install(db);
        return () -> {
            restoreProperty("app.project-root", previousRoot);
            restoreProperty(AccountTruthProvider.DB_PROPERTY, previousDb);
            restoreProperty(AccountTruthProvider.CUSTOMER_PROPERTY, previousCustomer);
        };
    }

    private static void restoreProperty(String name, String previous) {
        if (previous == null) System.clearProperty(name);
        else System.setProperty(name, previous);
    }

    private WorkflowBankChatController agentController(Tracer ignored) throws Exception {
        return new WorkflowBankChatController(false, "scenario-test", "", "", dataDir.toString(),
                "", 1.0, "agent", "http://127.0.0.1:1/v1", "test-key", "test-model", "", "", "");
    }

    private WorkflowBankChatController deterministicController() throws Exception {
        return new WorkflowBankChatController(false, "scenario-test", "", "", dataDir.toString(),
                "", 1.0, "deterministic", "", "", "unused-model", "", "", "");
    }

    private static WorkflowRequestContext request(String sessionId, Tracer tracer) {
        Span root = tracer.spanBuilder("workflow.input").startSpan();
        return new WorkflowRequestContext(WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                sessionId, "turn-" + sessionId, OwnedSpanContexts.with(io.opentelemetry.context.Context.root(), root));
    }

    private static Object executeRequest(WorkflowBankChatController controller, String message,
            WorkflowRequestContext request, List<String> productCodes) throws Exception {
        Method method = WorkflowBankChatController.class.getDeclaredMethod(
                "executeRequest", String.class, WorkflowRequestContext.class, List.class);
        method.setAccessible(true);
        return method.invoke(controller, message, request, productCodes);
    }

    private static Object executeLegacyRequest(WorkflowBankChatController controller, String message,
            WorkflowRequestContext request, List<String> productCodes) throws Exception {
        Method method = WorkflowBankChatController.class.getDeclaredMethod(
                "executeLegacyRequest", String.class, WorkflowRequestContext.class, List.class);
        method.setAccessible(true);
        return method.invoke(controller, message, request, productCodes);
    }

    private static String component(Object execution, String name) throws Exception {
        Method accessor = execution.getClass().getDeclaredMethod(name);
        accessor.setAccessible(true);
        return (String) accessor.invoke(execution);
    }

    private static void closeResources(WorkflowBankChatController controller) throws Exception {
        for (Field field : WorkflowBankChatController.class.getDeclaredFields()) {
            field.setAccessible(true);
            Object value = field.get(controller);
            if (value instanceof AutoCloseable closeable) {
                closeable.close();
            }
        }
    }
}
