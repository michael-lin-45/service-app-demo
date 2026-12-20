package com.mobileagent.app.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.mock.MockBankingService.TransferResult;
import com.mobileagent.app.observability.BankTurnIdentity;
import com.mobileagent.app.observability.SessionBridge;
import com.mobileagent.app.observability.SpringTransferReceipt;
import com.mobileagent.app.observability.payload.PayloadStore;
import com.mobileagent.app.observability.session.SessionEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SpringTransferReceiptSenderTest {
    private static final String TRACE = "0123456789abcdef0123456789abcdef";
    private static final String ATTEMPT = "2eef705d-55a8-4063-980b-dd4bd37ebe2b";
    private static final BigDecimal AMOUNT = new BigDecimal("50.25");
    private static final Currency CNY = Currency.getInstance("CNY");
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void successfulDemoExecutionCreatesOnePrivateAttemptBoundTerminal() throws Exception {
        var events = new ArrayList<SessionEvent>();
        var payloadStore = mock(PayloadStore.class);
        var bridge = new SessionBridge(events::add, payloadStore, false, true);
        assertThat(bridge.captureProductReceipt(ATTEMPT)).isNull();
        var capture = bridge.captureTransferReceipt(ATTEMPT);
        TransferResult result = capture.observe(
                () -> new MockBankingService().executeTransfer("CANARY receiver", AMOUNT, "CANARY purpose"));
        assertThat(result.currency()).isEqualTo(CNY);
        var terminal = StreamChunk.complete("TRANSFER", "Completed").withBusinessResult("TRANSFER", "SUCCESS");
        assertThat(BankController.transferReceiptTerminal(terminal)).isTrue();
        assertThat(JSON.writeValueAsString(terminal)).doesNotContain("spring-transfer", "business_result", "CANARY");

        var receipt = capture.forTerminal(ATTEMPT);
        assertThat(receipt).isNotNull();
        report(bridge, ATTEMPT, TRACE, "COMPLETED", false, receipt);
        verifyNoInteractions(payloadStore);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.schemaVersion()).isEqualTo("1.3");
            assertThat(event.eventId()).matches("[0-9a-f]{64}");
            assertThat(event.turnId()).isEqualTo("accepted-turn");
            assertThat(event.traceId()).isEqualTo(TRACE);
            assertThat(event.payloadRef()).isNull();
            assertThat(event.safeProjection()).containsEntry("attempt_id", ATTEMPT)
                    .containsEntry("business_result_state", "AVAILABLE")
                    .containsEntry("business_result", receipt.businessResult())
                    .doesNotContainKeys("input_summary", "output_summary", "user_id_token");
        });
        var operation = operation(receipt);
        assertThat(operation.get("tool_name")).isEqualTo("execute_transfer");
        assertThat(operation.get("outcome")).isEqualTo("COMPLETED");
        assertThat(operation.get("result_code")).isEqualTo("COMPLETED");
        assertThat(operation.get("code_source")).isEqualTo("TOOL_STATUS");
        assertThat(operation.get("receipt_kind")).isEqualTo("DEMO_SIMULATION_RESULT");
        assertThat(operation.get("receipt")).isEqualTo(
                Map.of("amount", AMOUNT, "currency", "CNY", "transferId", result.txnId()));
        var invocation = ((String) operation.get("operation_id")).substring("spring-transfer-op:".length());
        assertThat(operation.get("tool_call_id")).isEqualTo("spring-transfer-call:" + invocation);
        var anotherExecution = new SpringTransferReceipt.Capture(ATTEMPT);
        anotherExecution.observe(() -> result);
        assertThat(operation(anotherExecution.forTerminal(ATTEMPT)).get("operation_id"))
                .isNotEqualTo(operation.get("operation_id"));
        assertThat(JSON.writeValueAsString(events.get(0))).doesNotContain("CANARY");
    }

    @Test
    void absentInvalidFailureOrMultipleExecutionsCannotYieldReceipt() {
        assertThat(new SpringTransferReceipt.Capture(ATTEMPT).forTerminal(ATTEMPT)).isNull();
        for (var invalid : List.of(result(false, AMOUNT, "TXN-actual", CNY),
                result(true, AMOUNT, "TXN-actual", null),
                result(true, AMOUNT, "TXN-actual", Currency.getInstance("USD")),
                result(true, BigDecimal.ZERO, "TXN-actual", CNY),
                result(true, BigDecimal.ONE.negate(), "TXN-actual", CNY),
                result(true, new BigDecimal("1e310"), "TXN-actual", CNY),
                result(true, AMOUNT, " ", CNY),
                result(true, AMOUNT, "1234567890123456", CNY))) {
            var capture = new SpringTransferReceipt.Capture(ATTEMPT);
            assertThat(capture.observe(() -> invalid)).isSameAs(invalid);
            assertThat(capture.forTerminal(ATTEMPT)).isNull();
        }

        var thrown = new SpringTransferReceipt.Capture(ATTEMPT);
        assertThatThrownBy(() -> thrown.observe(() -> { throw new IllegalStateException("failed"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(thrown.forTerminal(ATTEMPT)).isNull();

        var repeated = new SpringTransferReceipt.Capture(ATTEMPT);
        var success = result(true, AMOUNT, "TXN-actual", CNY);
        repeated.observe(() -> success);
        assertThat(repeated.forTerminal("other-attempt")).isNull();
        repeated.observe(() -> success);
        assertThat(repeated.forTerminal(ATTEMPT)).isNull();
    }

    @Test
    void disabledWrongAttemptMissingTraceRerouteAndCancellationStayOnOrdinaryEventPath() {
        var events = new ArrayList<SessionEvent>();
        var disabled = new SessionBridge(events::add);
        var enabled = new SessionBridge(events::add, null, false, true);
        assertThat(disabled.captureTransferReceipt(ATTEMPT)).isNull();
        var capture = enabled.captureTransferReceipt(ATTEMPT);
        capture.observe(() -> result(true, AMOUNT, "TXN-actual", CNY));
        var receipt = capture.forTerminal(ATTEMPT);
        report(disabled, ATTEMPT, TRACE, "COMPLETED", false, receipt);
        report(enabled, "other-attempt", TRACE, "COMPLETED", false, receipt);
        report(enabled, ATTEMPT, "other-root", "COMPLETED", false, receipt);
        report(enabled, ATTEMPT, TRACE, "COMPLETED", true, receipt);
        report(enabled, ATTEMPT, TRACE, "CANCELLED", false, receipt);
        assertThat(events).hasSize(5).allSatisfy(event -> {
            assertThat(event.schemaVersion()).isEqualTo("1.0");
            assertThat(event.safeProjection()).doesNotContainKeys("business_result", "business_result_state");
        });
        assertThat(BankController.transferReceiptTerminal(StreamChunk.error("error"))).isFalse();
        assertThat(BankController.transferReceiptTerminal(StreamChunk.complete("TRANSFER", "cancelled"))).isFalse();
        assertThat(BankController.transferReceiptTerminal(StreamChunk.complete("TRANSFER", "fallback")
                .withBusinessResult("TRANSFER", "SUCCESS").withOutcome("fallback"))).isFalse();
        assertThat(BankController.transferReceiptTerminal(StreamChunk.complete("WEALTH", "success")
                .withBusinessResult("PURCHASE", "SUCCESS"))).isFalse();
    }

    private static TransferResult result(boolean success, BigDecimal amount, String id, Currency currency) {
        return new TransferResult(success, "CANARY receiver", amount, "CANARY purpose", id, "CANARY message",
                "CANARY summary", currency);
    }

    private static Map<?, ?> operation(SpringTransferReceipt receipt) {
        return (Map<?, ?>) ((List<?>) receipt.businessResult().get("operations")).get(0);
    }

    private static void report(SessionBridge bridge, String attempt, String rootTrace, String status,
            boolean rerouted, SpringTransferReceipt receipt) {
        bridge.reportFrozenTransferSession(BankTurnIdentity.freezeAccepted("session", "accepted-turn", TRACE, rootTrace),
                "CANARY account", "CANARY receiver", "TRANSFER", "path", 0.0, 1L, 0, status, rerouted,
                "CANARY user", attempt, receipt);
    }
}
