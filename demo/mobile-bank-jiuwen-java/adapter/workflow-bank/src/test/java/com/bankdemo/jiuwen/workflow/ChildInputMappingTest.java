package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.foundation.tool.ToolCard;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ChildInputMappingTest {
    @Test void mappedChildQueryActuallyReachesTheRealToolInput() {
        var received = new LinkedHashMap<String,Object>();
        for (String reference : List.of("${query}", "${inputs.query}", "${start.query}")) {
            var child = WorkflowPlan.builder().graphId("child-probe")
                    .node(WorkflowPlan.node("child-start", WorkflowPlan.Kind.START).withInputs(Map.of("query", reference)))
                    .node(WorkflowPlan.toolNode("probe", "probe").withInputs(Map.of("query", "${child-start.query}")))
                    .node(WorkflowPlan.endNode("child-end", Map.of("result", "${probe}")))
                    .edge("child-start", "probe").edge("probe", "child-end").build();
            var parent = WorkflowPlan.builder().graphId("parent-probe")
                    .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START).withInputs(Map.of("query", "${query}")))
                    .node(WorkflowPlan.subWorkflowNode("sub", "child-probe").withInputs(Map.of("query", "${start.query}")))
                    .node(WorkflowPlan.endNode("end", Map.of("result", "${sub}")))
                    .edge("start", "sub").edge("sub", "end").build();
            var compiler = new WorkflowPlanCompiler(name -> new LocalFunction(ToolCard.builder().id("probe").name("probe").build(), args -> {
                received.put(reference, args.get("query"));
                return Map.of("observed", args.get("query") == null ? "missing" : "present");
            }), ignored -> child);
            var compiled = compiler.compileObserved(parent, WorkflowRunScope.minimal("mapping-" + UUID.randomUUID()),
                    new EdgeTransferRegistry(), new ArrayList<>(), new ArrayList<>(), WorkflowBankSessions.newSession());
            compiled.execute(Map.of("query", "fixed-probe-query"), compiled.planHash());
        }
        assertThat(received).containsEntry("${query}", "fixed-probe-query").containsEntry("${inputs.query}", null);
    }
}
