package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.AgentTerminationReason;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Real ReAct orchestration. Only two read-only Workflow tools are registered; no keyword fallback. */
final class WorkflowAgentHost {
    static final Set<String> TOOLS = Set.of("run_balance_workflow", "run_wealth_workflow");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final WorkflowBankPipeline pipeline;
    private final WorkflowPlanCompiler compiler;
    private final Supplier<Model> models;
    private final ObservedGraphTracer tracer;

    record Result(String summary, List<WorkflowBankHandler.Result> runs) {
        Result { runs = List.copyOf(runs); }
    }

    static final class Failure extends RuntimeException {
        Failure(String code) { super(code); }
    }

    WorkflowAgentHost(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler, Supplier<Model> models) {
        this(pipeline, compiler, models, null);
    }

    WorkflowAgentHost(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler, Supplier<Model> models, ObservedGraphTracer tracer) {
        this.pipeline = Objects.requireNonNull(pipeline);
        this.compiler = Objects.requireNonNull(compiler);
        this.models = Objects.requireNonNull(models);
        this.tracer = tracer;
    }

    static WorkflowAgentHost configured(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler,
            String apiBase, String apiKey, String modelName, ObservedGraphTracer tracer) {
        validateConfiguration(apiBase, apiKey, modelName);
        if (tracer != null) tracer.agentTelemetry();
        try {
            Model model = new Model(ModelClientConfig.builder().clientProvider("openai").apiBase(apiBase)
                    .apiKey(apiKey).timeout(30.0).build(), ModelRequestConfig.builder().modelName(modelName).build());
            return new WorkflowAgentHost(pipeline, compiler, () -> model, tracer);
        } catch (RuntimeException invalid) { throw new Failure("MODEL_CONFIGURATION_INVALID"); }
    }

    static void validateConfiguration(String apiBase, String apiKey, String modelName) {
        if (apiBase == null || apiBase.isBlank() || apiKey == null || apiKey.isBlank()
                || modelName == null || modelName.isBlank()) throw new Failure("MODEL_CONFIGURATION_REQUIRED");
        java.net.URI endpoint;
        try { endpoint = java.net.URI.create(apiBase); }
        catch (IllegalArgumentException invalid) { throw new Failure("MODEL_CONFIGURATION_INVALID"); }
        if (!("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())) || endpoint.getHost() == null
                || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getFragment() != null) {
            throw new Failure("MODEL_CONFIGURATION_INVALID");
        }
    }

    Result execute(String query, WorkflowRequestContext request) {
        var agent = new ReActAgent(AgentCard.builder().id("workflow-host-" + UUID.randomUUID())
                .name("readonly-workflow-bank").description("Read-only DEMO Workflow host").build());
        agent.configure(ReActAgentConfig.builder().maxIterations(4).promptTemplate(List.of(Map.of("role", "system", "content",
                "你是只读银行演示助手。余额必须调用run_balance_workflow；理财必须调用run_wealth_workflow。"
                + "一次输入有两项需求时真实调用两个工具。默认账户为当前账户，默认低风险为R2。"
                + "仅允许余额与理财推荐，不执行转账或购买，不编造余额、产品或收益。不要把已完成的工具重复调用。"))).build());
        List<WorkflowBankHandler.Result> executed = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> failure = new AtomicReference<>();
        agent.registerCallback(AgentCallbackEvent.AFTER_MODEL_CALL, context -> {
            if (!(context.getInputs() instanceof ModelCallInputs inputs) || !(inputs.getResponse() instanceof AssistantMessage message)) return;
            if (Set.of("content_filter", "refusal").contains(String.valueOf(message.getFinishReason()))) failure.compareAndSet(null, "MODEL_REFUSED");
            if (message.getToolCalls() != null) {
                for (ToolCall call : message.getToolCalls()) {
                    if (call == null || call.getName() == null || !TOOLS.contains(call.getName())) failure.compareAndSet(null, "READ_ONLY_TOOL_NOT_REGISTERED");
                    else if (!validArguments(call)) failure.compareAndSet(null, "WORKFLOW_TOOL_ARGUMENTS_INVALID");
                }
            }
            if (failure.get() != null) context.requestForceFinish(Map.of("output", failure.get()));
        }, 0);
        agent.registerCallback(AgentCallbackEvent.AFTER_INVOKE, context -> {
            if (context.getTerminationReason() == AgentTerminationReason.MAX_ITERATIONS) failure.compareAndSet(null, "MODEL_ITERATION_LIMIT");
        }, 0);
        try {
            agent.setLlm(models.get());
            for (String name : TOOLS) {
                boolean balance = name.equals("run_balance_workflow");
                Map<String,Object> properties = balance ? Map.of("account", Map.of("type", "string"))
                        : Map.of("query", Map.of("type", "string"), "risk", Map.of("type", "string"));
                ToolCard card = ToolCard.builder().id(name).name(name).description(balance ? "执行真实只读余额Workflow" : "执行真实只读理财Workflow，默认风险R2")
                        .inputParams(Map.of("type", "object", "properties", properties, "required", balance ? List.of() : List.of("query"), "additionalProperties", false)).build();
                var tool = new LocalFunction(card, arguments -> {
                    try {
                        var observation = Context.current();
                        var active = Span.fromContext(observation).getSpanContext();
                        var root = Span.fromContext(request.observationContext()).getSpanContext();
                        var call = active.isValid() && root.isValid() && active.getTraceId().equals(root.getTraceId())
                                ? new WorkflowRequestContext(request.systemKey(), request.producer(), request.sessionId(), request.inputTurnId(), observation) : request;
                        var result = pipeline.handle(compiler, BankWorkflowPlans.require(balance ? BankWorkflowPlans.BALANCE : BankWorkflowPlans.WEALTH), arguments, call);
                        if (result.output() == null || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
                            throw new Failure("WORKFLOW_EXECUTION_FAILED");
                        }
                        executed.add(result);
                        return Map.of("graph_id", result.planId(), "run_id", result.runId(), "scope", "DEMO", "summary", WorkflowBankChatController.render(result));
                    } catch (Exception error) {
                        failure.compareAndSet(null, "WORKFLOW_EXECUTION_FAILED");
                        throw new Failure("WORKFLOW_EXECUTION_FAILED");
                    }
                });
                agent.getAbilityManager().add(card);
                agent.getAbilityManager().registerSessionTool(request.sessionId(), tool);
            }
            var telemetry = tracer == null ? null : tracer.agentTelemetry();
            var session = AgentSessionApi.create(request.sessionId(), Map.of(
                    com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelRailBinding.REQUEST_ID_ENV, request.inputTurnId()), agent.getCard());
            try (var binding = telemetry == null ? null : telemetry.bind(agent, session, request);
                 var current = request.observationContext().makeCurrent()) {
                agent.invoke(Map.of("query", query), session);
            }
        } catch (Exception unavailable) {
            throw new Failure(failure.get() == null ? "MODEL_UNAVAILABLE" : failure.get());
        } finally {
            agent.getAbilityManager().unregisterSessionTool(request.sessionId());
            agent.getAgentCallbackManager().clear(null);
        }
        if (failure.get() != null) throw new Failure(failure.get());
        if (executed.isEmpty()) throw new Failure("MODEL_NO_WORKFLOW_CALL");
        // Model prose is not a source of business truth. Replay and UI receive actual Workflow results.
        return new Result(executed.stream().map(WorkflowBankChatController::render).collect(java.util.stream.Collectors.joining("\n")), executed);
    }

    private static boolean validArguments(ToolCall call) {
        try {
            var arguments = JSON.readTree(call.getArguments());
            if (arguments == null || !arguments.isObject()) return false;
            Set<String> allowed = call.getName().equals("run_balance_workflow") ? Set.of("account") : Set.of("query", "risk");
            var names = arguments.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!allowed.contains(name) || !arguments.path(name).isTextual() || arguments.path(name).asText().length() > 4096) return false;
            }
            return call.getName().equals("run_balance_workflow") || !arguments.path("query").asText().isBlank();
        } catch (Exception invalid) { return false; }
    }
}
