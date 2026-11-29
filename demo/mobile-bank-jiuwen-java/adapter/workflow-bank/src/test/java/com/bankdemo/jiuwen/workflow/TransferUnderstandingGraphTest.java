package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import io.opentelemetry.context.Context;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TransferUnderstandingGraphTest {
    @TempDir Path temp;
    @Test void wealthModelFilterReachesRealGraphOutput() throws Exception {
        Model model = mock(Model.class, CALLS_REAL_METHODS);
        doReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                .content("{\"risk\":\"保守\",\"productType\":\"基金\",\"focusArea\":null,\"question\":null}").build()))
                .when(model).invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any());
        try (var pipeline = new WorkflowBankPipeline(temp.resolve("wealth.db"),
                new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"), WorkflowBankSessions::newSession)) {
            var host = new WorkflowAgentHost(pipeline, new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require), () -> model);
            var result = host.understandWealth("低风险基金", new WorkflowRequestContext("bank", "owner", "wealth-session", "wealth-turn", Context.root()));
            assertEquals("保守", result.risk());
            assertEquals("基金", result.productType());
            assertNull(result.focusArea());
            assertTrue(result.hasFilter());
        }
    }
    @Test void modelOutputReachesGraphResult() throws Exception {
        Model model = mock(Model.class, CALLS_REAL_METHODS);
        doReturn(CompletableFuture.completedFuture(AssistantMessage.builder()
                        .content("{\"intent\":\"TRANSFER\",\"recipient\":\"李小白\",\"amount\":\"500\",\"amountPresent\":true}").build()))
                .when(model).invoke(org.mockito.ArgumentMatchers.<List<BaseMessage>>any(), any());
        try (var pipeline = new WorkflowBankPipeline(temp.resolve("journal.db"),
                new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"),
                WorkflowBankSessions::newSession)) {
            var host = new WorkflowAgentHost(pipeline, new WorkflowPlanCompiler(BankWorkflowTools::resolve, BankWorkflowPlans::require), () -> model);
            var result = host.understandTransfer("给李小白转500", "NONE", new WorkflowRequestContext("bank", "owner", "test-session", "test-turn", Context.root()));
            assertEquals("TRANSFER", result.intent());
            assertEquals("李小白", result.recipient());
            assertEquals("500", result.amount());
            assertTrue(result.amountPresent());
        }
    }
}
