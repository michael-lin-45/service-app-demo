package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowExecutionState;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** L2 transfer only: L0/L1 supply the selected route and the original request identity. */
final class TransferL2Service {
    enum Decision { INPUT, CONFIRM, CONFIRM_INPUT, CANCEL }
    enum Status { ASK_RECIPIENT, ASK_AMOUNT, ASK_CONFIRM, COMPLETED, CANCELLED, ALREADY_COMPLETED, NO_PENDING, OUTCOME_UNKNOWN }
    record Reply(Status status, String text, java.util.List<Map<String,Object>> cards) {
        Reply(Status status,String text) { this(status,text,java.util.List.of()); }
        Reply { cards=java.util.List.copyOf(cards); }
    }
    private static final java.util.regex.Pattern SAFE_RECIPIENT=java.util.regex.Pattern.compile("[\\p{L}\\p{N}·._ -]{1,80}");
    private static final java.util.regex.Pattern SUBMISSION=java.util.regex.Pattern.compile(
            "^确认向([\\p{L}\\p{N}·._ -]{1,80})转账\\s*CNY\\s*([0-9]+(?:\\.[0-9]{1,2})?)\\s*元$");
    private record Submission(String recipient,String amount) { }
    private static final class Pending { String recipient; String amount; Status status; }
    private final WorkflowAgentHost host;
    private final WorkflowBankPipeline pipeline;
    private final WorkflowPlanCompiler compiler;
    private final Map<String,Pending> pending = new HashMap<>();
    private final Set<String> submitted = new HashSet<>();
    private final Set<String> completed = new HashSet<>();
    private final Map<String,Status> lastOutcome = new HashMap<>();
    TransferL2Service(WorkflowAgentHost host, WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler) {
        this.host=java.util.Objects.requireNonNull(host); this.pipeline=java.util.Objects.requireNonNull(pipeline); this.compiler=host.observeL2Tools(java.util.Objects.requireNonNull(compiler));
    }
    synchronized Reply handle(String input, Decision decision, WorkflowRequestContext request) throws Exception {
        L2ExecutionSource.workflowService(request);
        String session=request.sessionId();
        Pending state=pending.get(session);
        if (decision == Decision.CANCEL) {
            if (state != null) { pending.remove(session); lastOutcome.remove(session); }
            return new Reply(Status.CANCELLED,"已取消当前待确认流程，本次取消未调用转账工具。");
        }
        if (decision == Decision.CONFIRM_INPUT) {
            var submission=submission(input);
            if (submission==null) throw new IllegalStateException("TRANSFER_EXPLICIT_SUBMISSION_INVALID");
            if (state==null) return confirm(null,session,request);
            if (state.status!=Status.ASK_AMOUNT) throw new IllegalStateException("TRANSFER_EXPLICIT_SUBMISSION_NOT_READY");
            if (!submission.recipient().equals(state.recipient)) throw new IllegalStateException("TRANSFER_CONFIRMATION_RECIPIENT_MISMATCH");
            var understood=host.understandTransfer(input,state.status.name(),request);
            if (!"TRANSFER".equals(understood.intent()) || !submission.recipient().equals(understood.recipient())
                    || !understood.amountPresent() || understood.amount()==null
                    || new BigDecimal(submission.amount()).compareTo(new BigDecimal(understood.amount()))!=0)
                throw new IllegalStateException("TRANSFER_CONFIRMATION_MODEL_MISMATCH");
            state.amount=submission.amount(); state.status=Status.ASK_CONFIRM;
            pending.put(session,state);
            return confirm(state,session,request);
        }
        if (decision == Decision.CONFIRM) {
            return confirm(state,session,request);
        }
        if (decision != Decision.INPUT) throw new IllegalArgumentException("TRANSFER_DECISION_INVALID");
        String stage=state==null ? "NONE" : state.status.name();
        var understood=host.understandTransfer(input,stage,request);
        if (!"TRANSFER".equals(understood.intent())) throw new IllegalStateException("TRANSFER_L2_INTENT_MISMATCH");
        if (state==null) state=new Pending();
        if (understood.recipient()!=null) state.recipient=understood.recipient();
        if (understood.amountPresent()) {
            state.amount=null;
            if (understood.amount()!=null) {
                try { if (new BigDecimal(understood.amount()).signum()>0) state.amount=understood.amount(); }
                catch (NumberFormatException ignored) { }
            }
        }
        if (state.recipient==null || state.recipient.isBlank()) state.status=Status.ASK_RECIPIENT;
        else if (state.amount==null || state.amount.isBlank()) state.status=Status.ASK_AMOUNT;
        else state.status=Status.ASK_CONFIRM;
        if (state.status==Status.ASK_CONFIRM) {
            lastOutcome.remove(session);
            pending.put(session,state);
            return new Reply(state.status,"请确认本次模拟转账：\n收款人："+state.recipient+"\n转账金额：CNY "+state.amount+"\n请回复“确认”或“取消”。");
        }
        String q=understood.question();
        if (!validQuestion(state.status,q)) throw new IllegalStateException("TRANSFER_MODEL_QUESTION_MISMATCH");
        lastOutcome.remove(session);
        pending.put(session,state);
        return new Reply(state.status,q,state.status==Status.ASK_AMOUNT ? amountCards(state.recipient) : java.util.List.of());
    }
    private Reply confirm(Pending state,String session,WorkflowRequestContext request) throws Exception {
            if (state == null) {
                Status previous=lastOutcome.get(session);
                if (previous==Status.COMPLETED) return new Reply(Status.ALREADY_COMPLETED,"该笔模拟转账已完成，未重复调用转账工具。");
                if (previous==Status.OUTCOME_UNKNOWN) return new Reply(Status.OUTCOME_UNKNOWN,"上次模拟转账结果未确定，未再次调用转账工具。");
                return new Reply(Status.NO_PENDING,"无可确认的新模拟转账。");
            }
            if (state.status != Status.ASK_CONFIRM) throw new IllegalStateException("TRANSFER_CONFIRMATION_NOT_READY");
            String key=session+"|"+state.recipient+"|"+state.amount;
            if (!submitted.add(key)) {
                pending.remove(session);
                return completed.contains(key)
                        ? new Reply(Status.ALREADY_COMPLETED,"该笔模拟转账已完成，本次未重复调用转账工具。")
                        : new Reply(Status.OUTCOME_UNKNOWN,"该笔模拟转账结果未确定，未再次调用转账工具。");
            }
            pending.remove(session);
            lastOutcome.put(session,Status.OUTCOME_UNKNOWN);
            var result=pipeline.handle(compiler,BankWorkflowPlans.require(BankWorkflowPlans.TRANSFER),
                    Map.of("recipient",state.recipient,"amount",state.amount),request);
            if (result.output()==null || result.output().getState()!=WorkflowExecutionState.COMPLETED)
                throw new IllegalStateException("TRANSFER_WORKFLOW_NOT_COMPLETED");
            completed.add(key);
            lastOutcome.put(session,Status.COMPLETED);
            return new Reply(Status.COMPLETED,WorkflowBankChatController.render(result));
    }
    static boolean isConfirmedAmountSubmission(String input) { return submission(input)!=null; }
    private static Submission submission(String input) {
        if (input==null || input.length()>2000) return null;
        var match=SUBMISSION.matcher(input.strip());
        if (!match.matches()) return null;
        var amount=new BigDecimal(match.group(2));
        if (amount.signum()<=0) return null;
        return new Submission(match.group(1).strip(),amount.stripTrailingZeros().toPlainString());
    }
    private static java.util.List<Map<String,Object>> amountCards(String recipient) {
        // Unsupported template delimiters keep the existing separate confirmation flow.
        if (!SAFE_RECIPIENT.matcher(recipient).matches()) return java.util.List.of();
        var options=java.util.List.of("500","1000","5000","10000").stream().map(value->Map.<String,Object>of("label","¥"+value,"value",value)).toList();
        var field=Map.<String,Object>of("key","amount","placeholder","请输入转账金额","numeric",true,"unit","元","quickOptions",options);
        return java.util.List.of(Map.of("kind","form","title","填写转账金额","subtitle","收款人："+recipient+"。提交后完成本次模拟转账。",
                "formFields",java.util.List.of(field),"submitTemplate","确认向"+recipient+"转账 CNY {amount} 元",
                "submitLabel","确认转账","absorbsQuestion",false,"source","server"));
    }
    private static boolean validQuestion(Status state,String question) {
        if (question==null || question.isBlank()) return false;
        String q=question.toLowerCase(java.util.Locale.ROOT);
        boolean amount=q.matches("(?s).*(转多少|转账金额|转出金额|how much would you like to transfer|transfer amount).*");
        boolean recipient=q.matches("(?s).*(请问您要转给谁|请提供.*(?:收款人|收款方)|(?:收款人|收款方).*(?:是谁|姓名)|转给谁|who would you like to transfer to).*");
        boolean mentionsAmount=q.contains("金额") || q.contains("多少") || q.contains("amount") || q.contains("how much");
        boolean mentionsRecipient=q.contains("收款人") || q.contains("收款方") || q.contains("给谁") || q.contains("recipient") || q.contains("whom") || q.contains("who");
        return state==Status.ASK_RECIPIENT ? recipient && !mentionsAmount : amount && !mentionsRecipient;
    }
}
