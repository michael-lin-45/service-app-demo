package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.*;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSession;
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

/** Real ReAct orchestration. Only the four demo Workflow tools are registered; no keyword fallback. */
final class WorkflowAgentHost {
    static final Set<String> TOOLS = Set.of("run_balance_workflow", "run_wealth_workflow",
            "run_product_workflow", "run_transfer_workflow");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final WorkflowBankPipeline pipeline;
    private final WorkflowPlanCompiler compiler;
    private final Supplier<Model> models;
    private final ObservedGraphTracer tracer;
    private final WorkflowToolBodyLedger toolBodies;
    private final WorkflowAgentMetrics metrics;

    WorkflowToolBodyLedger toolBodyLedger() { return toolBodies; }
    WorkflowPlanCompiler observeL2Tools(WorkflowPlanCompiler original) {
        return metrics == null ? original : original.withObservedTools(metrics.workflowTools());
    }

    private static final WorkflowPlan UNDERSTAND_PLAN = WorkflowPlan.builder()
            .graphId("bank.request.understand.v1")
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("message", "${message}", "stage", "${stage}")))
            .node(WorkflowPlan.toolNode("understand", "understand_bank_request")
                    .withInputs(Map.of("message", "${start.message}", "stage", "${start.stage}")))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${understand}")))
            .edge("start", "understand").edge("understand", "end").build();

    private static final WorkflowPlan WEALTH_UNDERSTAND_PLAN = WorkflowPlan.builder()
            .graphId("bank.wealth.filter.understand.v1")
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START).withInputs(Map.of("message", "${message}")))
            .node(WorkflowPlan.toolNode("understand", "understand_wealth_filter").withInputs(Map.of("message", "${start.message}")))
            .node(WorkflowPlan.endNode("end", Map.of("result", "${understand}")))
            .edge("start", "understand").edge("understand", "end").build();

    WealthModelUnderstanding.Result understandWealth(String message, WorkflowRequestContext request) throws Exception {
        var understanding = new WealthModelUnderstanding(models, tracer, request);
        var metricRequest = com.bankdemo.jiuwen.result.meter.TrustedExecution.currentP05Request();
        var card = ToolCard.builder().id("understand_wealth_filter").name("understand_wealth_filter")
                .description("Extract wealth-filter preferences with the real model")
                .inputParams(Map.of("type", "object", "properties", Map.of("message", Map.of("type", "string")),
                        "required", List.of("message"))).build();
        var tool = new LocalFunction(card, args -> {
            try {
                WealthModelUnderstanding.Result result;
                try (var metricBinding = metricRequest == null ? null : com.bankdemo.jiuwen.result.meter.TrustedExecution.bindP05Request(metricRequest)) {
                    result = understanding.understand(String.valueOf(args.get("message")));
                }
                return Map.of("risk", result.risk() == null ? "" : result.risk(),
                        "productType", result.productType() == null ? "" : result.productType(),
                        "focusArea", result.focusArea() == null ? "" : result.focusArea(),
                        "question", result.question() == null ? "" : result.question());
            } catch (Exception failure) { throw new Failure("WEALTH_UNDERSTANDING_FAILED"); }
        });
        var run = pipeline.handle(new WorkflowPlanCompiler(name -> tool), WEALTH_UNDERSTAND_PLAN,
                Map.of("message", message), request);
        if (run.output() == null || run.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED)
            throw new Failure("WEALTH_UNDERSTANDING_FAILED");
        if (!(run.output().getResult() instanceof Map<?,?> output) || !(output.get("result") instanceof Map<?,?> result))
            throw new Failure("WEALTH_UNDERSTANDING_RESULT_INVALID");
        if (result.get("data") instanceof Map<?,?> envelope) result = envelope;
        return new WealthModelUnderstanding.Result(emptyToNull(result.get("risk")), emptyToNull(result.get("productType")),
                emptyToNull(result.get("focusArea")), emptyToNull(result.get("question")));
    }

    private static String emptyToNull(Object value) {
        if (!(value instanceof String text)) throw new Failure("UNDERSTANDING_RESULT_INVALID");
        return text.isBlank() ? null : text;
    }

    TransferModelUnderstanding.Result understandTransfer(String message, String stage,
            WorkflowRequestContext request) throws Exception {
        var understanding = new TransferModelUnderstanding(models, tracer, request);
        // Core serializes tool exceptions. Retain only the timeout classification for this invocation.
        var timeout = new java.util.concurrent.atomic.AtomicBoolean();
        var metricRequest = com.bankdemo.jiuwen.result.meter.TrustedExecution.currentP05Request();
        var card = ToolCard.builder().id("understand_bank_request").name("understand_bank_request")
                .description("Use a real model to understand bank intent and transfer parameters")
                .inputParams(Map.of("type", "object", "properties", Map.of(
                        "message", Map.of("type", "string"), "stage", Map.of("type", "string")),
                        "required", List.of("message", "stage"))).build();
        var tool = new LocalFunction(card, args -> {
            try {
                TransferModelUnderstanding.Result result;
                try (var metricBinding = metricRequest == null ? null : com.bankdemo.jiuwen.result.meter.TrustedExecution.bindP05Request(metricRequest)) {
                    result = understanding.understand(String.valueOf(args.get("message")), String.valueOf(args.get("stage")));
                }
                Map<String,Object> out = new LinkedHashMap<>();
                out.put("intent", result.intent());
                out.put("recipient", result.recipient() == null ? "" : result.recipient());
                out.put("amount", result.amount() == null ? "" : result.amount());
                out.put("amountPresent", result.amountPresent());
                out.put("question", result.question() == null ? "" : result.question());
                return out;
            } catch (Exception failure) {
                if (TransferModelUnderstanding.isTimeout(failure)) timeout.set(true);
                throw new Failure("TRANSFER_UNDERSTANDING_FAILED");
            }
        });
        var graph = new WorkflowPlanCompiler(name -> tool);
        WorkflowBankHandler.Result run;
        try {
            run = pipeline.handle(graph, UNDERSTAND_PLAN,
                    Map.of("message", message, "stage", stage == null ? "NONE" : stage), request);
        } catch (Exception failure) {
            if (timeout.get()) throw new TransferUnderstandingTimeout(failure);
            throw failure;
        }
        if (timeout.get()) throw new TransferUnderstandingTimeout(null);
        if (run.output() == null || run.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED)
            throw new Failure("TRANSFER_UNDERSTANDING_FAILED");
        Object value = run.output().getResult();
        if (!(value instanceof Map<?,?> output) || !(output.get("result") instanceof Map<?,?> result))
            throw new Failure("TRANSFER_UNDERSTANDING_RESULT_INVALID");
        if (result.get("data") instanceof Map<?,?> envelope) result = envelope;
        String intent = String.valueOf(result.get("intent"));
        if (!Set.of("TRANSFER", "OTHER").contains(intent)) throw new Failure("TRANSFER_UNDERSTANDING_RESULT_INVALID");
        String recipient = String.valueOf(result.get("recipient"));
        String amount = String.valueOf(result.get("amount"));
        String question = String.valueOf(result.get("question"));
        return new TransferModelUnderstanding.Result(intent, recipient.isBlank() ? null : recipient,
                amount.isBlank() ? null : amount, Boolean.TRUE.equals(result.get("amountPresent")),
                question.isBlank() ? null : question);
    }

    record Result(String summary, List<WorkflowBankHandler.Result> runs) {
        Result { runs = List.copyOf(runs); }
    }

    static final class TransferUnderstandingTimeout extends RuntimeException {
        TransferUnderstandingTimeout(Throwable cause) { super("TRANSFER_UNDERSTANDING_TIMEOUT", cause); }
    }

    static final class Failure extends RuntimeException {
        Failure(String code) { super(code); }
    }

    WorkflowAgentHost(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler, Supplier<Model> models) {
        this(pipeline, compiler, models, null);
    }

    WorkflowAgentHost(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler, Supplier<Model> models, ObservedGraphTracer tracer) {
        this(pipeline,compiler,models,tracer,null);
    }
    WorkflowAgentHost(WorkflowBankPipeline pipeline,WorkflowPlanCompiler compiler,Supplier<Model> models,ObservedGraphTracer tracer,WorkflowAgentMetrics metrics) {
        this.pipeline = Objects.requireNonNull(pipeline);
        this.compiler = Objects.requireNonNull(compiler);
        this.models = Objects.requireNonNull(models);
        this.tracer = tracer;
        this.metrics=metrics;
        this.toolBodies=new WorkflowToolBodyLedger(2048,metrics==null?null:metrics::toolBody);
    }

    static WorkflowAgentHost configured(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler,
            String apiBase, String apiKey, String modelName, ObservedGraphTracer tracer) {
        return configured(pipeline, compiler, apiBase, apiKey, modelName, tracer,
                java.util.function.UnaryOperator.identity());
    }

    static WorkflowAgentHost configured(WorkflowBankPipeline pipeline, WorkflowPlanCompiler compiler,
            String apiBase, String apiKey, String modelName, ObservedGraphTracer tracer,
            java.util.function.UnaryOperator<Model> observation) {
        return configured(pipeline,compiler,apiBase,apiKey,modelName,tracer,observation,null);
    }
    static WorkflowAgentHost configured(WorkflowBankPipeline pipeline,WorkflowPlanCompiler compiler,String apiBase,String apiKey,String modelName,ObservedGraphTracer tracer,java.util.function.UnaryOperator<Model> observation,WorkflowAgentMetrics metrics) {
        return configured(pipeline, compiler, apiBase, apiKey, modelName, tracer, observation, metrics, false);
    }

    static WorkflowAgentHost configured(WorkflowBankPipeline pipeline,WorkflowPlanCompiler compiler,String apiBase,String apiKey,String modelName,ObservedGraphTracer tracer,java.util.function.UnaryOperator<Model> observation,WorkflowAgentMetrics metrics,boolean enableThinking) {
        apiBase = normalizeApiBase(apiBase);
        validateConfiguration(apiBase, apiKey, modelName);
        if (tracer != null) tracer.agentTelemetry();
        return new WorkflowAgentHost(pipeline, compiler,
                WorkflowModelFactory.configured(apiBase, apiKey, modelName, enableThinking, observation), tracer,metrics);
    }

    /** OpenJiuwen's OpenAI-compatible client appends /chat/completions to apiBase. */
    static String normalizeApiBase(String apiBase) {
        if (apiBase == null || apiBase.isBlank()) return apiBase;
        String trimmed = apiBase.trim();
        java.net.URI endpoint;
        try { endpoint = java.net.URI.create(trimmed); }
        catch (IllegalArgumentException invalid) { return trimmed; }
        if (endpoint.getHost() == null || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getFragment() != null) return trimmed;
        String path = endpoint.getRawPath() == null ? "" : endpoint.getRawPath().replaceAll("/+$", "");
        String base = trimmed.replaceAll("/+$", "");
        return path.endsWith("/v1") || path.equals("/v1") ? base : base + "/v1";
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
        return execute(query, request, Map.of());
    }

    /** Trusted per-request filters keep a clarification answer bound to the shared wealth workflow inputs. */
    Result execute(String query, WorkflowRequestContext request, Map<String, String> wealthFilters) {
        Map<String, String> trustedWealthFilters = wealthFilters == null ? Map.of() : Map.copyOf(wealthFilters);
        var agent = new ReActAgent(AgentCard.builder().id("workflow-host-" + UUID.randomUUID())
                .name("readonly-workflow-bank").description("Read-only DEMO Workflow host").build());
        agent.configure(ReActAgentConfig.builder().maxIterations(4).promptTemplate(List.of(Map.of("role", "system", "content",
                "你是银行演示助手。余额必须调用run_balance_workflow；理财推荐必须调用run_wealth_workflow；"
                + "产品解读必须调用run_product_workflow；模拟转账必须调用run_transfer_workflow。"
                + "一次输入有多项需求时真实调用对应工具。默认账户为当前账户，默认风险偏好为稳健(R2)；用户明确选择的产品类型和投资方向必须作为筛选条件传入。"
                + "只允许余额、理财推荐、产品解读与模拟转账，不购买、不编造余额、产品或流水号。不要把已完成的工具重复调用。"))).build());
        List<WorkflowBankHandler.Result> executed = Collections.synchronizedList(new ArrayList<>());
        var metricScope=metrics==null?null:metrics.bind(agent,request);
        AtomicReference<String> failure = new AtomicReference<>();
        agent.registerCallback(AgentCallbackEvent.AFTER_MODEL_CALL, context -> {
            if (!(context.getInputs() instanceof ModelCallInputs inputs) || !(inputs.getResponse() instanceof AssistantMessage message)) return null;
            if (Set.of("content_filter", "refusal").contains(String.valueOf(message.getFinishReason()))) failure.compareAndSet(null, "MODEL_REFUSED");
            if (message.getToolCalls() != null) {
                for (ToolCall call : message.getToolCalls()) {
                    if (call == null || call.getName() == null || !TOOLS.contains(call.getName())) failure.compareAndSet(null, "READ_ONLY_TOOL_NOT_REGISTERED");
                    else if (!validArguments(call)) failure.compareAndSet(null, "WORKFLOW_TOOL_ARGUMENTS_INVALID");
                }
            }
            if (failure.get() != null) context.requestForceFinish(Map.of("output", failure.get()));
            return null;
        }, 0).toCompletableFuture().join();
        agent.registerCallback(AgentCallbackEvent.AFTER_INVOKE, context -> {
            if (context.getTerminationReason() == AgentTerminationReason.MAX_ITERATIONS) failure.compareAndSet(null, "MODEL_ITERATION_LIMIT");
            return null;
        }, 0).toCompletableFuture().join();
        try {
            agent.setLlm(models.get());
            for (String name : TOOLS) {
                ToolCard card = ToolCard.builder().id(name).name(name).description(description(name))
                        .inputParams(parameterSchema(name)).build();
                var tool = observedTool(card, toolBodies, (arguments, kwargs) -> {
                    try {
                        var call = requestAtActiveObservation(request);
                        var inputs = planInputs(name, arguments);
                        if ("run_wealth_workflow".equals(name)) {
                            inputs.put("query", query);
                            inputs.putAll(trustedWealthFilters);
                        }
                        if ("run_product_workflow".equals(name)) {
                            inputs.put("query", query);
                        }
                        var result = pipeline.handle(compiler, BankWorkflowPlans.require(planId(name)), inputs, call);
                        if (result.output() == null || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
                            throw new Failure("WORKFLOW_EXECUTION_FAILED");
                        }
                        executed.add(result);
                        return Map.of("graph_id", result.planId(), "run_id", result.runId(), "scope", "DEMO", "summary", WorkflowBankChatController.render(result));
                    } catch (Exception error) {
                        failure.compareAndSet(null, "WORKFLOW_EXECUTION_FAILED");
                        throw new Failure("WORKFLOW_EXECUTION_FAILED");
                    }
                },metricScope==null?null:metricScope.identity);
                agent.getAbilityManager().add(card);
                agent.getAbilityManager().registerSessionTool(request.sessionId(), tool);
            }
            var telemetry = tracer == null ? null : tracer.agentTelemetry();
            var session = AgentSession.createAgentSession(request.sessionId(), Map.of(
                    com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelRailBinding.REQUEST_ID_ENV, request.inputTurnId()), agent.getCard());
            try (var binding = telemetry == null ? null : telemetry.bind(agent, session, request);
                 var current = request.observationContext().makeCurrent()) {
                agent.invoke(Map.of("query", query), session);
                if(metricScope!=null)metricScope.returned();
            }
        } catch(Error fatal) {
            if(metricScope!=null)metricScope.threw(fatal);
            throw fatal;
        } catch (Exception unavailable) {
            if(metricScope!=null)metricScope.threw(unavailable);
            throw new Failure(failure.get() == null ? "MODEL_UNAVAILABLE" : failure.get());
        } finally {
            if(metricScope!=null)metricScope.close();
            if(metrics!=null)metrics.exportActual(toolBodies,metricScope,request);
            agent.getAbilityManager().unregisterSessionTool(request.sessionId());
            agent.getAgentCallbackManager().clear(null);
        }
        if (failure.get() != null) throw new Failure(failure.get());
        if (executed.isEmpty()) throw new Failure("MODEL_NO_WORKFLOW_CALL");
        // Model prose is not a source of business truth. Replay and UI receive actual Workflow results.
        return new Result(executed.stream().map(WorkflowBankChatController::render).collect(java.util.stream.Collectors.joining("\n")), executed);
    }

    /** Production context selection shared by the registered tool callback and no-model component checks. */
    static WorkflowRequestContext requestAtActiveObservation(WorkflowRequestContext request) {
        var observation = Context.current();
        var active = Span.fromContext(observation).getSpanContext();
        var root = Span.fromContext(request.observationContext()).getSpanContext();
        return active.isValid() && root.isValid() && active.getTraceId().equals(root.getTraceId())
                ? request.withObservationContext(observation) : request;
    }

    /** The production registered function entry, shared with the no-model public-path probe. */
    static LocalFunction observedTool(ToolCard card, WorkflowToolBodyLedger ledger,
            java.util.function.BiFunction<Map<String, Object>, Map<String, Object>, Object> actualBody) {
        return observedTool(card,ledger,actualBody,null);
    }
    static LocalFunction observedTool(ToolCard card,WorkflowToolBodyLedger ledger,java.util.function.BiFunction<Map<String,Object>,Map<String,Object>,Object> actualBody,com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity agent) {
        return new LocalFunction(card, (arguments, kwargs) -> {
            var body = ledger.enter(kwargs,agent); // First real function-body statement; never a BEFORE count.
            try {
                return actualBody.apply(arguments, kwargs);
            } catch (RuntimeException | Error error) {
                body.threw(error);
                throw error;
            } finally {
                body.close();
            }
        });
    }

    private static String planId(String tool) {
        return switch (tool) {
            case "run_balance_workflow" -> BankWorkflowPlans.BALANCE;
            case "run_wealth_workflow" -> BankWorkflowPlans.WEALTH;
            case "run_product_workflow" -> BankWorkflowPlans.PRODUCT;
            default -> BankWorkflowPlans.TRANSFER;
        };
    }

    private static Set<String> argumentNames(String tool) {
        return switch (tool) {
            case "run_balance_workflow" -> Set.of("account");
            case "run_wealth_workflow" -> Set.of("query", "risk", "productType", "focusArea");
            case "run_product_workflow" -> Set.of("query", "product");
            default -> Set.of("recipient", "amount");
        };
    }

    private static String description(String tool) {
        return switch (tool) {
            case "run_balance_workflow" -> "执行真实余额Workflow";
            case "run_wealth_workflow" -> "执行真实理财推荐Workflow，缺省风险为稳健(R2)，可按产品类型和投资方向筛选";
            case "run_product_workflow" -> "按产品名称或代码查询业务知识并解读指定演示理财产品";
            default -> "执行模拟转账（上游确定性演示流水）";
        };
    }

    private static Map<String,Object> parameterSchema(String tool) {
        Map<String,Object> properties = switch (tool) {
            case "run_balance_workflow" -> Map.of("account", Map.of("type", "string"));
            case "run_wealth_workflow" -> Map.of("query", Map.of("type", "string"),
                    "risk", Map.of("type", "string"), "productType", Map.of("type", "string"),
                    "focusArea", Map.of("type", "string"));
            case "run_product_workflow" -> Map.of("query", Map.of("type", "string"), "product", Map.of("type", "string"));
            default -> Map.of("recipient", Map.of("type", "string"), "amount", Map.of("type", "string"));
        };
        List<String> required = switch (tool) {
            case "run_balance_workflow" -> List.of();
            case "run_wealth_workflow" -> List.of("query");
            case "run_product_workflow" -> List.of("product");
            default -> List.of("recipient", "amount");
        };
        return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }

    /** 只把该工具声明的字段传给真实 Workflow，未知字段已在 validArguments 拦截。 */
    private static Map<String,Object> planInputs(String tool, Object arguments) {
        Map<String,Object> inputs = new LinkedHashMap<>();
        if (!(arguments instanceof Map<?,?> values)) {
            return inputs;
        }
        for (String name : argumentNames(tool)) {
            Object value = values.get(name);
            if (value == null) {
                continue;
            }
            inputs.put(name, value instanceof String text ? text : String.valueOf(value));
        }
        return inputs;
    }

    private static boolean validArguments(ToolCall call) {
        try {
            var arguments = JSON.readTree(call.getArguments());
            if (arguments == null || !arguments.isObject()) return false;
            Set<String> allowed = argumentNames(call.getName());
            var names = arguments.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!allowed.contains(name)) return false;
                var value = arguments.path(name);
                boolean textual = value.isTextual() && value.asText().length() <= 4096;
                // 转账金额允许 JSON number，其余字段一律字符串，避免隐式结构注入。
                boolean numericAmount = value.isNumber() && call.getName().equals("run_transfer_workflow") && name.equals("amount");
                if (!textual && !numericAmount) return false;
            }
            return switch (call.getName()) {
                case "run_balance_workflow" -> true;
                case "run_wealth_workflow" -> !arguments.path("query").asText().isBlank();
                case "run_product_workflow" -> !arguments.path("product").asText().isBlank();
                default -> !arguments.path("recipient").asText().isBlank() && !arguments.path("amount").asText().isBlank();
            };
        } catch (Exception invalid) { return false; }
    }
}
