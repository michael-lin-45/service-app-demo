package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowExecutionState;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** L2 wealth filtering; the caller owns L0/L1 routing and request identity. */
final class WealthFilterL2Service {
    enum Decision { INPUT, FOLLOW, CANCEL }
    enum Status { ASK_CLARIFY, COMPLETED, CANCELLED }
    record Reply(Status status, String text, java.util.List<Map<String,Object>> cards) {
        Reply(Status status, String text) { this(status,text,java.util.List.of()); }
        Reply { cards=java.util.List.copyOf(cards); }
    }
    private final WorkflowAgentHost host;
    private final WorkflowBankPipeline pipeline;
    private final WorkflowPlanCompiler compiler;
    private final Map<String,String> pendingQueries = new HashMap<>();
    WealthFilterL2Service(WorkflowAgentHost host, WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler) {
        this.host=java.util.Objects.requireNonNull(host); this.pipeline=java.util.Objects.requireNonNull(pipeline); this.compiler=host.observeL2Tools(java.util.Objects.requireNonNull(compiler));
    }
    synchronized Reply handle(String rewrittenInput, Decision decision, WorkflowRequestContext request) throws Exception {
        L2ExecutionSource.workflowService(request);
        String sid=request.sessionId();
        if (decision==Decision.CANCEL) { pendingQueries.remove(sid); return new Reply(Status.CANCELLED,"已取消本次理财筛选。"); }
        if (decision!=Decision.INPUT && decision!=Decision.FOLLOW) throw new IllegalArgumentException("WEALTH_DECISION_INVALID");
        // Only a reply to our own pending question can fill a server-issued type slot.
        // New questions and free-form follow-ups still require real model extraction.
        String previous=decision==Decision.FOLLOW ? pendingQueries.get(sid) : null;
        if (decision==Decision.INPUT) pendingQueries.remove(sid);
        String direct=previous==null ? null : directType(rewrittenInput);
        var extracted=direct==null ? host.understandWealth(rewrittenInput,request)
                : new WealthModelUnderstanding.Result(null,direct,null,null);
        if (!extracted.hasFilter()) {
            if (extracted.question()==null || extracted.question().isBlank()) throw new IllegalStateException("WEALTH_MODEL_QUESTION_MISSING");
            if (previous==null) pendingQueries.put(sid,rewrittenInput);
            return new Reply(Status.ASK_CLARIFY,extracted.question(),productTypeCards());
        }
        String query=previous==null ? rewrittenInput : previous;
        Map<String,Object> filters=Map.of("query",query,
                "risk",extracted.risk()==null ? "稳健" : extracted.risk(),
                "productType",extracted.productType()==null ? "全部" : extracted.productType(),
                "focusArea",extracted.focusArea()==null ? "全部" : extracted.focusArea());
        var result=pipeline.handle(compiler,BankWorkflowPlans.require(BankWorkflowPlans.WEALTH),filters,request);
        if (result.output()==null || result.output().getState()!=WorkflowExecutionState.COMPLETED)
            throw new IllegalStateException("WEALTH_WORKFLOW_NOT_COMPLETED");
        pendingQueries.remove(sid);
        return new Reply(Status.COMPLETED,WorkflowBankChatController.render(result),
                WorkflowReadonlyCards.filterCards(result.output().getResult()));
    }
    private static String directType(String input) {
        String value=input==null ? "" : input.strip();
        if (com.mobilebank.contract.WealthFilterProductTypes.VALUES.contains(value)) return value;
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "wealth" -> "理财"; case "fund", "funds" -> "基金"; case "stock", "stocks" -> "股票";
            case "insurance" -> "保险"; case "gold" -> "黄金"; default -> null;
        };
    }

    static java.util.List<Map<String,Object>> productTypeCards() {
        var values=com.mobilebank.contract.WealthFilterProductTypes.VALUES;
        var options=java.util.stream.IntStream.range(0,values.size()).mapToObj(i ->
                Map.<String,Object>of("index",i+1,"label",values.get(i),"value",values.get(i))).toList();
        return java.util.List.of(Map.of("kind","option","title","选择产品类型","subtitle","选一个即可继续",
                "options",options,"source","server","absorbsQuestion",false));
    }
}
