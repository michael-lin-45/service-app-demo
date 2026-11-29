package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ProductGraphExecutionTest {
    @Test void missingProductAsksBeforeRetrievalAndInterpretation() {
        Model model = mock(Model.class);
        when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                AssistantMessage.builder().content("{\"productName\":\"\"}").build()));
        var interpreter = new ProductInterpretationModel(() -> model, GlobalOpenTelemetry.getTracer("missing-product-test"));
        var compiler = new WorkflowPlanCompiler(name -> { throw new AssertionError("No upstream tool permitted"); },
                BankWorkflowPlans::require, null, null, interpreter);
        var nodes = new ArrayList<ObservedWorkflowNode.NodeEvidence>();
        var compiled = compiler.compileObserved(ProductInterpretationL2Workflow.plan(),
                WorkflowRunScope.minimal("missing-product-test"), new EdgeTransferRegistry(), nodes, new ArrayList<>(),
                WorkflowBankSessions.newSession());
        var output = compiled.execute(Map.of("query", "请解读产品", "product", ""), compiled.planHash());
        assertNotNull(ProductInterpretationL2Workflow.question(output.getResult()));
        var ids = nodes.stream().map(ObservedWorkflowNode.NodeEvidence::nodeId).toList();
        assertTrue(ids.contains("askProductName"));
        assertFalse(ids.contains("select_product"));
        assertFalse(ids.contains("interpret_product"));
        verify(model, times(1)).invoke(any(List.class));
    }

    @Test void realWorkflowRunsInterpretationBetweenRetrievalAndFormatting() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/bank/product-knowledge", exchange -> {
            byte[] bytes = ("{\"productName\":\"汇添富蓝筹稳健混合\",\"retrievalOutcome\":\"HIT\",\"businessOutcome\":\"HIT\","
                    + "\"knowledgeVersion\":\"test-kb\",\"evidenceSource\":\"RAG_KNOWLEDGE_BASE\","
                    + "\"references\":[{\"documentId\":\"product:519066\",\"productCode\":\"519066\",\"sourceVersion\":\"test-v1\"}],"
                    + "\"evidenceText\":\"隔离测试产品依据，不是实际RAG命中\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            Model model = mock(Model.class);
            when(model.invoke(any(List.class))).thenReturn(CompletableFuture.completedFuture(
                    AssistantMessage.builder().content("隔离测试模型解释").build()));
            var interpreter = new ProductInterpretationModel(() -> model, GlobalOpenTelemetry.getTracer("product-graph-test"));
            var knowledge = SharedProductKnowledgeClient.configured("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/internal/bank/product-knowledge", "local-test-token-000000000000");
            var compiler = new WorkflowPlanCompiler(name -> { throw new AssertionError("Unexpected upstream tool"); },
                    BankWorkflowPlans::require, null, knowledge, interpreter);
            var nodes = new ArrayList<ObservedWorkflowNode.NodeEvidence>();
            var claims = new ArrayList<EdgeTransferRegistry.Claim>();
            var compiled = compiler.compileObserved(ProductInterpretationL2Workflow.plan(),
                    WorkflowRunScope.minimal("product-graph-test"), new EdgeTransferRegistry(), nodes, claims,
                    WorkflowBankSessions.newSession());
            var output = compiled.execute(Map.of("query", "基金519066怎么样？", "product", "519066"), compiled.planHash());
            assertEquals(com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED, output.getState());
            var ids = nodes.stream().map(ObservedWorkflowNode.NodeEvidence::nodeId).toList();
            assertTrue(ids.indexOf("select_product") < ids.indexOf("interpret_product"));
            assertTrue(ids.indexOf("interpret_product") < ids.indexOf("format_product"));
            assertTrue(String.valueOf(output.getResult()).contains("隔离测试模型解释"));
            assertTrue(String.valueOf(output.getResult()).contains("product:519066"));
            verify(model, times(1)).invoke(any(List.class));
        } finally { server.stop(0); }
    }
}
