package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class BankWorkflowBranchTest {
    @TempDir java.nio.file.Path temp;

    @AfterEach
    void clearAccountTruth() {
        AccountTestDatabase.clear();
    }
    record Execution(Object output, List<ObservedWorkflowNode.NodeEvidence> nodes, List<EdgeTransferRegistry.Claim> claims, int tools) { }
    private static Execution run(String planId, Map<String,Object> inputs) {
        return run(planId, inputs, null);
    }
    private static Execution run(String planId, Map<String,Object> inputs, SharedProductKnowledgeClient sharedKnowledge) {
        return run(planId, inputs, sharedKnowledge, null);
    }
    private static Execution run(String planId, Map<String,Object> inputs, SharedProductKnowledgeClient sharedKnowledge,
                                 SharedProductRecommendationClient sharedRecommendations) {
        var calls = new AtomicInteger();
        var compiler = new WorkflowPlanCompiler(name -> {
            Tool original = BankWorkflowTools.resolve(name, sharedRecommendations);
            return new LocalFunction(original.getCard(), args -> {
                calls.incrementAndGet();
                try { return original.invoke(args); } catch (Exception failure) { throw new IllegalStateException(failure); }
            });
        }, BankWorkflowPlans::require, null, sharedKnowledge);
        var nodes = new ArrayList<ObservedWorkflowNode.NodeEvidence>();
        var claims = new ArrayList<EdgeTransferRegistry.Claim>();
        var compiled = compiler.compileObserved(BankWorkflowPlans.require(planId), WorkflowRunScope.minimal("branch-" + UUID.randomUUID()),
                new EdgeTransferRegistry(), nodes, claims, WorkflowBankSessions.newSession());
        var output = compiled.execute(inputs, compiled.planHash());
        assertThat(output.getState()).isEqualTo(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED);
        return new Execution(output.getResult(), nodes, claims, calls.get());
    }

    @Test void supportedAccountExecutesOnlyKnownBranchAndClaimsTheActualMergeEdge() throws Exception {
        var db = AccountTestDatabase.seed(temp, "31400.00");
        AccountTestDatabase.install(db);
        String expected = AccountTestDatabase.balance(db);
        var actual = run(BankWorkflowPlans.BALANCE, Map.of("account", "工资卡"));
        assertThat(actual.tools()).isEqualTo(1);
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_account", "choose_account", "query_balance", "format_balance")
                .doesNotContain("unsupported_account");
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
        assertThat(actual.claims()).anyMatch(claim -> claim.from().equals("format_balance") && claim.to().equals("end"));
        // 金额认 DB 真源：取 provider 实际值，并挡住被作废的常量与已下线的总资产段。
        assertThat(String.valueOf(actual.output())).contains("可用余额").contains(expected)
                .doesNotContain("328650.00").doesNotContain("78650.00").doesNotContain("总资产");
    }

    @Test void unsupportedAccountDoesNotCallTheBalanceTool() {
        var actual = run(BankWorkflowPlans.BALANCE, Map.of("account", "未登记账户"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("unsupported_account").doesNotContain("query_balance", "format_balance");
        assertThat(String.valueOf(actual.output())).contains("UNSUPPORTED_ACCOUNT").doesNotContain("12800.5");
        assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
    }

    @Test void recommendationUsesSpringRowsWithoutApplyingASecondJiuwenCatalogFilter() throws Exception {
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = recommendationServer("""
                {"status":"COMPLETED","source":"SpringProductCatalog","catalogVersion":"spring-catalog-v4",
                 "recommendations":[{"code":"SPRING-PARITY-01","name":"Spring目录专属稳健产品",
                 "riskLevel":"R2","riskLabel":"中低风险","yieldText":"3.5%","term":"灵活申赎",
                 "minInvest":"100.00 CNY","fee":"0.1%","assets":"国债"}]}
                """, requestBody);
        try {
            var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "低风险推荐"), null,
                    recommendationClient(server));
            assertThat(actual.tools()).isEqualTo(1);
            assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                    .contains("validate_risk", "filter_risk", "normalize_products");
            assertThat(String.valueOf(actual.output())).contains("SPRING-PARITY-01", "Spring目录专属稳健产品",
                    "spring-catalog-v4", "3.5%").doesNotContain("稳盈90天", "进取180天");
            assertThat(requestBody.get()).contains("\"query\":\"低风险推荐\"")
                    .doesNotContain("\"risk\"");
            assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(2);
            assertThat(actual.claims()).allSatisfy(claim -> assertThat(claim.accepted()).isTrue());
        } finally {
            server.stop(0);
        }
    }

    @Test void missingSharedRecommendationSourceWaitsWithoutFallingBackToStaticProducts() {
        var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "推荐稳健型理财产品"));
        String rendered = String.valueOf(actual.output());
        assertThat(rendered).contains("WAITING_SOURCE", "SHARED_PRODUCT_SOURCE_NOT_CONFIGURED")
                .doesNotContain("稳盈90天", "进取180天", "稳利宝稳健版");
    }

    @Test void unsupportedRiskDoesNotExecuteAnyRecommendationOrChildWorkflow() {
        var actual = run(BankWorkflowPlans.WEALTH, Map.of("query", "产品", "risk", "R9"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes().stream().map(ObservedWorkflowNode.NodeEvidence::runId).distinct()).hasSize(1);
        assertThat(String.valueOf(actual.output())).contains("UNSUPPORTED_RISK").doesNotContain("annualRate");
    }

    @Test void productExplainWaitsForAUsableSourceInsteadOfPresentingUnboundCatalogText() {
        var actual = run(BankWorkflowPlans.PRODUCT, Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"));
        assertThat(actual.tools()).isZero();
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("validate_product", "select_product", "format_product")
                .doesNotContain("unsupported_product");
        String rendered = String.valueOf(actual.output());
        assertThat(rendered).contains("WAITING_SOURCE", "稳利宝稳健版")
                .doesNotContain("WLB-WJ", "3.5%", "灵活申赎", "国债");
    }

    @Test void productExplainAcceptsOnlyMatchingKnowledgeEvidence() throws Exception {
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = knowledgeServer("""
                {"productName":"稳利宝稳健版","retrievalOutcome":"HIT","businessOutcome":"HIT",
                 "knowledgeVersion":"kb-v7","evidenceSource":"RAG_KNOWLEDGE_BASE",
                 "references":[{"documentId":"doc-7","productCode":"WLB-WJ","sourceVersion":"src-v3"}],
                 "evidenceText":"收益说明来自已绑定的知识原文。"}
                """, requestBody);
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"),
                    knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("COMPLETED", "收益说明来自已绑定的知识原文。", "kb-v7", "doc-7", "src-v3");
            assertThat(requestBody.get()).contains("\"productName\":\"稳利宝稳健版\"");
        } finally {
            server.stop(0);
        }
    }

    @Test void productExplainCanUseVersionedCatalogFallbackAfterRetrievalError() throws Exception {
        var server = knowledgeServer("""
                {"productName":"稳利宝稳健版","retrievalOutcome":"ERROR","businessOutcome":"FALLBACK_HIT",
                 "knowledgeVersion":"catalog-v2","evidenceSource":"PRODUCT_CATALOG",
                 "references":[{"documentId":"catalog-doc-2","productCode":"WLB-WJ","sourceVersion":"catalog-v2"}],
                 "evidenceText":"产品目录中的稳利宝资料。"}
                """, new java.util.concurrent.atomic.AtomicReference<>());
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"),
                    knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("COMPLETED", "产品目录中的稳利宝资料。", "目录回退", "catalog-doc-2");
        } finally {
            server.stop(0);
        }
    }

    @Test void productExplainWaitsWhenKnowledgeCitationNamesAnotherProduct() throws Exception {
        var server = knowledgeServer("""
                {"productName":"稳利宝稳健版","retrievalOutcome":"HIT","businessOutcome":"HIT",
                 "knowledgeVersion":"kb-v7","evidenceSource":"RAG_KNOWLEDGE_BASE",
                 "references":[{"documentId":"doc-other","productCode":"OTHER","sourceVersion":"src-v3"}],
                 "evidenceText":"不应展示的错配产品说明。"}
                """, new java.util.concurrent.atomic.AtomicReference<>());
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"),
                    knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("WAITING_SOURCE", "稳利宝稳健版")
                    .doesNotContain("不应展示的错配产品说明", "doc-other", "kb-v7");
        } finally {
            server.stop(0);
        }
    }

    @Test void productExplainWaitsWhenKnowledgeNamesAnotherProduct() throws Exception {
        var server = knowledgeServer("""
                {"productName":"汇添富现金宝","retrievalOutcome":"HIT","businessOutcome":"HIT",
                 "knowledgeVersion":"kb-v7","evidenceSource":"RAG_KNOWLEDGE_BASE",
                 "references":[{"documentId":"doc-other","productCode":"WLB-WJ","sourceVersion":"src-v3"}],
                 "evidenceText":"不应展示的其他产品说明。"}
                """, new java.util.concurrent.atomic.AtomicReference<>());
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"),
                    knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("WAITING_SOURCE", "稳利宝稳健版")
                    .doesNotContain("不应展示的其他产品说明", "doc-other", "kb-v7");
        } finally {
            server.stop(0);
        }
    }

    @Test void unknownProductConfiguredRagEmptyReturnsNoDataWithReceipt() throws Exception {
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = knowledgeServer("""
                {"productName":"活钱A ETF","retrievalOutcome":"EMPTY","businessOutcome":"EMPTY",
                 "knowledgeVersion":"kb-v8","evidenceSource":"NONE",
                 "references":[],"evidenceText":""}
                """, requestBody);
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"), knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(requestBody.get()).contains("\"productName\":\"活钱A ETF\"");
            assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                    .contains("validate_product", "select_product", "format_product")
                    .doesNotContain("unsupported_product");
            assertThat(rendered).contains("NO_DATA", "EMPTY", "NONE", "kb-v8")
                    .doesNotContain("PRODUCT_NOT_FOUND");
        } finally {
            server.stop(0);
        }
    }

    @Test void unknownProductRagErrorWaitsWithAnExplicitErrorReceipt() throws Exception {
        var server = knowledgeServer("""
                {"productName":"活钱A ETF","retrievalOutcome":"ERROR","businessOutcome":"EMPTY",
                 "knowledgeVersion":"kb-v8","evidenceSource":"NONE",
                 "references":[],"evidenceText":""}
                """, new java.util.concurrent.atomic.AtomicReference<>());
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"), knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("WAITING_SOURCE", "retrievalOutcome=ERROR",
                    "businessOutcome=ERROR", "evidenceSource=UNAVAILABLE",
                    "RAG_RETRIEVAL_ERROR").doesNotContain("NO_DATA");
        } finally {
            server.stop(0);
        }
    }

    @Test void sharedRagInputLimitsMatchTheControllerContract() throws Exception {
        String productName = "新产品" + "甲".repeat(100);
        String query = "q".repeat(600);
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = knowledgeServer("""
                {"productName":"%s","retrievalOutcome":"EMPTY","businessOutcome":"EMPTY",
                 "knowledgeVersion":"kb-v8","evidenceSource":"NONE",
                 "references":[],"evidenceText":""}
                """.formatted(productName), requestBody);
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", query, "product", productName), knowledgeClient(server));
            assertThat(String.valueOf(actual.output())).contains("NO_DATA", "kb-v8");
            assertThat(requestBody.get()).contains("\"productName\":\"" + productName + "\"")
                    .contains("\"question\":\"" + query + "\"");
        } finally {
            server.stop(0);
        }
    }

    @Test void sharedRagHttpFailureIsNotReportedAsEmptyOrAsAnUnconfiguredSource() throws Exception {
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = knowledgeServer(503, "upstream unavailable", requestBody);
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"), knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("WAITING_SOURCE", "HTTP_STATUS_503", "retrievalOutcome=ERROR")
                    .doesNotContain("NO_DATA", "upstream unavailable");
        } finally {
            server.stop(0);
        }
    }

    @Test void unknownProductRagHitWaitsForAProductIdentityBinding() throws Exception {
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = knowledgeServer("""
                {"productName":"活钱A ETF","retrievalOutcome":"HIT","businessOutcome":"HIT",
                 "knowledgeVersion":"kb-v8","evidenceSource":"RAG_KNOWLEDGE_BASE",
                 "references":[{"documentId":"etf-doc","productCode":"ETF-01","sourceVersion":"src-v2"}],
                 "evidenceText":"不得展示的未登记产品资料。"}
                """, requestBody);
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"), knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(requestBody.get()).contains("\"productName\":\"活钱A ETF\"");
            assertThat(rendered).contains("WAITING_SOURCE").doesNotContain("不得展示的未登记产品资料", "etf-doc", "ETF-01");
        } finally {
            server.stop(0);
        }
    }

    @Test void retrievalHitCannotBeReportedAsAnEmptyProductResult() throws Exception {
        var server = knowledgeServer("""
                {"productName":"稳利宝稳健版","retrievalOutcome":"HIT","businessOutcome":"EMPTY",
                 "knowledgeVersion":"kb-v7","evidenceSource":"RAG_KNOWLEDGE_BASE",
                 "references":[],"evidenceText":""}
                """, new java.util.concurrent.atomic.AtomicReference<>());
        try {
            var actual = run(BankWorkflowPlans.PRODUCT,
                    Map.of("query", "解读 稳利宝稳健版的收益", "product", "稳利宝稳健版"), knowledgeClient(server));
            String rendered = String.valueOf(actual.output());
            assertThat(rendered).contains("WAITING_SOURCE").doesNotContain("NO_DATA", "kb-v7");
        } finally {
            server.stop(0);
        }
    }

    private static com.sun.net.httpserver.HttpServer knowledgeServer(String response,
            java.util.concurrent.atomic.AtomicReference<String> requestBody) throws Exception {
        return knowledgeServer(200, response, requestBody);
    }

    private static com.sun.net.httpserver.HttpServer knowledgeServer(int status, String response,
            java.util.concurrent.atomic.AtomicReference<String> requestBody) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/product-knowledge", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        return server;
    }

    private static com.sun.net.httpserver.HttpServer recommendationServer(String response,
            java.util.concurrent.atomic.AtomicReference<String> requestBody) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/wealth-recommendations", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        return server;
    }

    private static SharedProductRecommendationClient recommendationClient(com.sun.net.httpserver.HttpServer server) {
        return SharedProductRecommendationClient.fromKnowledgeBinding("http://127.0.0.1:" + server.getAddress().getPort()
                + "/internal/bank/product-knowledge", "test-ingest-token-000000000000");
    }

    private static SharedProductKnowledgeClient knowledgeClient(com.sun.net.httpserver.HttpServer server) {
        return SharedProductKnowledgeClient.configured("http://127.0.0.1:" + server.getAddress().getPort()
                + "/internal/bank/product-knowledge", "test-ingest-token-000000000000");
    }

    @Test void unknownProductWithoutKnowledgeSourceWaitsForTheRequiredLookup() {
        var actual = run(BankWorkflowPlans.PRODUCT, Map.of("query", "解读 活钱A ETF的收益", "product", "活钱A ETF"));
        assertThat(actual.nodes()).extracting(ObservedWorkflowNode.NodeEvidence::nodeId)
                .contains("select_product", "format_product").doesNotContain("unsupported_product");
        assertThat(String.valueOf(actual.output())).contains("WAITING_SOURCE").doesNotContain("PRODUCT_NOT_FOUND");
    }
}
