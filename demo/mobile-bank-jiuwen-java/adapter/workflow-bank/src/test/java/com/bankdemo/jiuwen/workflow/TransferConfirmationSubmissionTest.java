package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TransferConfirmationSubmissionTest {
    @TempDir Path temp;
    private final String original="确认向李小白转账 CNY 500 元";
    final class Fixture implements AutoCloseable {
        final WorkflowAgentHost host=mock(WorkflowAgentHost.class);
        final AtomicInteger calls=new AtomicInteger();
        final WorkflowRequestContext request=new WorkflowRequestContext("bank","owner","session-"+UUID.randomUUID(),"turn-"+UUID.randomUUID(),Context.root());
        final WorkflowBankPipeline pipeline;
        final TransferL2Service service;
        Fixture(boolean fail) throws Exception {
            pipeline=new WorkflowBankPipeline(temp.resolve(UUID.randomUUID()+".db"),new GraphPublisher((p,b)->GraphReplies.reply(p,b,200),"bank","owner"),WorkflowBankSessions::newSession);
            when(host.observeL2Tools(any())).thenAnswer(call->call.getArgument(0));
            var card=com.openjiuwen.example.bankintent.agent.BankTools.transfer().getCard();
            var compiler=new WorkflowPlanCompiler(name->new com.openjiuwen.core.foundation.tool.function.LocalFunction(card,args->{
                calls.incrementAndGet();if(fail)throw new IllegalStateException("fixture-only failure");
                return Map.of("status","COMPLETED","recipient",args.get("recipient"),"amount",args.get("amount"),"currency","CNY","transferId","fixture-only");
            }));
            service=new TransferL2Service(host,pipeline,compiler);
            when(host.understandTransfer("我想转账","NONE",request)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,null,false,"请问您要转给谁？"));
            when(host.understandTransfer("李小白","ASK_RECIPIENT",request)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER","李小白",null,false,"转账金额是多少？"));
            when(host.understandTransfer(original,"ASK_AMOUNT",request)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER","李小白","500",true,null));
        }
        TransferL2Service.Reply toAmount() throws Exception {
            assertEquals(TransferL2Service.Status.ASK_RECIPIENT,service.handle("我想转账",TransferL2Service.Decision.INPUT,request).status());
            return service.handle("李小白",TransferL2Service.Decision.INPUT,request);
        }
        public void close() throws Exception { pipeline.close(); }
    }
    @Test void actualServerFormSubmitsRecipientCurrencyAmountAndOneExplicitConfirmation() throws Exception {
        try(var f=new Fixture(false)) {
            var amount=f.toAmount();assertEquals(TransferL2Service.Status.ASK_AMOUNT,amount.status());assertEquals(0,f.calls.get());
            var card=amount.cards().get(0);assertEquals("server",card.get("source"));
            assertTrue(card.get("subtitle").toString().contains("李小白"));
            String submitted=card.get("submitTemplate").toString().replace("{amount}","500");assertEquals(original,submitted);
            assertTrue(TransferL2Service.isConfirmedAmountSubmission(submitted));
            assertEquals(TransferL2Service.Status.COMPLETED,f.service.handle(submitted,TransferL2Service.Decision.CONFIRM_INPUT,f.request).status());
            assertEquals(1,f.calls.get());
            assertEquals(TransferL2Service.Status.ALREADY_COMPLETED,f.service.handle(submitted,TransferL2Service.Decision.CONFIRM_INPUT,f.request).status());
            assertEquals(TransferL2Service.Status.ALREADY_COMPLETED,f.service.handle("确认",TransferL2Service.Decision.CONFIRM,f.request).status());
            assertEquals(1,f.calls.get());verify(f.host,times(3)).understandTransfer(anyString(),anyString(),eq(f.request));
        }
    }
    @Test void ordinaryAmountSupplementStillRequiresSeparateExplicitConfirmation() throws Exception {
        try(var f=new Fixture(false)) {
            f.toAmount();when(f.host.understandTransfer("转账500元","ASK_AMOUNT",f.request)).thenReturn(new TransferModelUnderstanding.Result("TRANSFER",null,"500",true,null));
            assertFalse(TransferL2Service.isConfirmedAmountSubmission("转账500元"));
            assertEquals(TransferL2Service.Status.ASK_CONFIRM,f.service.handle("转账500元",TransferL2Service.Decision.INPUT,f.request).status());assertEquals(0,f.calls.get());
            assertEquals(TransferL2Service.Status.COMPLETED,f.service.handle("确认",TransferL2Service.Decision.CONFIRM,f.request).status());assertEquals(1,f.calls.get());
        }
    }
    @Test void cancelAndStaleCardNeverExecuteOrRestorePending() throws Exception {
        try(var f=new Fixture(false)) {
            f.toAmount();assertEquals(TransferL2Service.Status.CANCELLED,f.service.handle("取消",TransferL2Service.Decision.CANCEL,f.request).status());
            assertEquals(TransferL2Service.Status.NO_PENDING,f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request).status());
            assertEquals(0,f.calls.get());verify(f.host,times(2)).understandTransfer(anyString(),anyString(),eq(f.request));
        }
    }
    @Test void wrongRecipientAndNonCnyOrInvalidAmountAreRejectedBeforeModelOrTool() throws Exception {
        try(var f=new Fixture(false)) {
            f.toAmount();
            assertThrows(IllegalStateException.class,()->f.service.handle("确认向张三转账 CNY 500 元",TransferL2Service.Decision.CONFIRM_INPUT,f.request));
            for(String bad:List.of("确认向李小白转账 USD 500 元","确认向李小白转账 CNY 0 元","确认向李小白转账 CNY -1 元")) {
                assertFalse(TransferL2Service.isConfirmedAmountSubmission(bad));
                assertThrows(IllegalStateException.class,()->f.service.handle(bad,TransferL2Service.Decision.CONFIRM_INPUT,f.request));
            }
            assertEquals(0,f.calls.get());verify(f.host,times(2)).understandTransfer(anyString(),anyString(),eq(f.request));
        }
    }
    @Test void realModelExtractionMustAgreeWithOriginalRecipientAndAmount() throws Exception {
        for(var mismatch:List.of(new TransferModelUnderstanding.Result("TRANSFER","张三","500",true,null),new TransferModelUnderstanding.Result("TRANSFER","李小白","501",true,null))) {
            try(var f=new Fixture(false)) {
                f.toAmount();when(f.host.understandTransfer(original,"ASK_AMOUNT",f.request)).thenReturn(mismatch);
                assertThrows(IllegalStateException.class,()->f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request));assertEquals(0,f.calls.get());
            }
        }
    }
    @Test void explicitSubmissionNeedsThisSessionsRecipientStage() throws Exception {
        try(var f=new Fixture(false)) {
            assertEquals(TransferL2Service.Status.NO_PENDING,f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request).status());
            f.service.handle("我想转账",TransferL2Service.Decision.INPUT,f.request);
            assertThrows(IllegalStateException.class,()->f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request));assertEquals(0,f.calls.get());
        }
    }
    @Test void unknownToolOutcomeDoesNotAllowRepeatedExplicitSubmission() throws Exception {
        try(var f=new Fixture(true)) {
            f.toAmount();assertThrows(Exception.class,()->f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request));
            assertEquals(TransferL2Service.Status.OUTCOME_UNKNOWN,f.service.handle(original,TransferL2Service.Decision.CONFIRM_INPUT,f.request).status());assertEquals(1,f.calls.get());
        }
    }
}
