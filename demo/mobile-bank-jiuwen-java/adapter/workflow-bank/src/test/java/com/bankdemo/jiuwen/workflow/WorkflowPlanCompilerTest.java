/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.workflow.WorkflowOutput;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WF-01/WF-06 (Task 2): the same immutable plan compiles the executed Core Workflow and
 * exports the canonical definition; malformed plans and stale snapshots are rejected.
 */
class WorkflowPlanCompilerTest {

    private static final AtomicInteger EXECUTIONS = new AtomicInteger();

    private static com.openjiuwen.core.foundation.tool.Tool balanceTool() {
        ToolCard card = ToolCard.builder().name("query_balance").description("query balance")
                .inputParams(Map.of()).build();
        return new LocalFunction(card, inputs -> {
            EXECUTIONS.incrementAndGet();
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("status", "COMPLETED");
            ok.put("balance", 12800.50);
            ok.put("currency", "CNY");
            return ok;
        });
    }

    private static WorkflowPlan balancePlan() {
        return WorkflowPlan.builder()
                .graphId("bank.balance.readonly.v1")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.toolNode("query-balance", "query_balance"))
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END))
                .edge("start", "query-balance")
                .edge("query-balance", "end")
                .build();
    }

    private static WorkflowRunContext run(String id) {
        return new WorkflowRunContext(id, null, new TestSession());
    }

    @Test
    void samePlanCompilesExecutionAndCanonicalExportWithStableHash() {
        WorkflowPlan plan = balancePlan();

        String hash = WorkflowDefinitionExporter.planHash(plan);
        String again = WorkflowDefinitionExporter.planHash(plan);
        assertThat(again).isEqualTo(hash);

        Map<String, Object> definition = WorkflowDefinitionExporter.canonicalDefinition(plan);
        assertThat(definition.get("graph_id")).isEqualTo("bank.balance.readonly.v1");
        assertThat((List<?>) definition.get("nodes")).hasSize(3);
        assertThat((List<?>) definition.get("edges")).hasSize(2);
        String canonical = new String(WorkflowDefinitionExporter.canonicalBytes(plan),
                java.nio.charset.StandardCharsets.UTF_8);
        // Key order is canonical (sorted), arrays keep plan order.
        assertThat(canonical).contains("\"edges\":[").contains("\"nodes\":[");
        assertThat(canonical.indexOf("\"start\"")).isLessThan(canonical.indexOf("\"query-balance\""));
        // Business structure only: no model, prompt or account fields ever appear.
        assertThat(canonical).doesNotContain("model").doesNotContain("prompt")
                .doesNotContain("account").doesNotContain("apiKey");
    }

    @Test
    void eachRunCompilesAFreshInstanceWithTheSamePlanHashAndReallyExecutesTheTool() {
        WorkflowPlan plan = balancePlan();
        WorkflowPlanCompiler compiler = new WorkflowPlanCompiler(name -> balanceTool());
        String hash = WorkflowDefinitionExporter.planHash(plan);

        var first = compiler.compile(plan, run("run-1"));
        var second = compiler.compile(plan, run("run-2"));
        assertThat(first).isNotSameAs(second);
        assertThat(first.planHash()).isEqualTo(second.planHash()).isEqualTo(hash);

        int before = EXECUTIONS.get();
        WorkflowOutput output = first.execute(Map.of("account", "工资卡"), hash);
        assertThat(EXECUTIONS.get()).isGreaterThan(before);
        assertThat(output).isNotNull();
    }

    @Test
    void malformedPlansAreRejectedBeforeAnyExecution() {
        assertThatThrownBy(() -> WorkflowPlanCompiler.validate(WorkflowPlan.builder()
                .graphId("g").revision(1).version("1")
                .node(WorkflowPlan.node("a", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.node("a", WorkflowPlan.Kind.END))
                .build())).hasMessageContaining("DUPLICATE_NODE");

        assertThatThrownBy(() -> WorkflowPlanCompiler.validate(WorkflowPlan.builder()
                .graphId("g").revision(1).version("1")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END))
                .edge("start", "missing").build())).hasMessageContaining("UNKNOWN_EDGE_TARGET");

        assertThatThrownBy(() -> WorkflowPlanCompiler.validate(WorkflowPlan.builder()
                .graphId("g").revision(1).version("1")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.node("mid", WorkflowPlan.Kind.TOOL))
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END))
                .edge("start", "mid").edge("mid", "start").edge("mid", "end").build()))
                .hasMessageContaining("CYCLE_REJECTED");

        assertThatThrownBy(() -> WorkflowPlanCompiler.validate(WorkflowPlan.builder()
                .graphId("g").revision(1).version("1")
                .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START))
                .node(WorkflowPlan.node("left", WorkflowPlan.Kind.TOOL))
                .node(WorkflowPlan.node("right", WorkflowPlan.Kind.TOOL))
                .node(WorkflowPlan.node("join", WorkflowPlan.Kind.END))
                .edge("start", "left").edge("start", "right")
                .edge("left", "join").edge("right", "join").build()))
                .hasMessageContaining("PARALLEL_JOIN_UNSUPPORTED");

        assertThatThrownBy(() -> WorkflowPlanCompiler.validate(WorkflowPlan.builder()
                .graphId("g").revision(1).version("1")
                .node(WorkflowPlan.node("end", WorkflowPlan.Kind.END)).build()))
                .hasMessageContaining("EXACTLY_ONE_START_REQUIRED");
    }

    @Test
    void staleCompiledSnapshotIsRejected() {
        WorkflowPlan plan = balancePlan();
        WorkflowPlanCompiler compiler = new WorkflowPlanCompiler(name -> balanceTool());
        var compiled = compiler.compile(plan, run("run-3"));
        assertThatThrownBy(() -> compiled.execute(Map.of(), "a-different-plan-hash"))
                .hasMessageContaining("COMPILED_SNAPSHOT_STALE");
    }

    private static final class TestSession extends BaseSession {
        private final Map<String, Object> state = new HashMap<>();
        private final com.openjiuwen.core.session.config.Config config =
                new com.openjiuwen.core.session.config.Config();

        @Override
        public com.openjiuwen.core.session.config.Config config() {
            return config;
        }

        @Override
        public com.openjiuwen.core.session.state.State state() {
            return null;
        }

        @Override
        public Object tracer() {
            return null;
        }

        @Override
        public com.openjiuwen.core.session.stream.StreamWriterManager streamWriterManager() {
            return null;
        }

        @Override
        public com.openjiuwen.core.session.callback.CallbackManager callbackManager() {
            return null;
        }

        @Override
        public String sessionId() {
            return "wf-plan-test";
        }

        @Override
        public Object checkpointer() {
            return null;
        }

        @Override
        public String getSessionId() {
            return "wf-plan-test";
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> value) {
            state.putAll(value);
        }
    }

    @SuppressWarnings("unused")
    private static ToolCall unused() {
        return ToolCall.builder().id("x").name("x").arguments("{}").index(0).build();
    }
}
