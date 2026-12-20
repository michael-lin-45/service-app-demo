package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndependentL2ServicesTest {
    @TempDir Path temp;
    private WorkflowAgentHost host() {
        var host=mock(WorkflowAgentHost.class);
        when(host.observeL2Tools(any())).thenAnswer(call->call.getArgument(0));
        return host;
    }
    private WorkflowBankPipeline pipeline(String file) {
        return new WorkflowBankPipeline(temp.resolve(file),
                new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"), WorkflowBankSessions::newSession);
    }
    private WorkflowRequestContext request(String id) { return new WorkflowRequestContext("bank","owner",id,"turn-"+id,Context.root()); }
    private WorkflowPlanCompiler compiler() { return new WorkflowPlanCompiler(BankWorkflowTools::resolve,BankWorkflowPlans::require); }
    @Test void uncertainActionIsNotReportedCompletedOrRetried() throws Exception {
        var host=host(); var req=request("uncertain");
        when(host.understandTransfer("start","NONE",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER","李小白","500",true,null));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var card=com.openjiuwen.example.bankintent.agent.BankTools.transfer().getCard();
        var failingCompiler=new WorkflowPlanCompiler(name -> new com.openjiuwen.core.foundation.tool.function.LocalFunction(card,args -> {
            calls.incrementAndGet(); throw new IllegalStateException("injected action failure");
        }),BankWorkflowPlans::require);
        try (var pipeline=pipeline("uncertain.db")) {
            var l2=new TransferL2Service(host,pipeline,failingCompiler);
            assertEquals(TransferL2Service.Status.NO_PENDING,l2.handle("确认",TransferL2Service.Decision.CONFIRM,req).status());
            l2.handle("start",TransferL2Service.Decision.INPUT,req);
            assertThrows(Exception.class,()->l2.handle("确认",TransferL2Service.Decision.CONFIRM,req));
            assertEquals(TransferL2Service.Status.OUTCOME_UNKNOWN,l2.handle("确认",TransferL2Service.Decision.CONFIRM,req).status());
            assertEquals(1,calls.get());
        }
    }
    @Test void transferModelFieldsDriveQuestionsAndOnlyExplicitConfirmationExecutesOnce() throws Exception {
        var host=host();
        var req=request("t1");
        when(host.understandTransfer("我想转账","NONE",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,null,false,"请问您要转给谁？"));
        when(host.understandTransfer("李小白","ASK_RECIPIENT",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER","李小白",null,false,"转账金额是多少？"));
        when(host.understandTransfer("转账500元","ASK_AMOUNT",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,"500",true,null));
        try (var pipeline=pipeline("transfer.db")) {
            var l2=new TransferL2Service(host,pipeline,compiler());
            assertEquals(TransferL2Service.Status.ASK_RECIPIENT,l2.handle("我想转账",TransferL2Service.Decision.INPUT,req).status());
            assertThrows(IllegalStateException.class,()->l2.handle("确认",TransferL2Service.Decision.CONFIRM,req));
            assertEquals(TransferL2Service.Status.ASK_AMOUNT,l2.handle("李小白",TransferL2Service.Decision.INPUT,req).status());
            assertEquals(TransferL2Service.Status.ASK_CONFIRM,l2.handle("转账500元",TransferL2Service.Decision.INPUT,req).status());
            assertTrue(l2.handle("确认",TransferL2Service.Decision.CONFIRM,req).text().contains("TR-DEMO-0001"));
            assertEquals(TransferL2Service.Status.ALREADY_COMPLETED,l2.handle("确认",TransferL2Service.Decision.CONFIRM,req).status());
        }
    }
    @Test void transferCancellationAndAmbiguousQuestionDoNotExecute() throws Exception {
        var host=host(); var req=request("t2");
        when(host.understandTransfer("start","NONE",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,null,false,"请问您要转给谁？"));
        when(host.understandTransfer("bad","NONE",req)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,null,false,"请问转给谁和转账金额？"));
        try (var pipeline=pipeline("cancel.db")) {
            var l2=new TransferL2Service(host,pipeline,compiler());
            assertThrows(IllegalStateException.class,()->l2.handle("bad",TransferL2Service.Decision.INPUT,req));
            l2.handle("start",TransferL2Service.Decision.INPUT,req);
            assertEquals(TransferL2Service.Status.CANCELLED,l2.handle("取消",TransferL2Service.Decision.CANCEL,req).status());
            assertEquals(TransferL2Service.Status.NO_PENDING,l2.handle("确认",TransferL2Service.Decision.CONFIRM,req).status());
        }
    }
    @Test void wealthMissingFiltersPromptsAndCancelClearsPending() throws Exception {
        var host=host(); var req=request("w1");
        when(host.understandWealth("看看有什么理财产品",req)).thenReturn(new WealthModelUnderstanding.Result(null,null,null,"您想了解哪方面的产品？"));
        try (var pipeline=pipeline("wealth.db")) {
            var l2=new WealthFilterL2Service(host,pipeline,compiler());
            var first=l2.handle("看看有什么理财产品",WealthFilterL2Service.Decision.INPUT,req);
            assertEquals(WealthFilterL2Service.Status.ASK_CLARIFY,first.status());
            assertEquals("server",first.cards().get(0).get("source"));
            var options=(java.util.List<java.util.Map<String,Object>>)first.cards().get(0).get("options");
            assertEquals(com.mobilebank.contract.WealthFilterProductTypes.VALUES,options.stream().map(o->o.get("value")).toList());
            assertEquals(WealthFilterL2Service.Status.CANCELLED,l2.handle("取消",WealthFilterL2Service.Decision.CANCEL,req).status());
        }
    }
    @Test void wealthChoiceRunsParentAndCatalogChildWithSuppliedFixtureTool() throws Exception {
        var host=host(); var req=request("w2");
        when(host.understandWealth("看看有什么理财产品",req)).thenReturn(new WealthModelUnderstanding.Result(null,null,null,"您想了解哪方面的产品？"));
        when(host.understandWealth("理财",req)).thenThrow(new IllegalStateException("unexpected second extraction"));
        var published=new java.util.ArrayList<String>();
        try (var pipeline=new WorkflowBankPipeline(temp.resolve("wealth-choice.db"),
                new GraphPublisher((path,body)-> { if(path.endsWith("graph-runs")) published.add(new String(body, java.nio.charset.StandardCharsets.UTF_8)); return GraphReplies.reply(path,body,200); },"bank","owner"),WorkflowBankSessions::newSession)) {
            var card=com.openjiuwen.core.foundation.tool.ToolCard.builder().id("recommend_wealth").name("recommend_wealth")
                    .description("isolated fixture")
                    .inputParams(java.util.Map.of("type","object","properties",java.util.Map.of(
                            "query",java.util.Map.of("type","string"), "risk",java.util.Map.of("type","string"),
                            "productType",java.util.Map.of("type","string"), "focusArea",java.util.Map.of("type","string")),
                            "required",java.util.List.of("query"))).build();
            var fixtureCompiler=new WorkflowPlanCompiler(name -> new com.openjiuwen.core.foundation.tool.function.LocalFunction(card,
                    args -> java.util.Map.of("status","COMPLETED","recommendations",java.util.List.of(
                            java.util.Map.of("product","测试产品","risk","R2","annualRate","2.8%")))), BankWorkflowPlans::require);
            var l2=new WealthFilterL2Service(host,pipeline,fixtureCompiler);
            assertEquals(WealthFilterL2Service.Status.ASK_CLARIFY,l2.handle("看看有什么理财产品",WealthFilterL2Service.Decision.INPUT,req).status());
            assertEquals(WealthFilterL2Service.Status.COMPLETED,l2.handle("理财",WealthFilterL2Service.Decision.FOLLOW,req).status());
            verify(host,never()).understandWealth("理财", req);
            assertThrows(IllegalStateException.class, () -> l2.handle("理财",WealthFilterL2Service.Decision.FOLLOW,req));
            assertTrue(published.stream().anyMatch(body -> body.contains("bank.wealth.recommend.v1")));
            assertTrue(published.stream().anyMatch(body -> body.contains("bank.wealth.catalog.v1")));
        }
    }
    @Test void onlyExactChoicesInTheSamePendingSessionSkipExtraction() throws Exception {
        var host=host();
        var first=request("choice-a");
        var other=request("choice-b");
        when(host.understandWealth(anyString(),any())).thenReturn(
                new WealthModelUnderstanding.Result(null,null,null,"请选择类型"));
        try (var pipeline=pipeline("choice.db")) {
            var l2=new WealthFilterL2Service(host,pipeline,compiler());
            l2.handle("看看有什么理财产品",WealthFilterL2Service.Decision.INPUT,first);
            l2.handle("基金",WealthFilterL2Service.Decision.FOLLOW,other);
            verify(host).understandWealth("基金",other);
            l2.handle("我想看看稳健的基金",WealthFilterL2Service.Decision.FOLLOW,first);
            verify(host).understandWealth("我想看看稳健的基金",first);
            l2.handle("取消",WealthFilterL2Service.Decision.CANCEL,first);
            l2.handle("基金",WealthFilterL2Service.Decision.FOLLOW,first);
            verify(host).understandWealth("基金",first);
        }
    }
}
