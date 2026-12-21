package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.context.Context;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bankdemo.jiuwen.workflow.TransferL2Service.Decision;
import com.bankdemo.jiuwen.workflow.TransferL2Service.Status;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TransferConfirmationSubmissionTest {
    private static final String AMOUNT = "转账金额：向李小白转账 CNY 1000 元";
    private static final String LEGACY_AMOUNT = "确认向李小白转账 CNY 1000 元";
    private static final String CONFIRM = "确认转账：向李小白转账 CNY 1000 元";
    private static final String CANCEL = "取消转账：向李小白转账 CNY 1000 元";

    @TempDir Path temp;

    final class Fixture implements AutoCloseable {
        final WorkflowAgentHost host = mock(WorkflowAgentHost.class);
        final AtomicInteger calls = new AtomicInteger();
        final WorkflowRequestContext request = newRequest("session-" + UUID.randomUUID());
        final WorkflowBankPipeline pipeline;
        final TransferL2Service service;

        Fixture(boolean fail) throws Exception {
            pipeline = new WorkflowBankPipeline(temp.resolve(UUID.randomUUID() + ".db"),
                    new GraphPublisher((p, b) -> GraphReplies.reply(p, b, 200), "bank", "owner"),
                    WorkflowBankSessions::newSession);
            when(host.observeL2Tools(any())).thenAnswer(call -> call.getArgument(0));
            var card = com.openjiuwen.example.bankintent.agent.BankTools.transfer().getCard();
            var compiler = new WorkflowPlanCompiler(name ->
                    new com.openjiuwen.core.foundation.tool.function.LocalFunction(card, args -> {
                        calls.incrementAndGet();
                        if (fail) throw new IllegalStateException("fixture-only failure");
                        return Map.of("status", "COMPLETED", "recipient", args.get("recipient"),
                                "amount", args.get("amount"), "currency", "CNY", "transferId", "fixture-only");
                    }));
            service = new TransferL2Service(host, pipeline, compiler);

            when(host.understandTransfer("我想转账", "NONE", request))
                    .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", null, null,
                            false, "请问您要转给谁？"));
            when(host.understandTransfer("李小白", "ASK_RECIPIENT", request))
                    .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", "李小白", null,
                            false, "转账金额是多少？"));
            for (String amount : List.of(AMOUNT, LEGACY_AMOUNT)) {
                when(host.understandTransfer(amount, "ASK_AMOUNT", request))
                        .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", "李小白", "1000", true, null));
            }
        }

        TransferL2Service.Reply toAmount() throws Exception {
            assertEquals(Status.ASK_RECIPIENT, send("我想转账").status());
            return send("李小白");
        }

        TransferL2Service.Reply send(String input) throws Exception {
            return service.handle(input, classify(input), request);
        }

        public void close() throws Exception { pipeline.close(); }
    }

    @Test void actualServerAmountCardOnlyPreviewsAndPreviewActionExecutesExactlyOnce() throws Exception {
        try (var f = new Fixture(false)) {
            var amount = f.toAmount();
            assertEquals(Status.ASK_AMOUNT, amount.status());
            assertEquals(0, f.calls.get());
            var amountCard = amount.cards().get(0);
            assertEquals("server", amountCard.get("source"));
            assertEquals("下一步", amountCard.get("submitLabel"));
            assertTrue(amountCard.get("subtitle").toString().contains("李小白"));

            String submitted = amountCard.get("submitTemplate").toString().replace("{amount}", "1000");
            assertEquals(AMOUNT, submitted);
            var preview = f.send(submitted);
            assertEquals(Status.ASK_CONFIRM, preview.status());
            assertEquals(Status.ASK_CONFIRM, f.send(submitted).status());
            assertEquals(0, f.calls.get());
            var card = preview.cards().get(0);
            assertEquals("server", card.get("source"));
            assertEquals("spec", card.get("kind"));
            assertEquals(List.of(Map.of("label", "收款人", "value", "李小白"),
                    Map.of("label", "转账金额", "value", "CNY 1000")), card.get("fields"));

            String confirm = action(card, 0);
            assertEquals(CONFIRM, confirm);
            assertEquals(CANCEL, action(card, 1));
            var confirmTurn = newRequest(f.request.sessionId());
            assertNotEquals(f.request.inputTurnId(), confirmTurn.inputTurnId());
            var result = f.service.handle(confirm, classify(confirm), confirmTurn);
            assertEquals(Status.COMPLETED, result.status());
            assertTrue(result.text().contains("fixture-only"));
            assertEquals(1, f.calls.get());

            assertEquals(Status.ALREADY_COMPLETED, f.send(confirm).status());
            assertEquals(Status.ALREADY_COMPLETED, f.send(submitted).status());
            assertEquals(1, f.calls.get());
            verify(f.host, times(3)).understandTransfer(anyString(), anyString(), eq(f.request));
        }
    }

    @Test void timedOutAmountIsNotConfirmedOrExecutedAndTheSessionCanRetry() throws Exception {
        try (var f = new Fixture(false)) {
            f.toAmount();
            String form = "转账金额：向李小白转账 CNY 500 元";
            when(f.host.understandTransfer(form, "ASK_AMOUNT", f.request))
                    .thenThrow(new WorkflowAgentHost.TransferUnderstandingTimeout(null))
                    .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", "李小白", "500", true, null));
            var retry = f.send(form);
            assertEquals(Status.ASK_AMOUNT, retry.status());
            assertTrue(retry.text().contains("未转账"));
            assertEquals(form, retry.cards().get(0).get("submitTemplate").toString().replace("{amount}", "500"));
            verify(f.host, times(1)).understandTransfer(form, "ASK_AMOUNT", f.request);
            assertThrows(IllegalStateException.class, () -> f.send("确认"));
            assertThrows(IllegalStateException.class, () -> f.send(form.replace("李小白", "其他")));
            var preview = f.send(form);
            assertEquals(Status.ASK_CONFIRM, preview.status());
            assertEquals(0, f.calls.get());
            assertEquals(Status.COMPLETED, f.send(action(preview.cards().get(0), 0)).status());
            assertEquals(1, f.calls.get());
        }
    }

    @Test void typedAndLegacyAmountsStillRequireSeparateExplicitConfirmation() throws Exception {
        for (String amount : List.of("转账1000元", LEGACY_AMOUNT)) {
            try (var f = new Fixture(false)) {
                f.toAmount();
                if (amount.equals("转账1000元")) {
                    when(f.host.understandTransfer(amount, "ASK_AMOUNT", f.request))
                            .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", null, "1000", true, null));
                }

                assertEquals(Status.ASK_CONFIRM, f.send(amount).status());
                assertEquals(0, f.calls.get());
                assertEquals(Status.COMPLETED, f.send("确认").status());
                assertEquals(1, f.calls.get());
            }
        }
    }

    @Test void cancelledOrCrossSessionPreviewCannotBeConfirmed() throws Exception {
        try (var f = new Fixture(false)) {
            f.toAmount();
            assertEquals(Status.ASK_CONFIRM, f.send(AMOUNT).status());
            var otherSession = newRequest("session-other");
            assertEquals(Status.NO_PENDING, f.service.handle(CONFIRM, classify(CONFIRM), otherSession).status());
            assertEquals(Status.CANCELLED, f.send(CANCEL).status());
            assertEquals(Status.NO_PENDING, f.send(CONFIRM).status());
            assertEquals(Status.NO_PENDING, f.send(LEGACY_AMOUNT).status());
            assertEquals(0, f.calls.get());
        }
    }

    @Test void stalePreviewActionsCannotConfirmOrCancelChangedAmount() throws Exception {
        try (var f = new Fixture(false)) {
            f.toAmount();
            assertEquals(Status.ASK_CONFIRM, f.send(AMOUNT).status());
            when(f.host.understandTransfer("改成2000元", "ASK_CONFIRM", f.request))
                    .thenReturn(new TransferModelUnderstanding.Result("TRANSFER", null, "2000", true, null));
            var changed = f.send("改成2000元");
            assertThrows(IllegalStateException.class, () -> f.send(CONFIRM));
            assertThrows(IllegalStateException.class, () -> f.send(CANCEL));
            assertThrows(IllegalStateException.class, () -> f.send(LEGACY_AMOUNT));
            assertEquals(0, f.calls.get());
            assertEquals(Status.COMPLETED, f.send(action(changed.cards().get(0), 0)).status());
            assertEquals(1, f.calls.get());
        }
    }

    @Test void wrongRecipientAndNonCnyOrInvalidAmountAreRejectedBeforeModelOrTool() throws Exception {
        try (var f = new Fixture(false)) {
            f.toAmount();
            for (String input : List.of("确认向张三转账 CNY 1000 元", "确认向李小白转账 USD 1000 元",
                    "确认向李小白转账 CNY 0 元", "确认向李小白转账 CNY -1 元")) {
                assertEquals(Decision.AMOUNT_SUBMISSION, classify(input));
                assertThrows(IllegalStateException.class, () -> f.send(input));
            }
            assertEquals(0, f.calls.get());
            verify(f.host, times(2)).understandTransfer(anyString(), anyString(), eq(f.request));
        }
    }

    @Test void realModelExtractionMustAgreeWithOriginalRecipientAndAmount() throws Exception {
        var wrongRecipient = new TransferModelUnderstanding.Result("TRANSFER", "张三", "1000", true, null);
        var wrongAmount = new TransferModelUnderstanding.Result("TRANSFER", "李小白", "1001", true, null);
        for (var mismatch : List.of(wrongRecipient, wrongAmount)) {
            try (var f = new Fixture(false)) {
                f.toAmount();
                when(f.host.understandTransfer(AMOUNT, "ASK_AMOUNT", f.request)).thenReturn(mismatch);
                assertThrows(IllegalStateException.class, () -> f.send(AMOUNT));
                assertEquals(0, f.calls.get());
            }
        }
    }

    @Test void amountAndConfirmActionsRequireTheAppropriatePendingStageInThisSession() throws Exception {
        try (var f = new Fixture(false)) {
            assertEquals(Status.NO_PENDING, f.send(AMOUNT).status());
            f.send("我想转账");
            assertThrows(IllegalStateException.class, () -> f.send(AMOUNT));
            f.send("李小白");
            assertThrows(IllegalStateException.class, () -> f.send(CONFIRM));
            assertThrows(IllegalStateException.class, () -> f.send("确认"));
            assertEquals(0, f.calls.get());
        }
    }

    @Test void unknownToolOutcomeDoesNotAllowRepeatedExecution() throws Exception {
        try (var f = new Fixture(true)) {
            f.toAmount();
            assertEquals(Status.ASK_CONFIRM, f.send(AMOUNT).status());
            assertThrows(Exception.class, () -> f.send(CONFIRM));
            assertEquals(Status.OUTCOME_UNKNOWN, f.send(CONFIRM).status());
            assertEquals(Status.OUTCOME_UNKNOWN, f.send(LEGACY_AMOUNT).status());
            assertEquals(1, f.calls.get());
        }
    }

    private static WorkflowRequestContext newRequest(String session) {
        return new WorkflowRequestContext("bank", "owner", session, "turn-" + UUID.randomUUID(), Context.root());
    }

    private static Decision classify(String input) {
        return TransferL2Service.decision(input, "确认".equals(input), "取消".equals(input));
    }

    private static String action(Map<String, Object> card, int index) {
        var actions = (List<?>) card.get("actions");
        return (String) ((Map<?, ?>) actions.get(index)).get("send");
    }
}
