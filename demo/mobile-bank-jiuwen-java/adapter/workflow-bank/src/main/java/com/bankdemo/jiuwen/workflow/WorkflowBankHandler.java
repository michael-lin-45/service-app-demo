/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Server-side execution entry of the read-only bank Workflow mode (Task 3).
 *
 * <p>Each accepted request compiles a fresh instance from the frozen registry plan and
 * runs it with a server-generated run id. Unsupported intents are refused explicitly -
 * they never fall back to DeepAgent or to another mode.</p>
 */
public final class WorkflowBankHandler {

    /** Result of one handled request. */
    public record Result(String planId, String planHash, String runId, WorkflowOutput output) { }

    /** Coordinates for one archive span, built before execution starts. */
    public record ResultBlueprint(String graphId, String runId, String canonicalDefinition,
                                  String sampleOrigin) { }

    private final WorkflowPlanCompiler compiler;
    private final Supplier<Object> sessionSupplier;

    public WorkflowBankHandler(WorkflowPlanCompiler compiler, Supplier<Object> sessionSupplier) {
        this.compiler = Objects.requireNonNull(compiler, "compiler");
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier");
    }

    /** Executes one registered plan for this request. */
    public Result handle(String planId, Map<String, Object> businessInput) {
        WorkflowPlan plan = BankWorkflowPlans.require(planId);
        String runId = "wfrun-" + UUID.randomUUID();
        WorkflowRunContext runContext = new WorkflowRunContext(runId, null, sessionSupplier.get());
        WorkflowPlanCompiler.CompiledBankWorkflow compiled = compiler.compile(plan, runContext);
        WorkflowOutput output = compiled.execute(businessInput, compiled.planHash());
        return new Result(planId, compiled.planHash(), runId, output);
    }
}
