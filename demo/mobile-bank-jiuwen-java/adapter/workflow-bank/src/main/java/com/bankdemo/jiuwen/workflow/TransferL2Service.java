package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowExecutionState;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** L2 transfer only: L0/L1 supply the selected route and the original request identity. */
final class TransferL2Service {
    enum Decision { INPUT, AMOUNT_SUBMISSION, CONFIRM, CANCEL }
    enum Status { ASK_RECIPIENT, ASK_AMOUNT, ASK_CONFIRM, COMPLETED, CANCELLED, ALREADY_COMPLETED, NO_PENDING, OUTCOME_UNKNOWN }

    record Reply(Status status, String text, List<Map<String, Object>> cards) {
        Reply(Status status, String text) { this(status, text, List.of()); }
        Reply { cards = List.copyOf(cards); }
    }

    private static final String AMOUNT_PREFIX = "转账金额：向";
    private static final String LEGACY_AMOUNT_PREFIX = "确认向";
    private static final String CONFIRM_PREFIX = "确认转账：";
    private static final String CANCEL_PREFIX = "取消转账：";
    private static final String RECIPIENT = "[\\p{L}\\p{N}·._ -]{1,80}";
    private static final Pattern SAFE_RECIPIENT = Pattern.compile(RECIPIENT);
    private static final Pattern SUBMISSION = Pattern.compile(
            "(?:" + AMOUNT_PREFIX + "|" + LEGACY_AMOUNT_PREFIX + ")"
                    + "(" + RECIPIENT + ")转账\\s*CNY\\s*([0-9]+(?:\\.[0-9]{1,2})?)\\s*元");

    private record Submission(String recipient, String amount) { }
    private static final class Pending {
        String recipient;
        String amount;
        Status status;
    }

    private final WorkflowAgentHost host;
    private final WorkflowBankPipeline pipeline;
    private final WorkflowPlanCompiler compiler;
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> submitted = new HashSet<>();
    private final Set<String> completed = new HashSet<>();
    private final Map<String, Status> lastOutcome = new HashMap<>();

    TransferL2Service(WorkflowAgentHost host, WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler) {
        this.host = java.util.Objects.requireNonNull(host);
        this.pipeline = java.util.Objects.requireNonNull(pipeline);
        this.compiler = host.observeL2Tools(java.util.Objects.requireNonNull(compiler));
    }

    static Decision decision(String original, boolean explicitConfirmation, boolean routedCancellation) {
        String input = original == null ? "" : original.strip();
        if (input.startsWith(AMOUNT_PREFIX) || input.startsWith(LEGACY_AMOUNT_PREFIX)) {
            return Decision.AMOUNT_SUBMISSION;
        }
        if (input.startsWith(CONFIRM_PREFIX)) return Decision.CONFIRM;
        if (input.startsWith(CANCEL_PREFIX) || routedCancellation) return Decision.CANCEL;
        return explicitConfirmation ? Decision.CONFIRM : Decision.INPUT;
    }

    synchronized Reply handle(String input, Decision decision, WorkflowRequestContext request) throws Exception {
        L2ExecutionSource.workflowService(request);
        String session = request.sessionId();
        Pending state = pending.get(session);
        if ((decision == Decision.CONFIRM || decision == Decision.CANCEL) && isBoundAction(input)) {
            if (state == null) return previousOutcome(session);
            String prefix = decision == Decision.CANCEL ? CANCEL_PREFIX : CONFIRM_PREFIX;
            if (state.status != Status.ASK_CONFIRM || !actionText(prefix, state).equals(input.strip())) {
                throw new IllegalStateException("TRANSFER_CONFIRMATION_BINDING_MISMATCH");
            }
        }

        return switch (decision) {
            case CANCEL -> {
                if (state != null) {
                    pending.remove(session);
                    lastOutcome.remove(session);
                }
                yield new Reply(Status.CANCELLED, "已取消当前待确认流程，本次取消未调用转账工具。");
            }
            case AMOUNT_SUBMISSION -> submitAmount(input, state, session, request);
            case CONFIRM -> state == null ? previousOutcome(session) : confirm(state, session, request);
            case INPUT -> understandInput(input, state, session, request);
        };
    }

    private Reply understandInput(String input, Pending state, String session, WorkflowRequestContext request)
            throws Exception {
        String stage = state == null ? "NONE" : state.status.name();
        var understood = host.understandTransfer(input, stage, request);
        if (!"TRANSFER".equals(understood.intent())) throw new IllegalStateException("TRANSFER_L2_INTENT_MISMATCH");
        if (state == null) state = new Pending();
        if (understood.recipient() != null) state.recipient = understood.recipient();
        if (understood.amountPresent()) state.amount = positiveAmount(understood.amount());

        if (state.recipient == null || state.recipient.isBlank()) state.status = Status.ASK_RECIPIENT;
        else if (state.amount == null) state.status = Status.ASK_AMOUNT;
        else state.status = Status.ASK_CONFIRM;

        if (state.status == Status.ASK_CONFIRM) {
            lastOutcome.remove(session);
            pending.put(session, state);
            return preview(state);
        }
        String question = understood.question();
        if (!validQuestion(state.status, question)) throw new IllegalStateException("TRANSFER_MODEL_QUESTION_MISMATCH");
        lastOutcome.remove(session);
        pending.put(session, state);
        return new Reply(state.status, question, state.status == Status.ASK_AMOUNT ? amountCards(state.recipient) : List.of());
    }

    private Reply submitAmount(String input, Pending state, String session, WorkflowRequestContext request)
            throws Exception {
        var submission = submission(input);
        if (submission == null) throw new IllegalStateException("TRANSFER_AMOUNT_SUBMISSION_INVALID");
        if (state == null) return previousOutcome(session);
        if (state.status != Status.ASK_AMOUNT && state.status != Status.ASK_CONFIRM) {
            throw new IllegalStateException("TRANSFER_AMOUNT_SUBMISSION_NOT_READY");
        }
        if (!submission.recipient().equals(state.recipient)) {
            throw new IllegalStateException("TRANSFER_AMOUNT_RECIPIENT_MISMATCH");
        }
        if (state.status == Status.ASK_CONFIRM) {
            if (submission.amount().equals(state.amount)) return preview(state);
            throw new IllegalStateException("TRANSFER_AMOUNT_SUBMISSION_NOT_READY");
        }

        TransferModelUnderstanding.Result understood;
        try {
            understood = host.understandTransfer(input, state.status.name(), request);
        } catch (WorkflowAgentHost.TransferUnderstandingTimeout timeout) {
            // Keep ASK_AMOUNT. The old form is disabled on submit, so supply a fresh one.
            // No draft amount, confirmation or tool call until a new turn passes the same checks.
            return new Reply(Status.ASK_AMOUNT, "金额核对超时，本次未转账。请重新提交金额，或回复“取消”。",
                    amountCards(state.recipient));
        }
        if (!"TRANSFER".equals(understood.intent()) || !submission.recipient().equals(understood.recipient())
                || !understood.amountPresent() || !submission.amount().equals(positiveAmount(understood.amount()))) {
            throw new IllegalStateException("TRANSFER_AMOUNT_MODEL_MISMATCH");
        }
        state.amount = submission.amount();
        state.status = Status.ASK_CONFIRM;
        return preview(state);
    }

    private Reply previousOutcome(String session) {
        Status previous = lastOutcome.get(session);
        if (previous == Status.COMPLETED) {
            return new Reply(Status.ALREADY_COMPLETED, "该笔模拟转账已完成，未重复调用转账工具。");
        }
        if (previous == Status.OUTCOME_UNKNOWN) {
            return new Reply(Status.OUTCOME_UNKNOWN, "上次模拟转账结果未确定，未再次调用转账工具。");
        }
        return new Reply(Status.NO_PENDING, "无可确认的新模拟转账。");
    }

    private Reply confirm(Pending state, String session, WorkflowRequestContext request) throws Exception {
        if (state.status != Status.ASK_CONFIRM) throw new IllegalStateException("TRANSFER_CONFIRMATION_NOT_READY");
        String key = session + "|" + state.recipient + "|" + state.amount;
        if (!submitted.add(key)) {
            pending.remove(session);
            return completed.contains(key)
                    ? new Reply(Status.ALREADY_COMPLETED, "该笔模拟转账已完成，本次未重复调用转账工具。")
                    : new Reply(Status.OUTCOME_UNKNOWN, "该笔模拟转账结果未确定，未再次调用转账工具。");
        }

        pending.remove(session);
        lastOutcome.put(session, Status.OUTCOME_UNKNOWN);
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.TRANSFER),
                Map.of("recipient", state.recipient, "amount", state.amount), request);
        if (result.output() == null || result.output().getState() != WorkflowExecutionState.COMPLETED) {
            throw new IllegalStateException("TRANSFER_WORKFLOW_NOT_COMPLETED");
        }
        completed.add(key);
        lastOutcome.put(session, Status.COMPLETED);
        return new Reply(Status.COMPLETED, WorkflowBankChatController.render(result));
    }

    private static boolean isBoundAction(String input) {
        if (input == null) return false;
        String text = input.strip();
        return text.startsWith(CONFIRM_PREFIX) || text.startsWith(CANCEL_PREFIX);
    }

    private static String actionText(String prefix, Pending state) {
        return prefix + "向" + state.recipient + "转账 CNY " + state.amount + " 元";
    }

    private static Reply preview(Pending state) {
        String question = "请确认本次模拟转账：\n收款人：" + state.recipient
                + "\n转账金额：CNY " + state.amount + "\n请回复“确认”或“取消”。";
        var fields = List.of(Map.of("label", "收款人", "value", state.recipient),
                Map.of("label", "转账金额", "value", "CNY " + state.amount));
        var actions = List.of(
                Map.of("label", "确认转账", "send", actionText(CONFIRM_PREFIX, state), "style", "primary"),
                Map.of("label", "取消转账", "send", actionText(CANCEL_PREFIX, state), "style", "secondary"));
        var card = Map.<String, Object>of("kind", "spec", "title", "确认转账",
                "subtitle", "请核对收款人和转账金额，再确认或取消此笔转账。",
                "fields", fields, "actions", actions, "source", "server", "absorbsQuestion", true);
        return new Reply(Status.ASK_CONFIRM, question, List.of(card));
    }

    static boolean isAmountForm(String input) {
        return submission(input) != null;
    }

    private static Submission submission(String input) {
        if (input == null || input.length() > 2000) return null;
        var match = SUBMISSION.matcher(input.strip());
        if (!match.matches()) return null;
        String amount = positiveAmount(match.group(2));
        return amount == null ? null : new Submission(match.group(1).strip(), amount);
    }

    private static String positiveAmount(String text) {
        if (text == null) return null;
        try {
            var amount = new BigDecimal(text).stripTrailingZeros();
            return amount.signum() > 0 ? amount.toPlainString() : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static List<Map<String, Object>> amountCards(String recipient) {
        if (!SAFE_RECIPIENT.matcher(recipient).matches()) return List.of();
        var options = List.of("500", "1000", "5000", "10000").stream()
                .map(value -> Map.<String, Object>of("label", "¥" + value, "value", value)).toList();
        var field = Map.<String, Object>of("key", "amount", "placeholder", "请输入转账金额",
                "numeric", true, "unit", "元", "quickOptions", options);
        return List.of(Map.of("kind", "form", "title", "填写转账金额",
                "subtitle", "收款人：" + recipient + "。填写后核对转账信息。",
                "formFields", List.of(field), "submitTemplate", AMOUNT_PREFIX + recipient + "转账 CNY {amount} 元",
                "submitLabel", "下一步", "absorbsQuestion", false, "source", "server"));
    }

    private static boolean validQuestion(Status state, String question) {
        if (question == null || question.isBlank()) return false;
        String q = question.toLowerCase(java.util.Locale.ROOT);
        boolean amount = q.matches("(?s).*(转多少|转账金额|转出金额|how much would you like to transfer|transfer amount).*");
        boolean recipient = q.matches("(?s).*(请问您要转给谁|请提供.*(?:收款人|收款方)|(?:收款人|收款方).*(?:是谁|姓名)|转给谁|who would you like to transfer to).*");
        boolean mentionsAmount = q.contains("金额") || q.contains("多少") || q.contains("amount") || q.contains("how much");
        boolean mentionsRecipient = q.contains("收款人") || q.contains("收款方") || q.contains("给谁")
                || q.contains("recipient") || q.contains("whom") || q.contains("who");
        return state == Status.ASK_RECIPIENT ? recipient && !mentionsAmount : amount && !mentionsRecipient;
    }
}
