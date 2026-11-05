/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.HttpSessionEventTransport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Real chat entry of the read-only Workflow bank mode (Task 7).
 *
 * <p>Deterministic server-side intent routing (WF-04's real-model multi-intent leg
 * stays a separate package-E case): 余额 -> balance graph, 理财/推荐 -> wealth graph,
 * anything else -> explicit out-of-scope refusal, never a fallback to DeepAgent.
 * Every accepted request really executes the compiled Core Workflow against the
 * unmodified upstream BankTools and streams the actual result over SSE in the exact
 * wire format the original mobile UI parses ({@code data: {json}} + {@code [DONE]}).</p>
 */
@RestController
public class WorkflowBankChatController {

    private final boolean ownerRegistered;
    private final WorkflowPlanCompiler compiler;
    private final WorkflowBankPipeline pipeline;
    private final SessionEventOutbox sessionOutbox;
    private final InputTurnBoundaryFactory inputFactory;
    private final String executionMode;
    private final WorkflowAgentHost agentHost;
    private final double traceSampleRate;
    private final P05EvidenceJournal p05Journal;
    private final java.util.concurrent.ThreadPoolExecutor workers = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(32),
            task -> { var thread = new Thread(task, "workflow-bank-chat"); thread.setDaemon(true); return thread; },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    public WorkflowBankChatController(
            @Value("${workflow.bank.owner-registered:false}") boolean ownerRegistered,
            @Value("${workflow.bank.closure-fingerprint:unknown}") String closureFingerprint,
            @Value("${workflow.bank.platform-base-url:}") String platformBaseUrl,
            @Value("${workflow.bank.ingest-token:}") String ingestToken,
            @Value("${workflow.bank.data-dir:}") String dataDirectory,
            @Value("${workflow.bank.otlp.endpoint:}") String otlpEndpoint,
            @Value("${workflow.bank.trace.sample-rate:1.0}") double traceSampleRate,
            @Value("${workflow.bank.execution-mode:deterministic}") String executionMode,
            @Value("${workflow.bank.model.api-base:${MODEL_API_BASE:}}") String modelApiBase,
            @Value("${workflow.bank.model.api-key:${MODEL_API_KEY:}}") String modelApiKey,
            @Value("${workflow.bank.model.name:${MODEL_NAME:sensenova-6.8-flash-lite}}") String modelName,
            @Value("${workflow.bank.p05-evidence-dir:}") String p05EvidenceDirectory) throws Exception {
        this.executionMode = executionMode == null ? "" : executionMode.trim().toLowerCase(java.util.Locale.ROOT);
        this.traceSampleRate = traceSampleRate;
        if (!java.util.Set.of("agent", "deterministic").contains(this.executionMode)) throw new IllegalArgumentException("WORKFLOW_EXECUTION_MODE_INVALID");
        if (this.executionMode.equals("agent")) WorkflowAgentHost.validateConfiguration(modelApiBase, modelApiKey, modelName);
        this.ownerRegistered = ownerRegistered && ingestToken != null && !ingestToken.isBlank();
        this.closureFingerprint = closureFingerprint;
        this.compiler = new WorkflowPlanCompiler(
                toolName -> BankTools.BALANCE.equals(toolName) ? BankTools.balance()
                        : BankTools.WEALTH_RECOMMEND.equals(toolName)
                                ? BankTools.wealthRecommendation() : null,
                BankWorkflowPlans::require);
        String baseUrl = platformBaseUrl == null || platformBaseUrl.isBlank()
                ? "http://127.0.0.1:9090" : platformBaseUrl;
        String token = ingestToken == null ? "" : ingestToken;
        var data = java.nio.file.Path.of(dataDirectory == null || dataDirectory.isBlank()
                ? System.getProperty("workflow.bank.data.dir", "data") : dataDirectory);
        ObservedGraphTracer createdTracer = null;
        WorkflowBankPipeline createdPipeline = null;
        SessionEventOutbox createdOutbox = null;
        WorkflowAgentHost createdHost;
        try {
            createdTracer = ObservedGraphTracer.open(otlpEndpoint, WorkflowBankApplication.PRODUCER, traceSampleRate);
            createdPipeline = WorkflowBankPipeline.openManaged(baseUrl, token,
                    WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, createdTracer, data, this.ownerRegistered);
            createdOutbox = this.ownerRegistered ? new SessionEventOutbox(data.resolve("wf-session-events.db"),
                    WorkflowBankApplication.PRODUCER, new HttpSessionEventTransport(java.net.URI.create(baseUrl + "/api/v1/sessions/events"),
                            token, java.time.Duration.ofSeconds(10), true), java.time.Clock.systemUTC(),
                    java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(30), true, java.time.Duration.ofSeconds(1)) : null;
            createdHost = this.executionMode.equals("agent") ? WorkflowAgentHost.configured(createdPipeline, compiler,
                    modelApiBase, modelApiKey, modelName, createdTracer) : null;
        } catch (Exception failure) {
            for (AutoCloseable resource : new AutoCloseable[] {createdOutbox, createdPipeline, createdTracer}) {
                if (resource != null) try { resource.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        this.graphTracer = createdTracer;
        this.pipeline = createdPipeline;
        this.sessionOutbox = createdOutbox;
        this.agentHost = createdHost;
        this.inputFactory = sessionOutbox == null ? null : new InputTurnBoundaryFactory(WorkflowBankApplication.PRODUCER,
                sessionOutbox, java.time.Clock.systemUTC());
        this.p05Journal = p05EvidenceDirectory == null || p05EvidenceDirectory.isBlank()
                ? P05EvidenceJournal.disabled()
                : P05EvidenceJournal.of(java.nio.file.Path.of(p05EvidenceDirectory));
    }

    private final ObservedGraphTracer graphTracer;

    @jakarta.annotation.PreDestroy
    void shutdownTracer() throws Exception {
        workers.shutdown();
        if (!workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
            workers.shutdownNow();
            if (!workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("WORKFLOW_CHAT_STOP_TIMEOUT");
            }
        }
        pipeline.close();
        if (sessionOutbox != null) sessionOutbox.close();
        if (graphTracer != null) {
            graphTracer.close();
        }
    }

    private final String closureFingerprint;

    @GetMapping("/api/jiuwen/workflow-bank/runtime-info")
    Map<String, Object> runtimeInfo() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("system_key", WorkflowBankApplication.SYSTEM_KEY);
        value.put("mode", WorkflowBankApplication.MODE);
        value.put("execution_mode", executionMode);
        value.put("trace_enabled", graphTracer != null);
        value.put("trace_sample_rate", traceSampleRate);
        value.put("producer", WorkflowBankApplication.PRODUCER);
        value.put("closure_fingerprint", closureFingerprint);
        value.put("ready", ownerRegistered);
        value.put("ready_reason", ownerRegistered ? "owner-registered" : "OWNER_NOT_REGISTERED");
        return value;
    }

    @PostMapping(value = "/api/jiuwen/workflow-bank/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<?> chat(@RequestParam(value = "sessionId", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> payload) {
        if (!ownerRegistered) {
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("ready", false);
            refusal.put("reason", "OWNER_NOT_REGISTERED");
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(refusal);
        }
        String message = payload != null && payload.get("message") instanceof String text ? text : "";
        String sid = sessionId == null || sessionId.isBlank()
                ? "wfsession-" + java.util.UUID.randomUUID() : sessionId;
        if (message.isBlank() || message.length() > 4096 || sid.length() > 128 || sid.chars().anyMatch(Character::isISOControl)) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "INPUT_INVALID"));
        }
        String requestId = java.util.UUID.randomUUID().toString();
        SseEmitter emitter = new SseEmitter(executionMode.equals("agent") ? 180_000L : 60_000L);
        Runnable worker = () -> {
            WorkflowInputBoundary input = null;
            var root = graphTracer == null ? null : graphTracer.inputSpan(sid);
            boolean traceSampled = root != null && root.getSpanContext().isSampled();
            String traceId = traceSampled ? root.getSpanContext().getTraceId() : null;
            // 五个身份键：turn 由服务端签发，attempt 只在真实重试方下发时存在；缺省即缺省。
            P05WireIdentity identity = P05WireIdentity.of(sid, null, requestId, traceId, null, traceSampled);
            java.util.concurrent.atomic.AtomicInteger eventSeq = new java.util.concurrent.atomic.AtomicInteger();
            try {
                var observation = root == null ? io.opentelemetry.context.Context.root()
                        : io.opentelemetry.context.Context.root().with(root);
                input = WorkflowInputBoundary.open(inputFactory, WorkflowBankApplication.SYSTEM_KEY,
                        WorkflowBankApplication.PRODUCER, sid, message, observation);
                identity = P05WireIdentity.of(sid, input.request().inputTurnId(), requestId,
                        traceId, null, traceSampled);
                if (root != null) root.setAttribute("input.turn.id", input.request().inputTurnId());
                var result = executeRequest(message, input.request());
                P05WireIdentity wire = identity;
                // 顺序：持久结算拿回执 → 采裁定时间 → 写出终态 → 采写出时间。
                var delivery = P05RootDelivery.deliver(input::settleDurably,
                        WorkflowInputBoundary.completed(sid, result.summary()),
                        new P05RootDelivery.Transport() {
                            @Override
                            public void confirmed() throws Exception {
                                Map<String, Object> chunk = event("CHUNK", result.intent(), result.summary(), null, null);
                                if (!result.cards().isEmpty()) {
                                    chunk.put("cards", result.cards());
                                }
                                emit(emitter, wire.attach(chunk, eventSeq.incrementAndGet()));
                                Map<String, Object> complete = event("COMPLETE", result.intent(), null, null, null);
                                complete.put("streamingComplete", true);
                                complete.put("terminal", true);
                                complete.put("outcome", "completed");
                                complete.put("businessType", result.businessType());
                                emit(emitter, wire.attach(complete, eventSeq.incrementAndGet()));
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
                            }

                            @Override
                            public void unconfirmed(String reason) throws Exception {
                                // 未取得持久裁定：只发未确认语义，绝不发 COMPLETE/outcome=completed。
                                Map<String, Object> unsettled = event("ERROR", result.intent(), null, null,
                                        "ROOT_UNSETTLED");
                                unsettled.put("errorMessage", "结算未确认，请稍后重试");
                                unsettled.put("settlementReason", reason);
                                emit(emitter, wire.attach(unsettled, eventSeq.incrementAndGet()));
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
                            }
                        });
                P05RootDelivery.record(p05Journal,
                        journalTurn(wire, sid, requestId, traceId, "completed"), delivery);
                if (root != null) {
                    root.setStatus(delivery.stage() == P05RootDelivery.Stage.DELIVERED
                            ? io.opentelemetry.api.trace.StatusCode.OK
                            : io.opentelemetry.api.trace.StatusCode.ERROR);
                }
                if (delivery.transportFailure() != null) {
                    emitter.completeWithError(delivery.transportFailure());
                }
            } catch (Exception failure) {
                P05WireIdentity wire = identity;
                String code = failure instanceof WorkflowAgentHost.Failure ? failure.getMessage() : "UPSTREAM_ERROR";
                Map<String, Object> failureEvent = event("ERROR", null, null, null, code);
                failureEvent.put("errorMessage", "OUT_OF_SCOPE".equals(code)
                        ? "该能力不在只读 Workflow 模式范围内（仅支持余额查询与理财推荐）" : "工作流执行失败，请稍后重试");
                P05RootDelivery.Result delivery = null;
                if (input != null) {
                    delivery = P05RootDelivery.deliver(input::settleDurably,
                            WorkflowInputBoundary.failed(sid),
                            new P05RootDelivery.Transport() {
                                @Override
                                public void confirmed() throws Exception {
                                    emitFailure(emitter, wire, failureEvent, eventSeq);
                                }

                                @Override
                                public void unconfirmed(String reason) throws Exception {
                                    // 失败路径未结算：仍是失败语义，不写 failed 终态，也不伪造成功。
                                    emitFailure(emitter, wire, failureEvent, eventSeq);
                                }
                            });
                    P05RootDelivery.record(p05Journal,
                            journalTurn(wire, sid, requestId, traceId, "failed"), delivery);
                } else {
                    try {
                        emit(emitter, wire.attach(failureEvent, eventSeq.incrementAndGet()));
                        emitter.send(SseEmitter.event().data("[DONE]"));
                        emitter.complete();
                    } catch (Exception ignored) {
                        emitter.completeWithError(failure);
                    }
                }
                if (root != null) root.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
                if (delivery != null && delivery.transportFailure() != null) {
                    emitter.completeWithError(delivery.transportFailure());
                }
            } finally {
                if (root != null) root.end();
            }
        };
        try { workers.execute(worker); }
        catch (java.util.concurrent.RejectedExecutionException full) {
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "WORKFLOW_CAPACITY_EXHAUSTED"));
        }
        return ResponseEntity.ok(emitter);
    }

    private record Execution(String intent, String summary, String businessType, List<Map<String, Object>> cards) { }

    private Execution executeRequest(String message, WorkflowRequestContext request) throws Exception {
        if (agentHost != null) {
            var result = agentHost.execute(message, request);
            return new Execution("workflow_readonly", result.summary(), "readonly_workflows",
                    cardsFrom(result.runs().stream().map(run -> run.output() == null ? null : run.output().getResult()).toList()));
        }
        String planId = route(message);
        if (planId == null) throw new WorkflowAgentHost.Failure("OUT_OF_SCOPE");
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(planId), businessInput(planId, message), request);
        if (result.output() == null || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        return new Execution(planId, render(result), planId.equals(BankWorkflowPlans.WEALTH) ? "recommend_wealth" : "query_balance",
                cardsFrom(result.output() == null ? null : result.output().getResult()));
    }

    /** Fixed server-side routing; no client-supplied intent is honored. */
    static String route(String message) {
        String text = message == null ? "" : message;
        if (text.contains("余额")) {
            return BankWorkflowPlans.BALANCE;
        }
        if (text.contains("理财") || text.contains("推荐")) {
            return BankWorkflowPlans.WEALTH;
        }
        return null;
    }

    private static Map<String,Object> businessInput(String planId, String message) {
        if (BankWorkflowPlans.WEALTH.equals(planId)) {
            String risk = message.contains("R9") ? "R9" : message.contains("R3") || message.contains("高风险") ? "R3" : "R2";
            return Map.of("query", message, "risk", risk);
        }
        String account = message.contains("信用卡") || message.contains("未登记") ? "UNSUPPORTED"
                : message.contains("储蓄卡") ? "储蓄卡" : message.contains("工资卡") ? "工资卡" : "当前账户";
        return Map.of("account", account);
    }

    private static List<Map<String, Object>> cardsFrom(Object node) {
        return WorkflowToolCards.from(node);
    }

    /** Human-readable summary built ONLY from the real workflow output values. */
    static String render(WorkflowBankHandler.Result result) {
        Object value = result.output() == null ? "" : result.output().getResult();
        StringBuilder text = new StringBuilder();
        collectSuccessfulToolData(value, text, new java.util.HashSet<>());
        if (text.length() == 0) {
            text.append(String.valueOf(value));
        }
        if (result.planId().equals(BankWorkflowPlans.WEALTH)) {
            return "【DEMO】理财推荐结果：\n" + text;
        }
        return "【DEMO】余额查询结果：\n" + text;
    }

    /**
     * Depth-first walk keeping only real tool payloads (errCode==0 data maps). The same
     * real recommendation legitimately appears three times in the run state (parent
     * tool output, the child workflow's own real tool execution, and the child end
     * result); identical rendered rows are collapsed so the user sees each once.
     */
    private static void collectSuccessfulToolData(Object node, StringBuilder out,
            java.util.Set<String> seen) {
        if (node instanceof Map<?, ?> map) {
            Object errCode = map.get("errCode");
            Object data = map.get("data");
            if ("0".equals(String.valueOf(errCode)) && data instanceof Map<?, ?> payload) {
                String rendered = renderPayload(payload);
                if (seen.add(rendered)) {
                    if (out.length() > 0) {
                        out.append("\n");
                    }
                    out.append(rendered);
                }
                return;
            }
            for (Object child : map.values()) {
                collectSuccessfulToolData(child, out, seen);
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                collectSuccessfulToolData(item, out, seen);
            }
        }
    }

    private static String renderPayload(Map<?, ?> payload) {
        if (payload.containsKey("balance")) {
            Object account = payload.get("account");
            Object balance = payload.get("balance");
            Object currency = payload.get("currency");
            return "账户 " + (account == null ? "当前账户" : String.valueOf(account)) + " 余额 "
                    + balance + " " + (currency == null ? "CNY" : String.valueOf(currency));
        }
        Object recommendations = payload.get("recommendations");
        if (recommendations instanceof List<?> rows) {
            StringBuilder out = new StringBuilder();
            int index = 1;
            for (Object row : rows) {
                if (row instanceof Map<?, ?> item) {
                    out.append(index++).append(". ").append(item.get("product"))
                            .append("（风险").append(item.get("risk"))
                            .append("，年化").append(item.get("annualRate")).append("）");
                }
            }
            return out.length() > 0 ? out.toString() : String.valueOf(payload);
        }
        return String.valueOf(payload);
    }

    private static Map<String, Object> event(String type, String intent, String content,
            String question, String outcomeReason) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("type", type);
        if (intent != null) value.put("intent", intent);
        if (content != null) value.put("content", content);
        if (question != null) value.put("question", question);
        if (outcomeReason != null) value.put("outcomeReason", outcomeReason);
        return value;
    }

    /**
     * 本轮证据基座：身份取服务端已签发值；attempt 只由真实重试方下发，本地没有重试循环就留空，
     * 模型结束时序同样没有真实来源，保持缺省（不写占位）。
     */
    private static P05EvidenceJournal.Turn journalTurn(P05WireIdentity identity, String sessionId,
            String requestId, String traceId, String rootStatus) {
        return new P05EvidenceJournal.Turn(sessionId, identity.turnId(), requestId, traceId,
                null, rootStatus, null, 0L, null, null, null);
    }

    /** 失败/未确认终态的唯一写出点：ERROR + [DONE]，不含任何“已完成”语义。 */
    private static void emitFailure(SseEmitter emitter, P05WireIdentity wire,
            Map<String, Object> failureEvent,
            java.util.concurrent.atomic.AtomicInteger eventSeq) throws Exception {
        emit(emitter, wire.attach(failureEvent, eventSeq.incrementAndGet()));
        emitter.send(SseEmitter.event().data("[DONE]"));
        emitter.complete();
    }

    private static void emit(SseEmitter emitter, Map<String, Object> event) throws Exception {
        emitter.send(SseEmitter.event().data(new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(event)));
    }
}
