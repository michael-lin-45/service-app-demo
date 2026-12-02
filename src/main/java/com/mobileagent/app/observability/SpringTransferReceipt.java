package com.mobileagent.app.observability;

import com.mobileagent.app.mock.MockBankingService.TransferResult;
import com.mobileagent.app.observability.session.SafeSessionProjection;
import io.opentelemetry.api.trace.Span;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** A private, request-owned observation of an actual confirmed demo transfer call. */
public final class SpringTransferReceipt {
    private static final Pattern TRANSFER_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final String requestAttemptId;
    private final String callId;
    private final BigDecimal amount;
    private final String currency;
    private final String transferId;
    private final Instant returnedAt;

    private SpringTransferReceipt(String requestAttemptId, String callId, BigDecimal amount, String currency,
            String transferId, Instant returnedAt) {
        this.requestAttemptId = requestAttemptId;
        this.callId = callId;
        this.amount = amount;
        this.currency = currency;
        this.transferId = transferId;
        this.returnedAt = returnedAt;
    }

    public boolean belongsTo(String attemptId) {
        return requestAttemptId.equals(attemptId);
    }

    public Map<String, Object> businessResult() {
        return Map.of("schema_version", "1", "scope", "DEMO", "summary", "COMPLETED",
                "operations", List.of(Map.of(
                        "operation_id", operationId(),
                        "tool_call_id", toolCallId(),
                        "attempt", 1,
                        "tool_name", "execute_transfer",
                        "outcome", "COMPLETED",
                        "result_code", "COMPLETED",
                        "code_source", "TOOL_STATUS",
                        "receipt_kind", "DEMO_SIMULATION_RESULT",
                        "result_returned_at_utc", returnedAt.toString(),
                        "receipt", Map.of("amount", amount, "currency", currency, "transferId", transferId))));
    }

    private String operationId() { return "spring-transfer-op:" + callId; }
    private String toolCallId() { return "spring-transfer-call:" + callId; }

    private void recordSourceSpan() {
        Span.current()
                .setAttribute("bank.transfer_receipt.source.operation_id", operationId())
                .setAttribute("bank.transfer_receipt.source.tool_call_id", toolCallId())
                .setAttribute("bank.transfer_receipt.source.attempt_id", requestAttemptId);
    }

    public static final class Capture {
        private final String requestAttemptId;
        private int calls;
        private SpringTransferReceipt receipt;

        public Capture(String requestAttemptId) {
            this.requestAttemptId = Objects.requireNonNull(requestAttemptId);
        }

        /** Only the confirmed execution node calls this, directly around its BankingPort invocation. */
        public TransferResult observe(Supplier<TransferResult> execute) {
            String callId = startExecution();
            TransferResult result = execute.get();
            if (callId != null) {
                var observed = fromExecution(requestAttemptId, callId, result, Instant.now());
                if (remember(observed)) observed.recordSourceSpan();
            }
            return result;
        }

        private synchronized String startExecution() {
            calls++;
            receipt = null;
            return calls == 1 ? UUID.randomUUID().toString() : null;
        }

        private synchronized boolean remember(SpringTransferReceipt observed) {
            if (calls != 1 || observed == null) return false;
            receipt = observed;
            return true;
        }

        public synchronized SpringTransferReceipt forTerminal(String attemptId) {
            return receipt != null && receipt.belongsTo(attemptId) ? receipt : null;
        }
    }

    private static SpringTransferReceipt fromExecution(String attemptId, String callId, TransferResult result,
            Instant returnedAt) {
        if (result == null || !result.success()
                || result.currency() == null || !"CNY".equals(result.currency().getCurrencyCode())
                || result.amount() == null || result.amount().signum() <= 0
                || !Double.isFinite(result.amount().doubleValue())
                || result.txnId() == null || !TRANSFER_ID.matcher(result.txnId()).matches()
                || !result.txnId().equals(SafeSessionProjection.sanitize(result.txnId()))) {
            return null;
        }
        return new SpringTransferReceipt(attemptId, callId, result.amount(), result.currency().getCurrencyCode(),
                result.txnId(), returnedAt);
    }
}
