package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeMeterSource;
import com.bankdemo.jiuwen.result.meter.OtelNativeExecutionMeter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.contract.ProductInteractionIssuer;
import com.mobilebank.contract.PurchaseFunnelPublisher;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventTransport;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowLifecycleMetersTest {

    private static final AttributeKey<String> SYSTEM_KEY = AttributeKey.stringKey("system_key");
    private static final AttributeKey<String> SKILL_NAME = AttributeKey.stringKey("skill_name");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    private static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("tool_name");
    private static final AttributeKey<String> DEPENDENCY = AttributeKey.stringKey("dependency");
    private static final AttributeKey<String> STATUS_CLASS = AttributeKey.stringKey("status_class");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error_type");

    @TempDir
    Path temp;

    @AfterEach
    void clearDatabase() {
        AccountTestDatabase.clear();
    }

    @Test
    void skillMetricsEmitForFundPurchaseConfirmationAndLoadFailures() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve(FundPurchaseSkill.SCRIPT))) {
            root = root.getParent();
        }
        if (root == null) throw new AssertionError("Shared FUND_PURCHASE script not found");
        Path purchaseDb = temp.resolve("purchase-skill.db");
        ProcessBuilder seed = new ProcessBuilder("python", "-X", "utf8",
                root.resolve("scripts/wealth/db/init_db.py").toString(), "--output", purchaseDb.toString());
        seed.redirectErrorStream(true).redirectOutput(temp.resolve("seed.log").toFile());
        assertEquals(0, seed.start().waitFor(), "Creating the purchase fixture failed");
        AccountTestDatabase.execute(purchaseDb,
                "UPDATE customer_risk_assessment SET assessment_status='valid', risk_level='稳健', "
                        + "expires_at='2099-12-31' WHERE customer_id='沈砚'");
        String previousRoot = System.setProperty("app.project-root", root.toString());
        System.setProperty(AccountTruthProvider.CUSTOMER_PROPERTY, AccountTruthProvider.DEMO_CUSTOMER_ID);
        // The command-line binding takes precedence over any inherited DB environment configuration.
        AccountTruthProvider.configureCommandLineDb(purchaseDb.toString());

        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        NativeMeterSource meterSource = meterSource(provider, "skill-test");
        Path purchaseEvents = temp.resolve("purchase-funnel");
        var platform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        platform.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(503, -1);
            }
        });
        platform.start();

        try (var outbox = outbox(temp.resolve("skill-outbox.db"));
             var owner = WorkflowServerTurnMetricsOwner.create(true, () -> meterSource, System::nanoTime)) {
            WorkflowBankChatController controller = new WorkflowBankChatController(
                    false, "skill-test", "", "", temp.resolve("ctrl-data").toString(),
                    "", 1.0, "deterministic", "", "", "unused-model", "", "", "");
            try {
                attachPurchaseFunnel(controller, purchaseEvents, platform.getAddress().getPort());
                String sid = "skill-purchase-session";
                String accountQuestion = executePurchaseTurn(controller, sid, 1,
                        "我要购买汇添富稳健债券，金额10000元", List.of("HTF-WJ"));
                assertTrue(accountQuestion.contains("尾号****1234 储蓄卡"), accountQuestion);
                String repeatedQuestion = executePurchaseTurn(controller, sid, 2, "尾号0000", List.of());
                assertEquals(accountQuestion, repeatedQuestion);
                String preview = executePurchaseTurn(controller, sid, 3, "尾号****1234 储蓄卡", List.of());
                assertTrue(preview.contains("请完整复述") && preview.contains("10000 元")
                        && preview.contains("尾号****1234 储蓄卡"), preview);
                String receipt = executePurchaseTurn(controller, sid, 4,
                        "汇添富稳健债券，购买10000元，扣款账户尾号1234", List.of());
                assertTrue(receipt.matches("(?s).*订单编号：ORD-[0-9a-f]{8}.*订单状态：ACCEPTED.*"), receipt);

                var mapper = new ObjectMapper();
                try (var files = Files.list(purchaseEvents)) {
                    var starts = files.filter(file -> file.getFileName().toString().endsWith(".start.json")).toList();
                    assertEquals(1, starts.size());
                    var start = starts.get(0);
                    assertEquals("turn-skill-1", mapper.readTree(start.toFile()).path("turn").asText());
                    var completion = start.resolveSibling(start.getFileName().toString()
                            .replace(".start.json", ".complete.json"));
                    assertEquals("turn-skill-4", mapper.readTree(completion.toFile()).path("turn").asText());
                }

                WorkflowLifecycleMeters active = WorkflowLifecycleMeters.activeOrNoop();
                active.recordSkillExecution("demo_skill", "error", 5_000_000L);
                active.recordSkillLoadFailed("broken_skill");

                Collection<MetricData> metrics = reader.collectAllMetrics();

                MetricData skillStarted = findMetric(metrics, WorkflowLifecycleMeters.SKILL_STARTED_TOTAL_METRIC);
                assertEquals("1", skillStarted.getUnit());
                assertEquals(1L, skillStarted.getLongSumData().getPoints().stream()
                        .filter(p -> "fund_purchase_confirmation".equals(p.getAttributes().get(SKILL_NAME))
                                && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                        .mapToLong(LongPointData::getValue).sum());

                MetricData skillTotal = findMetric(metrics, WorkflowLifecycleMeters.SKILL_EXECUTION_TOTAL_METRIC);
                assertEquals("1", skillTotal.getUnit());
                List<LongPointData> skillPoints = skillTotal.getLongSumData().getPoints().stream().toList();
                assertEquals(1L, skillPoints.stream()
                        .filter(p -> "fund_purchase_confirmation".equals(p.getAttributes().get(SKILL_NAME))
                                && "success".equals(p.getAttributes().get(OUTCOME))
                                && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                        .mapToLong(LongPointData::getValue).sum());
                assertEquals(1L, skillPoints.stream()
                        .filter(p -> "demo_skill".equals(p.getAttributes().get(SKILL_NAME))
                                && "error".equals(p.getAttributes().get(OUTCOME))
                                && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                        .mapToLong(LongPointData::getValue).sum());

                MetricData skillDuration = findMetric(metrics, WorkflowLifecycleMeters.SKILL_EXECUTION_DURATION_METRIC);
                assertEquals("ms", skillDuration.getUnit());
                HistogramPointData confirmDuration = skillDuration.getHistogramData().getPoints().stream()
                        .filter(p -> "fund_purchase_confirmation".equals(p.getAttributes().get(SKILL_NAME))
                                && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                        .findFirst().orElseThrow();
                assertEquals(1L, confirmDuration.getCount());
                assertTrue(confirmDuration.getSum() >= 0d);

                MetricData loadFailed = findMetric(metrics, WorkflowLifecycleMeters.SKILL_LOAD_FAILED_TOTAL_METRIC);
                assertEquals("1", loadFailed.getUnit());
                LongPointData loadFailedPoint = loadFailed.getLongSumData().getPoints().stream().findFirst().orElseThrow();
                assertEquals(1L, loadFailedPoint.getValue());
                assertEquals(Attributes.of(
                        SKILL_NAME, "broken_skill",
                        SYSTEM_KEY, WorkflowBankApplication.SYSTEM_KEY), loadFailedPoint.getAttributes());
            } finally {
                closeResources(controller);
                assertSame(outbox, outbox);
            }
        } finally {
            platform.stop(0);
            AccountTruthProvider.configureCommandLineDb(null);
            if (previousRoot == null) {
                System.clearProperty("app.project-root");
            } else {
                System.setProperty("app.project-root", previousRoot);
            }
        }
    }

    @Test
    void toolExecutionAndExternalDependencyEmitSingleOwnerWithoutDoubleCounting() throws Exception {
        Path db = AccountTestDatabase.seed(temp, "25000.00");
        AccountTestDatabase.install(db);

        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        NativeMeterSource meterSource = meterSource(provider, "tool-single-owner");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/wealth-recommendations", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = ("{\"status\":\"COMPLETED\",\"source\":\"SpringProductCatalog\",\"catalogVersion\":\"v1\","
                    + "\"recommendations\":[{\"code\":\"WLB-WJ\",\"name\":\"稳利宝稳健版\",\"riskLevel\":\"R2\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/internal/bank/product-knowledge", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = ("{\"productName\":\"稳利宝稳健版\",\"retrievalOutcome\":\"HIT\",\"businessOutcome\":\"HIT\","
                    + "\"knowledgeVersion\":\"kb-v1\",\"evidenceSource\":\"RAG_KNOWLEDGE_BASE\","
                    + "\"references\":[{\"documentId\":\"doc-1\",\"productCode\":\"WLB-WJ\",\"sourceVersion\":\"v1\"}],"
                    + "\"evidenceText\":\"支持T+0赎回\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        try (var owner = WorkflowServerTurnMetricsOwner.create(true, () -> meterSource, System::nanoTime)) {
            int port = server.getAddress().getPort();
            String knowledgeEndpoint = "http://127.0.0.1:" + port + "/internal/bank/product-knowledge";
            String token = "test-token-0123456789abcdef";

            SharedProductRecommendationClient recClient =
                    SharedProductRecommendationClient.fromKnowledgeBinding(knowledgeEndpoint, token);
            SharedProductKnowledgeClient ragClient = SharedProductKnowledgeClient.configured(
                    knowledgeEndpoint, token, OpenTelemetry.noop().getTracer("rag-test"));

            // Also wrap execute_transfer with WorkflowToolBodyObservation to verify no double-counting
            // against bank.jiuwen.tool.execution.count when WorkflowLifecycleMeters is active.
            WorkflowToolBodyObservation bodyObserver = new WorkflowToolBodyObservation(
                    provider.get("legacy-body").counterBuilder(OtelNativeExecutionMeter.TOOL_COUNT_NAME).setUnit("{call}").build(),
                    () -> true);
            WorkflowToolExecutionContext.Frame frame = new WorkflowToolExecutionContext.Frame(
                    new WorkflowRunScope("run-1", null, WorkflowBankApplication.SYSTEM_KEY,
                            WorkflowBankApplication.PRODUCER, "s-1", "t-1", null),
                    "execute_transfer", "exec-1");

            Tool balanceTool = BankWorkflowTools.resolve("query_balance", recClient);
            Tool wealthTool = BankWorkflowTools.resolve("recommend_wealth", recClient);
            Tool transferTool = bodyObserver.wrap(BankWorkflowTools.resolve("execute_transfer", recClient));
            Tool purchaseTool = BankWorkflowTools.resolve("purchase_wealth", recClient);

            balanceTool.invoke(Map.of("account", "工资卡"));
            wealthTool.invoke(Map.of("query", "稳健理财推荐"));
            try (var binding = WorkflowToolExecutionContext.bind(frame.scope(), frame.nodeId(), frame.nodeExecutionId())) {
                transferTool.invoke(Map.of("recipient", "张三", "amount", 100));
            }
            purchaseTool.invoke(Map.of("product", "稳利宝稳健版", "amount", 10000));
            ragClient.lookup("稳利宝稳健版", "能随时赎回吗");

            Collection<MetricData> metrics = reader.collectAllMetrics();

            // Single owner: bank.jiuwen.tool.execution.count must NOT emit alongside ai.tool.execution.total
            assertTrue(metrics.stream().noneMatch(m -> OtelNativeExecutionMeter.TOOL_COUNT_NAME.equals(m.getName())),
                    "Expected no duplicate bank.jiuwen.tool.execution.count when WorkflowLifecycleMeters is active");

            MetricData toolTotal = findMetric(metrics, WorkflowLifecycleMeters.TOOL_EXECUTION_TOTAL_METRIC);
            assertEquals("{call}", toolTotal.getUnit());
            List<LongPointData> toolPoints = toolTotal.getLongSumData().getPoints().stream().toList();
            assertEquals(4L, toolPoints.stream().mapToLong(LongPointData::getValue).sum());
            for (String expectedTool : List.of("query_balance", "recommend_wealth", "execute_transfer", "purchase_wealth")) {
                assertEquals(1L, toolPoints.stream()
                        .filter(p -> expectedTool.equals(p.getAttributes().get(TOOL_NAME))
                                && "success".equals(p.getAttributes().get(OUTCOME))
                                && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                        .mapToLong(LongPointData::getValue).sum(), "Missing single count for " + expectedTool);
            }

            MetricData depDuration = findMetric(metrics, WorkflowLifecycleMeters.EXTERNAL_DEPENDENCY_DURATION_METRIC);
            assertEquals("ms", depDuration.getUnit());
            List<HistogramPointData> depPoints = depDuration.getHistogramData().getPoints().stream().toList();
            assertEquals(1L, depPoints.stream()
                    .filter(p -> "sqlite".equals(p.getAttributes().get(DEPENDENCY))
                            && "success".equals(p.getAttributes().get(OUTCOME))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                    .mapToLong(HistogramPointData::getCount).sum());
            assertEquals(3L, depPoints.stream()
                    .filter(p -> "bank_core".equals(p.getAttributes().get(DEPENDENCY))
                            && "success".equals(p.getAttributes().get(OUTCOME))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                    .mapToLong(HistogramPointData::getCount).sum());
            assertEquals(1L, depPoints.stream()
                    .filter(p -> "rag_vector".equals(p.getAttributes().get(DEPENDENCY))
                            && "success".equals(p.getAttributes().get(OUTCOME))
                            && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                    .mapToLong(HistogramPointData::getCount).sum());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requestOutcomeTotalDistinguishesSuccessFallbackRejectedClientErrorTimeoutAndCancelled() throws Exception {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        AtomicLong clock = new AtomicLong(1_000_000L);
        NativeMeterSource meterSource = meterSource(provider, "outcome-test");

        try (var outbox = outbox(temp.resolve("outcome-outbox.db"));
             var owner = WorkflowServerTurnMetricsOwner.create(true, () -> meterSource, clock::get)) {
            var factory = InputTurnBoundaryFactory.ownedInputV1(
                    WorkflowServerTurnMetricsOwner.SYSTEM,
                    WorkflowServerTurnMetricsOwner.PRODUCER,
                    outbox,
                    Clock.systemUTC());

            // 1. Success turn
            var t1 = admitTurn(owner, factory, "查余额");
            clock.addAndGet(10_000_000L);
            t1.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);

            // 2. HTTP 200 but business fallback (REL-003 < HTTP success rate)
            var t2 = admitTurn(owner, factory, "产品解读");
            t2.outcome("fallback", "2xx", "rag_fallback");
            clock.addAndGet(10_000_000L);
            t2.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);

            // 3. HTTP 200 but business rejected / unsupported
            var t3 = admitTurn(owner, factory, "买彩票");
            t3.outcome("rejected", "2xx", "unsupported");
            clock.addAndGet(10_000_000L);
            t3.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);

            // 4. Timeout failure
            var t4 = admitTurn(owner, factory, "超时请求");
            t4.outcome("timeout", "5xx", "ROUTING_DEADLINE");
            clock.addAndGet(10_000_000L);
            t4.terminal(WorkflowServerTurnMetricsOwner.Terminal.ERROR);

            // 5. Cancelled
            var t5 = admitTurn(owner, factory, "取消请求");
            clock.addAndGet(10_000_000L);
            t5.terminal(WorkflowServerTurnMetricsOwner.Terminal.PRODUCER_CANCELLED);

            // 6. Controller pre-worker 400 & 503 rejections
            WorkflowBankChatController controller = new WorkflowBankChatController(
                    false, "outcome-test", "", "", temp.resolve("ctrl-outcome").toString(),
                    "", 1.0, "deterministic", "", "", "unused-model", "", "", "");
            try {
                ResponseEntity<?> notReady = controller.chat("s-unready", Map.of("message", "你好"), null);
                assertEquals(503, notReady.getStatusCode().value());

                WorkflowBankChatController localDemoController = new WorkflowBankChatController(
                        false, "outcome-test", "", "", temp.resolve("ctrl-demo").toString(),
                        "", 1.0, "deterministic", "", "", "unused-model", "", "", "",
                        false, java.util.Optional.empty());
                Field localDemoField = WorkflowBankChatController.class.getDeclaredField("localDemoBusinessEnabled");
                localDemoField.setAccessible(true);
                localDemoField.set(localDemoController, true);
                try {
                    ResponseEntity<?> badInput = localDemoController.chat("s-bad", Map.of("message", "   "), null);
                    assertEquals(400, badInput.getStatusCode().value());
                } finally {
                    closeResources(localDemoController);
                }
            } finally {
                closeResources(controller);
            }

            Collection<MetricData> metrics = reader.collectAllMetrics();

            // Existing REL-016 remains intact
            MetricData rel016 = findMetric(metrics, WorkflowLifecycleMeters.REL_016_METRIC);
            assertEquals(5L, rel016.getLongSumData().getPoints().stream().mapToLong(LongPointData::getValue).sum());

            MetricData outcomeTotal = findMetric(metrics, WorkflowLifecycleMeters.REQUEST_OUTCOME_TOTAL_METRIC);
            assertEquals("1", outcomeTotal.getUnit());
            List<LongPointData> points = outcomeTotal.getLongSumData().getPoints().stream().toList();
            assertEquals(7L, points.stream().mapToLong(LongPointData::getValue).sum());

            assertEquals(1L, countOutcome(points, "success", "2xx", "none"));
            assertEquals(1L, countOutcome(points, "fallback", "2xx", "rag_fallback"));
            assertEquals(1L, countOutcome(points, "rejected", "2xx", "unsupported"));
            assertEquals(1L, countOutcome(points, "timeout", "5xx", "ROUTING_DEADLINE"));
            assertEquals(1L, countOutcome(points, "cancelled", "5xx", "cancelled"));
            assertEquals(1L, countOutcome(points, "error", "5xx", "owner_not_registered"));
            assertEquals(1L, countOutcome(points, "client_error", "4xx", "input_invalid"));
        }
    }

    private static long countOutcome(List<LongPointData> points, String outcome, String statusClass, String errorType) {
        return points.stream()
                .filter(p -> outcome.equals(p.getAttributes().get(OUTCOME))
                        && statusClass.equals(p.getAttributes().get(STATUS_CLASS))
                        && errorType.equals(p.getAttributes().get(ERROR_TYPE))
                        && WorkflowBankApplication.SYSTEM_KEY.equals(p.getAttributes().get(SYSTEM_KEY)))
                .mapToLong(LongPointData::getValue).sum();
    }

    private static WorkflowServerTurnMetricsOwner.Turn admitTurn(
            WorkflowServerTurnMetricsOwner owner,
            InputTurnBoundaryFactory factory,
            String message) {
        ServeRequest req = new ServeRequest();
        req.setConversationId("conv-" + UUID.randomUUID());
        req.setObservationContext(Context.root());
        req.setMessages(List.of(Map.of("role", "user", "content", message)));
        var boundary = factory.openOwned(req);
        req.setInputTurnContext(boundary);
        return owner.businessStarted().admit(factory, req, boundary);
    }

    private static NativeMeterSource meterSource(SdkMeterProvider provider, String scope) {
        return new NativeMeterSource() {
            @Override public Meter meter() { return provider.get(scope); }
            @Override public boolean recordingEnabled() { return true; }
            @Override public boolean exporting() { return true; }
            @Override public void close() { provider.close(); }
        };
    }

    private static SessionEventOutbox outbox(Path dbPath) {
        SessionEventTransport transport = (id, producer, body) ->
                new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED, id, null);
        return new SessionEventOutbox(
                dbPath,
                WorkflowServerTurnMetricsOwner.PRODUCER,
                transport,
                Clock.systemUTC(),
                Duration.ZERO,
                Duration.ZERO);
    }

    private static void attachPurchaseFunnel(WorkflowBankChatController controller, Path outbox, int port)
            throws ReflectiveOperationException {
        var owner = WorkflowBankChatController.class.getDeclaredField("ownerRegistered");
        owner.setAccessible(true);
        owner.set(controller, true);
        var publisher = WorkflowBankChatController.class.getDeclaredField("purchaseFunnel");
        publisher.setAccessible(true);
        var constructor = PurchaseFunnelPublisher.class.getDeclaredConstructor(
                URI.class, ProductInteractionIssuer.class, Path.class);
        constructor.setAccessible(true);
        var issuer = ProductInteractionIssuer.fromConfiguration(WorkflowBankApplication.SYSTEM_KEY,
                WorkflowBankApplication.PRODUCER, "fixture", Base64.getEncoder().encodeToString(new byte[32]));
        publisher.set(controller, constructor.newInstance(
                URI.create("http://127.0.0.1:" + port + "/purchase-events"), issuer, outbox));
    }

    private static String executePurchaseTurn(WorkflowBankChatController controller, String session, int turn,
            String message, List<String> productCodes) throws Exception {
        var request = new WorkflowRequestContext(WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                session, "turn-skill-" + turn, Context.root());
        Method method = WorkflowBankChatController.class.getDeclaredMethod(
                "executeLegacyRequest", String.class, WorkflowRequestContext.class, List.class);
        method.setAccessible(true);
        Object result = method.invoke(controller, message, request, productCodes);
        Method summary = result.getClass().getDeclaredMethod("summary");
        summary.setAccessible(true);
        return (String) summary.invoke(result);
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

    private static MetricData findMetric(Collection<MetricData> metrics, String name) {
        return metrics.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric " + name + " in "
                        + metrics.stream().map(MetricData::getName).toList()));
    }
}
