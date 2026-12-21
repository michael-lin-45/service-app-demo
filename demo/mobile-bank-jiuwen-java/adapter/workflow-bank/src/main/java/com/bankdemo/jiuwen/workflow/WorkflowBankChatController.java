/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.mobilebank.cohort.NativeTurnRoster;

import com.bankdemo.jiuwen.result.BankDemoCallerVerifier;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.HttpSessionEventTransport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventTransport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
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
 * registered read-only tools and streams the actual result over SSE in the exact
 * wire format the original mobile UI parses ({@code data: {json}} + {@code [DONE]}).</p>
 */
@RestController
public class WorkflowBankChatController {
    private final com.mobilebank.contract.ClientTimingIssuer clientTimingIssuer =
            com.mobilebank.contract.ClientTimingIssuer.fromEnvironment(
                    WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER);

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(WorkflowBankChatController.class);

    private final boolean ownerRegistered;
    private final P10FixtureSeam fixture;
    private final WorkflowPlanCompiler compiler;
    private final WorkflowBankPipeline pipeline;
    private final SessionEventOutbox sessionOutbox;
    private final InputTurnBoundaryFactory inputFactory;
    private final boolean inputExecutionObservationEnabled;
    private final boolean localDemoBusinessEnabled;
    @org.springframework.beans.factory.annotation.Value("${workflow.bank.business-result-capture.enabled:false}")
    private boolean businessResultCaptureEnabled;
    @org.springframework.beans.factory.annotation.Value("${bank.business-result.recommendation-v1-enabled:false}")
    private boolean recommendationBusinessResultEnabled;
    private final String executionMode;
    private final WorkflowAgentHost agentHost;
    private final double traceSampleRate;
    private final P05EvidenceJournal p05Journal;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowTurnLog turnLog;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowBankIdentityAdmission identityAdmission;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NativeTurnRoster nativeTurnRoster;
    private final WorkflowGenAiOwner genAiOwner;
    private final ThreadLocal<WorkflowSessionObservationSource.Turn> sessionObservationTurn=new ThreadLocal<>();
    private void sessionEntry(WorkflowSessionObservationSource.Role role,String intent){
        var turn=sessionObservationTurn.get();if(turn!=null)turn.entered(role,intent);
    }
    private final java.util.concurrent.ThreadPoolExecutor workers = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(32),
            task -> { var thread = new Thread(task, "workflow-bank-chat"); thread.setDaemon(true); return thread; },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private final WorkflowBankDrain drain = WorkflowBankDrain.fromEnvironment();
    private final WorkflowAdmissionGate admission = drain == null ? null
            : new WorkflowAdmissionGate(workers, java.time.Clock.systemUTC());
    private final Object drainLock = new Object();
    private final AtomicReference<StopTarget> stopTarget = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean sessionCloseTargetAmbiguous = new java.util.concurrent.atomic.AtomicBoolean();
    private WorkflowSessionOutboxClose.Result sessionOutboxCloseObservation;
    private Map<String, Object> stopReceipt;
    private boolean resourcesClosed;
    private volatile WorkflowServerTurnMetricsOwner serverTurnMetrics = WorkflowServerTurnMetricsOwner.disabled();
    private boolean serverTurnMetricsBound;

    /** Future startup wiring only: construct/configure the sole owner before accepting requests. */
    @org.springframework.beans.factory.annotation.Autowired
    synchronized void bindServerTurnMetrics(WorkflowServerTurnMetricsOwner owner) {
        if (serverTurnMetricsBound || resourcesClosed) throw new IllegalStateException("WORKFLOW_SERVER_TURN_OWNER_ALREADY_BOUND");
        java.util.Objects.requireNonNull(owner);
        if (owner.enabled() && (!inputExecutionObservationEnabled || inputFactory == null || !owner.readiness().recording())) {
            owner.close();
            throw new IllegalStateException("WORKFLOW_SERVER_TURN_CONTROLLER_SOURCE_NOT_READY");
        }
        serverTurnMetrics = owner;
        serverTurnMetricsBound = true;
    }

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
            @Value("${workflow.bank.p05-evidence-dir:}") String p05EvidenceDirectory,
            @Value("${workflow.bank.shared-rag-url:${WORKFLOW_BANK_SHARED_RAG_URL:}}") String sharedRagUrl,
            @Value("${workflow.bank.shared-rag-token:${WORKFLOW_BANK_SHARED_RAG_TOKEN:}}") String sharedRagToken) throws Exception {
        this(ownerRegistered, closureFingerprint, platformBaseUrl, ingestToken, dataDirectory, otlpEndpoint, traceSampleRate, executionMode, modelApiBase, modelApiKey, modelName, p05EvidenceDirectory, sharedRagUrl, sharedRagToken, false);
    }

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
            @Value("${workflow.bank.p05-evidence-dir:}") String p05EvidenceDirectory,
            @Value("${workflow.bank.shared-rag-url:${WORKFLOW_BANK_SHARED_RAG_URL:}}") String sharedRagUrl,
            @Value("${workflow.bank.shared-rag-token:${WORKFLOW_BANK_SHARED_RAG_TOKEN:}}") String sharedRagToken,
            @Value("${workflow.bank.input-execution.observation-enabled:false}") boolean inputExecutionObservationEnabled) throws Exception {
        this(ownerRegistered, closureFingerprint, platformBaseUrl, ingestToken, dataDirectory, otlpEndpoint, traceSampleRate, executionMode, modelApiBase, modelApiKey, modelName, p05EvidenceDirectory, sharedRagUrl, sharedRagToken, inputExecutionObservationEnabled, java.util.Optional.empty());
    }

    public WorkflowBankChatController(
            boolean ownerRegistered,
            String closureFingerprint,
            String platformBaseUrl,
            String ingestToken,
            String dataDirectory,
            String otlpEndpoint,
            double traceSampleRate,
            String executionMode,
            String modelApiBase,
            String modelApiKey,
            String modelName,
            String p05EvidenceDirectory,
            String sharedRagUrl,
            String sharedRagToken,
            boolean inputExecutionObservationEnabled,
            boolean modelEnableThinking,
            java.util.Optional<WorkflowGenAiOwner> genAiOwner,
            java.util.Optional<WorkflowBankLocalDemoBusinessMode> localDemoBusinessMode) throws Exception {
        this(ownerRegistered, closureFingerprint, platformBaseUrl, ingestToken, dataDirectory, otlpEndpoint,
                traceSampleRate, executionMode, modelApiBase, modelApiKey, modelName, p05EvidenceDirectory,
                sharedRagUrl, sharedRagToken, inputExecutionObservationEnabled, modelEnableThinking,
                genAiOwner, localDemoBusinessMode, java.util.Optional.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired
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
            @Value("${workflow.bank.p05-evidence-dir:}") String p05EvidenceDirectory,
            @Value("${workflow.bank.shared-rag-url:${WORKFLOW_BANK_SHARED_RAG_URL:}}") String sharedRagUrl,
            @Value("${workflow.bank.shared-rag-token:${WORKFLOW_BANK_SHARED_RAG_TOKEN:}}") String sharedRagToken,
            @Value("${workflow.bank.input-execution.observation-enabled:false}") boolean inputExecutionObservationEnabled,
            @Value("${workflow.bank.model.enable-thinking:false}") boolean modelEnableThinking,
            java.util.Optional<WorkflowGenAiOwner> genAiOwner,
            java.util.Optional<WorkflowBankLocalDemoBusinessMode> localDemoBusinessMode,
            java.util.Optional<LocalProductServices> localProducts) throws Exception {
        this.localDemoBusinessEnabled = localDemoBusinessMode.isPresent();
        this.genAiOwner = this.localDemoBusinessEnabled ? null : genAiOwner.orElse(null);
        this.inputExecutionObservationEnabled = inputExecutionObservationEnabled;
        this.executionMode = executionMode == null ? "" : executionMode.trim().toLowerCase(java.util.Locale.ROOT);
        this.traceSampleRate = traceSampleRate;
        this.modelApiBase = WorkflowAgentHost.normalizeApiBase(modelApiBase == null ? "" : modelApiBase);
        this.modelApiKey = modelApiKey == null ? "" : modelApiKey;
        this.modelName = modelName == null ? "" : modelName;
        if (!java.util.Set.of("agent", "deterministic").contains(this.executionMode)) throw new IllegalArgumentException("WORKFLOW_EXECUTION_MODE_INVALID");
        if (this.executionMode.equals("agent")) WorkflowAgentHost.validateConfiguration(this.modelApiBase, modelApiKey, modelName);
        this.ownerRegistered = ownerRegistered && ingestToken != null && !ingestToken.isBlank();
        if (this.localDemoBusinessEnabled && (this.ownerRegistered || inputExecutionObservationEnabled || drain != null)) {
            throw new IllegalArgumentException("LOCAL_DEMO_OBSERVATION_OWNER_CONFLICT");
        }
        if (drain != null && drain.sessionDispatch()
                && (!this.ownerRegistered || !"deterministic".equals(this.executionMode))) {
            throw new IllegalArgumentException("WORKFLOW_DRAIN_SESSION_DISPATCH_MODE_INVALID");
        }
        if (inputExecutionObservationEnabled && !this.ownerRegistered)
            throw new IllegalArgumentException("INPUT_EXECUTION_OUTBOX_REQUIRED");
        this.closureFingerprint = closureFingerprint;
        String accountDb = configuredAccountDb();
        this.fixture = P10FixtureSeam.load(accountDb);
        boolean accountDbBound = accountDb != null && !accountDb.isBlank();
        SharedProductRecommendationClient sharedRecommendations =
                localProducts.map(SharedProductRecommendationClient::local)
                        .orElseGet(() -> SharedProductRecommendationClient.fromKnowledgeBinding(sharedRagUrl, sharedRagToken));
        String baseUrl = platformBaseUrl == null || platformBaseUrl.isBlank()
                ? "http://127.0.0.1:9090" : platformBaseUrl;
        String token = ingestToken == null ? "" : ingestToken;
        this.businessEventsUrl = this.localDemoBusinessEnabled ? "" : baseUrl.replaceAll("/+$", "") + "/api/v1/business-events";
        this.businessEventsToken = token;
        var data = java.nio.file.Path.of(dataDirectory == null || dataDirectory.isBlank()
                ? System.getProperty("workflow.bank.data.dir", "data") : dataDirectory);
        ObservedGraphTracer createdTracer = null;
        WorkflowBankPipeline createdPipeline = null;
        SessionEventOutbox createdOutbox = null;
        WorkflowAgentHost createdHost;
        try {
            createdTracer = ObservedGraphTracer.open(this.localDemoBusinessEnabled ? "" : otlpEndpoint,
                    WorkflowBankApplication.PRODUCER, traceSampleRate);
            var modelTracer = createdTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow")
                    : createdTracer.modelTracer();
            ProductInterpretationModel productModel = this.executionMode.equals("agent")
                    ? new ProductInterpretationModel(
                        () -> productRoleModel("param-extract", modelApiKey, modelName),
                        () -> productRoleModel("wealth-interpret", modelApiKey, modelName), modelTracer)
                    : null;
            this.compiler = new WorkflowPlanCompiler(
                    toolName -> BankWorkflowPlans.BALANCE_TOOL.equals(toolName) && accountDbBound
                            ? BankWorkflowBalanceTool.dbBacked(fixture == null ? null : fixture.account())
                            : BankWorkflowPlans.PURCHASE_TOOL.equals(toolName) ? BankWorkflowPurchaseTool.explicitOnly()
                            : BankWorkflowTools.resolve(toolName, sharedRecommendations),
                    BankWorkflowPlans::require, fixture,
                    localProducts.map(products -> SharedProductKnowledgeClient.local(products, modelTracer))
                            .orElseGet(() -> SharedProductKnowledgeClient.configured(sharedRagUrl, sharedRagToken, modelTracer)),
                    productModel);
            createdPipeline = WorkflowBankPipeline.openManaged(baseUrl, token,
                    WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, createdTracer, data,
                    this.ownerRegistered, !this.localDemoBusinessEnabled);
            if (this.ownerRegistered || this.localDemoBusinessEnabled) {
                SessionEventTransport sessionTransport = this.localDemoBusinessEnabled
                        ? localDemoNoEgressSessionTransport()
                        : new HttpSessionEventTransport(java.net.URI.create(baseUrl + "/api/v1/sessions/events"),
                                token, java.time.Duration.ofSeconds(10), true);
                createdOutbox = new SessionEventOutbox(data.resolve("wf-session-events.db"),
                        WorkflowBankApplication.PRODUCER, sessionTransport, java.time.Clock.systemUTC(),
                        java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(30),
                        this.ownerRegistered && (drain == null || !drain.sessionDispatch()),
                        java.time.Duration.ofSeconds(1));
            }
            createdHost = this.executionMode.equals("agent") ? WorkflowAgentHost.configured(createdPipeline, compiler,
                    this.modelApiBase, modelApiKey, modelName, createdTracer,
                    model -> this.genAiOwner == null ? model : this.genAiOwner.observe(model),
                    this.genAiOwner == null ? null : this.genAiOwner.agentMetrics(), modelEnableThinking) : null;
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
        this.inputFactory = inputFactory(inputExecutionObservationEnabled, sessionOutbox);
        this.p05Journal = this.localDemoBusinessEnabled || p05EvidenceDirectory == null || p05EvidenceDirectory.isBlank()
                ? P05EvidenceJournal.disabled()
                : P05EvidenceJournal.of(java.nio.file.Path.of(p05EvidenceDirectory));
        this.purchaseFunnel = this.ownerRegistered
                ? com.mobilebank.contract.PurchaseFunnelPublisher.fromEnvironment(baseUrl,
                        WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                        data.resolve("purchase-funnel-outbox"))
                : null;
    }

    private static SessionEventTransport localDemoNoEgressSessionTransport() {
        return (eventId, producer, body) -> {
            throw new IllegalStateException("LOCAL_DEMO_SESSION_DELIVERY_DISABLED");
        };
    }

    public WorkflowBankChatController(
            boolean ownerRegistered,
            String closureFingerprint,
            String platformBaseUrl,
            String ingestToken,
            String dataDirectory,
            String otlpEndpoint,
            double traceSampleRate,
            String executionMode,
            String modelApiBase,
            String modelApiKey,
            String modelName,
            String p05EvidenceDirectory,
            String sharedRagUrl,
            String sharedRagToken,
            boolean inputExecutionObservationEnabled,
            java.util.Optional<WorkflowGenAiOwner> genAiOwner) throws Exception {
        this(ownerRegistered, closureFingerprint, platformBaseUrl, ingestToken, dataDirectory, otlpEndpoint,
                traceSampleRate, executionMode, modelApiBase, modelApiKey, modelName, p05EvidenceDirectory,
                sharedRagUrl, sharedRagToken, inputExecutionObservationEnabled, false, genAiOwner,
                java.util.Optional.empty());
    }

    static InputTurnBoundaryFactory inputFactory(boolean enabled, SessionEventOutbox outbox) {
        return inputFactory(enabled, false, outbox);
    }

    static InputTurnBoundaryFactory inputFactory(boolean enabled, boolean businessProjectionEnabled,
            SessionEventOutbox outbox) {
        if (enabled) {
            if (outbox == null) throw new IllegalArgumentException("INPUT_EXECUTION_OUTBOX_REQUIRED");
            return InputTurnBoundaryFactory.ownedInputV1(WorkflowBankApplication.SYSTEM_KEY,
                    WorkflowBankApplication.PRODUCER, outbox, java.time.Clock.systemUTC(), businessProjectionEnabled);
        }
        return outbox == null ? null : new InputTurnBoundaryFactory(WorkflowBankApplication.PRODUCER, outbox,
                java.time.Clock.systemUTC(), businessProjectionEnabled);
    }

    private InputTurnBoundaryFactory inputFactoryForRequest() {
        return businessResultCaptureEnabled
                ? inputFactory(inputExecutionObservationEnabled, true, sessionOutbox) : inputFactory;
    }

    static WorkflowInputBoundary openInput(boolean enabled, InputTurnBoundaryFactory factory, String session, String message,
            io.opentelemetry.context.Context observation, io.opentelemetry.api.trace.Span root) {
        return openInput(enabled, false, false, factory, session, message, observation, root);
    }

    static WorkflowInputBoundary openInput(boolean inputExecutionEnabled, boolean businessResultCaptureEnabled,
            InputTurnBoundaryFactory factory, String session, String message,
            io.opentelemetry.context.Context observation, io.opentelemetry.api.trace.Span root) {
        return openInput(inputExecutionEnabled, businessResultCaptureEnabled, false, factory,
                session, message, observation, root);
    }

    static WorkflowInputBoundary openInput(boolean inputExecutionEnabled, boolean businessResultCaptureEnabled,
            boolean recommendationResultEnabled, InputTurnBoundaryFactory factory, String session, String message,
            io.opentelemetry.context.Context observation, io.opentelemetry.api.trace.Span root) {
        return inputExecutionEnabled
                ? WorkflowInputBoundary.openOwned(factory, WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                        session, message, observation, root, businessResultCaptureEnabled, recommendationResultEnabled)
                : WorkflowInputBoundary.open(factory, WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER,
                        session, message, observation, root, businessResultCaptureEnabled, recommendationResultEnabled);
    }

    private static String configuredAccountDb() {
        String configured = System.getProperty(AccountTruthProvider.DB_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(AccountTruthProvider.DB_ENV);
        }
        return configured;
    }

    private final ObservedGraphTracer graphTracer;
    private final com.mobilebank.contract.PurchaseFunnelPublisher purchaseFunnel;
    private final String businessEventsUrl;
    private final String businessEventsToken;
    private final com.fasterxml.jackson.databind.ObjectMapper businessEventJson = new com.fasterxml.jackson.databind.ObjectMapper();
    private final java.net.http.HttpClient businessEventHttp = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(3)).build();

    @jakarta.annotation.PreDestroy
    void shutdownTracer() throws Exception {
        synchronized (drainLock) {
            if (admission == null) {
                workers.shutdown();
            } else {
                admission.stopInput();
            }
            if (!workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                if (admission == null) workers.shutdownNow();
                else admission.forceStop();
                if (!workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("WORKFLOW_CHAT_STOP_TIMEOUT");
                }
            }
            closeResources();
        }
    }

    private void publishAnswerPresentedAsync(String sessionId, String turnId, String answerId,
            String userId, String intent, String answerStatus) {
        if (!ownerRegistered || businessEventsUrl == null || businessEventsUrl.isBlank()
                || businessEventsToken == null || businessEventsToken.isBlank()
                || sessionId == null || sessionId.isBlank() || answerId == null || answerId.isBlank()) {
            return;
        }
        String effectiveTurnId = (turnId == null || turnId.isBlank()) ? answerId : turnId;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event_id", "ap-" + answerId);
        body.put("event_type", "mbank_answer_presented");
        body.put("system_key", WorkflowBankApplication.SYSTEM_KEY);
        body.put("producer", WorkflowBankApplication.PRODUCER);
        body.put("session_id", sessionId);
        body.put("turn_id", effectiveTurnId);
        body.put("answer_id", answerId);
        body.put("answer_status", answerStatus == null || answerStatus.isBlank() ? "completed" : answerStatus);
        body.put("presentation_version", 1);
        if (userId != null && !userId.isBlank()) body.put("user_id", userId);
        if (intent != null && !intent.isBlank()) body.put("intent", intent);
        body.put("source", WorkflowBankApplication.SYSTEM_KEY);
        body.put("ts", java.time.Instant.now().toString());
        sendBusinessEvent(body);
    }

    @PostMapping(value = "/api/jiuwen/workflow-bank/page-views", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<ResponseEntity<Void>> pageView(@RequestBody PageView visit) {
        if (!ownerRegistered || visit == null || businessEventsUrl == null || businessEventsUrl.isBlank()
                || businessEventsToken == null || businessEventsToken.isBlank()) {
            return java.util.concurrent.CompletableFuture.completedFuture(ResponseEntity.status(503).build());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", visit.eventId());
        body.put("userId", visit.userId());
        body.put("sessionId", visit.sessionId());
        body.put("page", visit.page());
        body.put("eventType", "mbank_page_view");
        body.put("systemKey", WorkflowBankApplication.SYSTEM_KEY);
        body.put("producer", WorkflowBankApplication.PRODUCER);
        body.put("source", "demo-page-visit");
        body.put("channel", "app");
        return sendBusinessEvent(body).thenApply(accepted -> accepted
                ? ResponseEntity.noContent().build() : ResponseEntity.status(503).build());
    }

    public record PageView(String eventId, String userId, String sessionId, String page) { }

    @PostMapping(value = "/api/jiuwen/workflow-bank/suggestion-impressions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<ResponseEntity<Void>> suggestionImpression(
            @RequestBody SuggestionImpression impression) {
        if (!ownerRegistered || impression == null || businessEventsUrl == null || businessEventsUrl.isBlank()) {
            return java.util.concurrent.CompletableFuture.completedFuture(ResponseEntity.status(503).build());
        }
        var body = new LinkedHashMap<String, Object>(Map.of("eventId", "impression",
                "eventType", "mbank_suggestion_impression", "systemKey", WorkflowBankApplication.SYSTEM_KEY,
                "producer", WorkflowBankApplication.PRODUCER, "channel", "app", "page", "chat"));
        body.put("sessionId", impression.sessionId());
        body.put("userId", impression.userId());
        body.put("suggestionId", impression.suggestionId());
        body.put("exposureId", impression.exposureId());
        return sendBusinessEvent(body).thenApply(accepted -> accepted
                ? ResponseEntity.noContent().build() : ResponseEntity.status(503).build());
    }

    public record SuggestionImpression(String sessionId, String userId, String suggestionId, String exposureId) { }

    @PostMapping(value = "/api/jiuwen/workflow-bank/session-interruptions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public java.util.concurrent.CompletableFuture<ResponseEntity<Void>> sessionInterruption(
            @RequestBody SessionInterruption interruption) {
        if (!ownerRegistered || businessEventsUrl == null || businessEventsUrl.isBlank()
                || interruption == null || interruption.sessionId() == null || interruption.userId() == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(ResponseEntity.status(503).build());
        }
        return sendBusinessEvent(Map.of("eventId", "interruption", "eventType", "mbank_session_interrupted",
                "systemKey", WorkflowBankApplication.SYSTEM_KEY, "producer", WorkflowBankApplication.PRODUCER,
                "sessionId", interruption.sessionId(), "userId", interruption.userId(), "channel", "app"))
                .thenApply(accepted -> accepted ? ResponseEntity.noContent().build() : ResponseEntity.status(503).build());
    }

    public record SessionInterruption(String sessionId, String userId) { }

    private java.util.concurrent.CompletableFuture<Boolean> publishAcceptedQuestion(String sessionId, String turnId,
            String userId, String suggestionId, String exposureId) {
        if (!ownerRegistered || businessEventsUrl == null || businessEventsUrl.isBlank()
                || userId == null || sessionId == null || turnId == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        }
        var event = new LinkedHashMap<String, Object>(Map.of("eventId", "question", "eventType", "mbank_question_submit",
                "systemKey", WorkflowBankApplication.SYSTEM_KEY, "producer", WorkflowBankApplication.PRODUCER,
                "sessionId", sessionId, "turnId", turnId, "userId", userId, "channel", "app"));
        if (suggestionId != null && exposureId != null) {
            event.put("suggestionId", suggestionId);
            event.put("exposureId", exposureId);
        }
        return sendBusinessEvent(event);
    }

    private void publishDemoOutcome(java.util.concurrent.CompletableFuture<Boolean> accepted,
            String sessionId, String turnId, String userId, String result, String reason) {
        accepted.thenAccept(admitted -> {
            if (!admitted) return;
            var body = new LinkedHashMap<String, Object>(Map.of("eventId", "outcome", "eventType", "mbank_turn_outcome",
                    "systemKey", WorkflowBankApplication.SYSTEM_KEY, "producer", WorkflowBankApplication.PRODUCER,
                    "sessionId", sessionId, "turnId", turnId, "userId", userId, "result", result, "channel", "app"));
            if (reason != null) body.put("outcomeReason", reason);
            sendBusinessEvent(body);
        });
    }

    private java.util.concurrent.CompletableFuture<Boolean> sendBusinessEvent(Map<String, Object> body) {
        try {
            String json = businessEventJson.writeValueAsString(body);
            var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(businessEventsUrl))
                    .timeout(java.time.Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + businessEventsToken)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json, java.nio.charset.StandardCharsets.UTF_8))
                    .build();
            return businessEventHttp.sendAsync(req, java.net.http.HttpResponse.BodyHandlers.ofString())
                    .thenApply(response -> acceptedBusinessEvent(response.statusCode(), response.body()))
                    .exceptionally(error -> {
                        LOG.debug("Bank business event delivery failed: {}", error.getClass().getSimpleName());
                        return false;
                    });
        } catch (Exception ignored) {
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        }
    }

    private boolean acceptedBusinessEvent(int status, String body) {
        try {
            return status == 200 && businessEventJson.readTree(body).path("code").asInt(-1) == 0;
        } catch (java.io.IOException failure) {
            return false;
        }
    }

    private ObservedGraphTracer.CloseResult closeResources() throws Exception {
        if (resourcesClosed) {
            return null;
        }
        resourcesClosed = true;
        if (purchaseFunnel != null) purchaseFunnel.close();
        pipeline.close();
        try { serverTurnMetrics.close(); }
        catch (RuntimeException unavailableMetrics) { LOG.debug("Workflow server-turn metric close unavailable"); }
        var target = stopTarget.get();
        sessionOutboxCloseObservation = WorkflowSessionOutboxClose.close(sessionOutbox,
                sessionCloseTargetAmbiguous.get() || target == null ? null : target.terminal(),
                java.time.Duration.ofSeconds(2));
        return graphTracer == null ? null : graphTracer.closeWithResults();
    }

    @PostMapping("/internal/workflow-bank/drain")
    ResponseEntity<?> drain(jakarta.servlet.http.HttpServletRequest request) {
        if (drain == null) {
            return ResponseEntity.notFound().build();
        }
        if (!drain.permits(request)) {
            return ResponseEntity.status(403).body(Map.of("reason", "WORKFLOW_DRAIN_FORBIDDEN"));
        }
        synchronized (drainLock) {
            if (stopReceipt == null) {
                boolean dispatch = drain.sessionDispatch();
                long deadline = dispatch ? System.nanoTime() + drain.timeout().toNanos() : 0L;
                var sealed = admission.stopInput();
                LOG.info("WORKFLOW_DRAIN_INPUT_SEALED accepted={} completed={}", sealed.accepted(), sealed.completed());
                try {
                    var wait = dispatch ? java.time.Duration.ofNanos(Math.max(0, deadline - System.nanoTime()))
                            : drain.timeout();
                    var workersState = admission.await(wait);
                    var sessionDelivery = dispatch ? dispatchStoppedSession(workersState, deadline) : null;
                    ObservedGraphTracer.CloseResult trace = null;
                    if (workersState.state() == WorkflowAdmissionGate.State.QUIESCED) {
                        trace = closeResources();
                    }
                    stopReceipt = new LinkedHashMap<>(drain.record(workersState, trace, sessionDelivery));
                    stopReceipt.put("sessionCloseObservation", sessionOutboxCloseObservation);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var failureReceipt = Map.<String, Object>of("reason", "WORKFLOW_DRAIN_INTERRUPTED");
                    if (!dispatch) {
                        return ResponseEntity.status(503).body(failureReceipt);
                    }
                    stopReceipt = failureReceipt;
                } catch (Exception failure) {
                    LOG.warn("WORKFLOW_DRAIN_RECEIPT_UNAVAILABLE type={}", failure.getClass().getSimpleName());
                    var failureReceipt = Map.<String, Object>of("reason", "WORKFLOW_DRAIN_RECEIPT_UNAVAILABLE");
                    if (!dispatch) {
                        return ResponseEntity.status(503).body(failureReceipt);
                    }
                    stopReceipt = failureReceipt;
                }
            }
            return ResponseEntity.status("QUIESCED".equals(stopReceipt.get("status")) ? 200 : 503).body(stopReceipt);
        }
    }

    private Map<String, Object> dispatchStoppedSession(WorkflowAdmissionGate.Snapshot workersState, long deadline) {
        StopTarget selected = stopTarget.get();
        var last = workersState.lastAccepted();
        if (workersState.state() != WorkflowAdmissionGate.State.QUIESCED || workersState.accepted() != 1
                || workersState.completed() != 1 || workersState.settled() != 1 || last == null
                || selected == null || !last.requestId().equals(selected.requestId())) {
            return Map.of("status", "NOT_PROVEN", "reason", "UNIQUE_TERMINAL_TARGET_UNVERIFIED");
        }
        var outcome = sessionOutbox.dispatchTerminal(selected.terminal(), deadline);
        return Map.of("status", outcome.status().name(), "requestId", selected.requestId(),
                "target", selected.terminal(), "delivery", outcome);
    }

    private void rememberStopTarget(P05RootDelivery.Result delivery, P05WireIdentity wire, String session, String requestId) {
        if (!delivery.settled()
                || wire.turnId() == null || wire.traceId() == null) {
            return;
        }
        var receipt = delivery.receipt();
        if (!receipt.eventId().matches("[0-9a-f]{64}") || receipt.sequence() < 1
                || !wire.traceId().matches("[0-9a-f]{32}")) {
            return;
        }
        var candidate = new StopTarget(requestId,
                new SessionEventOutbox.TerminalTarget(receipt.eventId(), WorkflowBankApplication.PRODUCER,
                        session, wire.turnId(), wire.traceId(), receipt.sequence()));
        var previous = stopTarget.compareAndExchange(null, candidate);
        if (previous != null && !previous.equals(candidate)) sessionCloseTargetAmbiguous.set(true);
    }

    private record StopTarget(String requestId, SessionEventOutbox.TerminalTarget terminal) { }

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
        value.put("owner_registered", ownerRegistered);
        value.put("routing_models", layeredModelBindings);
        value.put("local_demo_business_enabled", localDemoBusinessEnabled);
        value.put("session_outbox_enabled", sessionOutbox != null);
        value.put("session_delivery_enabled", ownerRegistered);
        value.put("observation_export_enabled", graphTracer != null || ownerRegistered);
        value.put("ready", ownerRegistered || localDemoBusinessEnabled);
        if (identityAdmission != null) {
            value.put("identity_enabled", true);
        }
        value.put("ready_reason", ownerRegistered ? "owner-registered"
                : localDemoBusinessEnabled ? "local-demo-business" : "OWNER_NOT_REGISTERED");
        return value;
    }

    @PostMapping(value = "/api/jiuwen/workflow-bank/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<?> chat(@RequestParam(value = "sessionId", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> payload,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        if (readOnlyContext != null && !readOnlyContext.admits(servletRequest)) {
            WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("rejected", "4xx", "gateway_required");
            return ResponseEntity.status(403).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("reason", "WORKFLOW_READ_ONLY_CONTEXT_GATEWAY_REQUIRED"));
        }
        if (identityAdmission != null) {
            try {
                identityAdmission.requireOwner(servletRequest, sessionId);
            } catch (BankDemoCallerVerifier.Failure failure) {
                return WorkflowBankIdentityAdmission.refusal(failure);
            }
        }
        if (!ownerRegistered && !localDemoBusinessEnabled) {
            WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("error", "5xx", "owner_not_registered");
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("ready", false);
            refusal.put("reason", "OWNER_NOT_REGISTERED");
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(refusal);
        }
        String message = payload != null && payload.get("message") instanceof String text ? text : "";
        String clientTurnId = payload != null && payload.get("turnId") instanceof String t && !t.isBlank() && t.length() <= 128 ? t.trim() : null;
        String clientUserId = payload != null && payload.get("userId") instanceof String u && !u.isBlank() && u.length() <= 128 ? u.trim() : null;
        String suggestionId = payload != null && payload.get("suggestionId") instanceof String id ? id : null;
        String exposureId = payload != null && payload.get("exposureId") instanceof String id ? id : null;
        List<String> productCodes = productCodesOf(payload);
        String sid = sessionId == null || sessionId.isBlank()
                ? "wfsession-" + java.util.UUID.randomUUID() : sessionId;
        if (message.isBlank() || message.length() > 4096 || sid.length() > 128 || sid.chars().anyMatch(Character::isISOControl)
                || productCodes.size() > 8
                || productCodes.stream().anyMatch(code -> code.length() > 64 || code.chars().anyMatch(Character::isISOControl))) {
            WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("client_error", "4xx", "input_invalid");
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "INPUT_INVALID"));
        }
        String requestId = java.util.UUID.randomUUID().toString();
        WorkflowAdmissionGate.Input admissionIdentity = null;
        if (admission != null) {
            byte[] input = WorkflowDrainInputFilter.capturedBody(servletRequest);
            if (input == null || input.length == 0) {
                WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("error", "5xx", "drain_input_unavailable");
                return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("reason", "WORKFLOW_DRAIN_INPUT_IDENTITY_UNAVAILABLE"));
            }
            admissionIdentity = new WorkflowAdmissionGate.Input(requestId, WorkflowBankDrain.sha256(input));
        }
        String requestUserId = null;
        if (payload != null) {
            if (payload.get("userId") instanceof String u && !u.isBlank()) requestUserId = u.trim();
            else if (payload.get("user_id") instanceof String u && !u.isBlank()) requestUserId = u.trim();
        }
        if (requestUserId == null && servletRequest != null) {
            String headerUser = servletRequest.getHeader("X-User-Id");
            if (headerUser != null && !headerUser.isBlank()) requestUserId = headerUser.trim();
        }
        if (requestUserId == null) {
            String fallbackUser = System.getenv("WORKFLOW_BANK_ACCOUNT_DEFAULT_ACCOUNT");
            if (fallbackUser == null || fallbackUser.isBlank()) fallbackUser = System.getenv("WORKFLOW_BANK_ACCOUNT_CUSTOMER");
            if (fallbackUser != null && !fallbackUser.isBlank()) requestUserId = fallbackUser.trim();
        }
        final String resolvedUserId = requestUserId;
        var durableSettlement = new java.util.concurrent.atomic.AtomicBoolean();
        SseEmitter emitter = new SseEmitter(executionMode.equals("agent") ? 180_000L : 60_000L);
        Runnable worker = () -> {
            WorkflowInputBoundary input = null;
            var admittedQuestion = new java.util.concurrent.atomic.AtomicReference<>(
                    java.util.concurrent.CompletableFuture.completedFuture(false));
            var serverTurnOwner = serverTurnMetrics;
            var serverTurn = new java.util.concurrent.atomic.AtomicReference<WorkflowServerTurnMetricsOwner.Turn>();
            List<P05EvidenceJournal.ModelAttempt> providerAttempts = List.of();
            var root = graphTracer == null ? null : graphTracer.inputSpan(sid, resolvedUserId);
            boolean traceSampled = root != null && root.getSpanContext().isSampled();
            String traceId = traceSampled ? root.getSpanContext().getTraceId() : null;
            // 五个身份键：turn 由服务端签发，attempt 只在真实重试方下发时存在；缺省即缺省。
            P05WireIdentity identity = P05WireIdentity.of(sid, null, requestId, traceId, null, traceSampled);
            java.util.concurrent.atomic.AtomicInteger eventSeq = new java.util.concurrent.atomic.AtomicInteger();
            try {
                var observation = root == null ? io.opentelemetry.context.Context.root()
                        : OwnedSpanContexts.with(io.opentelemetry.context.Context.root(), root);
                var serverTurnPending = serverTurnOwner.businessStarted();
                // Capture once: inputFactoryForRequest can create a new factory when capture is enabled.
                var actualInputFactory = inputFactoryForRequest();
                input = WorkflowInputBoundary.openObserved(inputExecutionObservationEnabled,actualInputFactory,
                        WorkflowBankApplication.SYSTEM_KEY,WorkflowBankApplication.PRODUCER,sid,message,observation,root,
                        businessResultCaptureEnabled,recommendationBusinessResultEnabled,requestId,traceId,
                        genAiOwner==null?null:genAiOwner.sessionSource());
                serverTurn.set(serverTurnPending.admit(actualInputFactory, input.serveRequest(),
                        (com.openjiuwen.service.spec.spi.ServeInputBoundary) input.serveRequest().getInputTurnContext(),
                        nativeTurnRoster, sid, requestId));
                if (graphTracer != null) graphTracer.bindInputExecution(root, input.request());
                identity = P05WireIdentity.of(sid, input.request().inputTurnId(), requestId,
                        traceId, null, traceSampled);
                admittedQuestion.set(publishAcceptedQuestion(sid, identity.turnId(), clientUserId, suggestionId, exposureId));
                if (root != null) root.setAttribute("input.turn.id", input.request().inputTurnId());
                var requestContext = new TrustedExecution.P05RequestContext(sid,
                        input.request().inputTurnId(), requestId, traceId);
                Execution result;
                var previousTurn=sessionObservationTurn.get();
                sessionObservationTurn.set(input.observationTurn());
                try (AutoCloseable ignored = TrustedExecution.bindP05Request(requestContext)) {
                    result = executeRequest(message, input.request(), productCodes);
                    if(input.observationTurn()!=null)input.observationTurn().selectedIntent(result.intent());
                } finally {if(previousTurn==null)sessionObservationTurn.remove();else sessionObservationTurn.set(previousTurn);}
                if (root != null) root.setAttribute("intent", result.intent());
                providerAttempts = p05ProviderAttempts(requestContext);
                identity = P05WireIdentity.of(sid, input.request().inputTurnId(), requestId,
                        traceId, selectedProviderAttempt(providerAttempts), traceSampled);
                if (turnLog != null) {
                    turnLog.observed(root, input.request(), requestId);
                }
                // P05 turn 级绑定：只打身份键与路由结果，不打用户原文；turn 用治理后的 identity.turnId()。
                LOG.info("p05.turn session={} turn={} request={} intent={} businessType={} trace={} sampled={}",
                        sid, identity.turnId(), requestId, result.intent(), result.businessType(),
                        traceId, traceSampled);
                P05WireIdentity wire = identity;
                var productIssuer = com.mobilebank.contract.ProductInteractionIssuer.fromEnvironment(
                        WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER);
                boolean waitingInput = result.question() != null;
                // 顺序：持久结算拿回执 → 采裁定时间 → 写出终态 → 采写出时间。
                var delivery = P05RootDelivery.deliver(input::settleDurably,
                        waitingInput ? WorkflowInputBoundary.waitingInput(sid, result.question())
                                : WorkflowInputBoundary.completed(sid, result.summary()),
                        new P05RootDelivery.Transport() {
                            @Override
                            public void confirmed() throws Exception {
                                rememberReadOnlyRecommendations(sid, result);
                                String answerId = clientTurnId != null ? clientTurnId : wire.turnId();
                                publishAnswerPresentedAsync(sid, wire.turnId(), answerId, clientUserId,
                                        result.intent(), waitingInput ? "interrupted" : "completed");
                                applyBusinessTurnOutcome(serverTurn.get(), result);
                                if (waitingInput) {
                                    // 需要用户选择/复述时发 INTERRUPTED + question，前端据此渲染选项卡或确认卡。
                                    Map<String, Object> ask = event("INTERRUPTED", result.intent(),
                                            result.question(), result.question(), null);
                                    if (!result.cards().isEmpty()) ask.put("cards", productIssuer == null ? result.cards()
                                            : productIssuer.attach(result.cards(), sid, wire.turnId(), result.intent(), clientUserId));
                                    emitObserved(emitter, wire.attach(ask, eventSeq.incrementAndGet()), serverTurn.get());
                                    finishObserved(emitter, serverTurn.get());
                                    return;
                                }
                                String reason = "UNSUPPORTED".equals(result.intent()) ? "OUT_OF_SCOPE"
                                        : GUIDANCE_REPLY.equals(result.summary()) || CHAT_FALLBACK_REPLY.equals(result.summary())
                                                ? "UNABLE_TO_ANSWER" : null;
                                String outcome = reason != null ? "fallback"
                                        : "CHAT".equals(result.intent()) ? "chitchat" : "completed";
                                // 业务终态（outcome/reason）由本行写；技术闭合三元组由
                                // WorkflowSettledTurnPush 另写一行，平台业务口径按 source 排除，
                                // 因此不会在同一分母里被计两次。
                                publishDemoOutcome(admittedQuestion.get(), sid, wire.turnId(), clientUserId, outcome, reason);
                                Map<String, Object> chunk = event("CHUNK", result.intent(), result.summary(), null, null);
                                if (!result.cards().isEmpty()) {
                                    chunk.put("cards", productIssuer == null ? result.cards()
                                            : productIssuer.attach(result.cards(), sid, wire.turnId(), result.intent(), clientUserId));
                                    if (fixture != null && fixture.account() != null
                                            && result.cards().stream().map(card -> card.get("kind"))
                                                    .anyMatch(kind -> "account".equals(kind) || "products".equals(kind))) {
                                        chunk.put("businessResultAtUtc", java.time.Instant.now().toString());
                                    }
                                }
                                emitObserved(emitter, wire.attach(chunk, eventSeq.incrementAndGet()), serverTurn.get());
                                Map<String, Object> complete = completeEvent(result);
                                attachClientTiming(complete, clientTimingIssuer, sid, wire);
                                emitObserved(emitter, wire.attach(complete, eventSeq.incrementAndGet()), serverTurn.get());
                                finishObserved(emitter, serverTurn.get());
                            }

                            @Override
                            public void unconfirmed(String reason) throws Exception {
                                // 未取得持久裁定：只发未确认语义，绝不发 COMPLETE/outcome=completed。
                                if (serverTurn.get() != null) {
                                    serverTurn.get().outcome("error", "5xx", "root_unsettled");
                                }
                                Map<String, Object> unsettled = event("ERROR", result.intent(), null, null,
                                        "ROOT_UNSETTLED");
                                unsettled.put("errorMessage", "结算未确认，请稍后重试");
                                unsettled.put("settlementReason", reason);
                                emitObserved(emitter, wire.attach(unsettled, eventSeq.incrementAndGet()), serverTurn.get());
                                finishObserved(emitter, serverTurn.get());
                            }
                        });
                durableSettlement.set(delivery.settled());
                rememberStopTarget(delivery, wire, sid, requestId);
                P05RootDelivery.record(p05Journal,
                        journalTurn(wire, sid, requestId, traceId, waitingInput ? "waiting_user" : "completed", providerAttempts), delivery);
                if (root != null) {
                    root.setStatus(delivery.stage() == P05RootDelivery.Stage.DELIVERED
                            ? io.opentelemetry.api.trace.StatusCode.OK
                            : io.opentelemetry.api.trace.StatusCode.ERROR);
                }
                if (delivery.transportFailure() != null) {
                    emitter.completeWithError(delivery.transportFailure());
                }
            } catch (Exception failure) {
                if (serverTurn.get() != null) serverTurn.get().logicalFailure();
                if (input != null) {
                    if (turnLog != null) turnLog.failed(root, input.request(), requestId);
                    var requestContext = new TrustedExecution.P05RequestContext(sid,
                            input.request().inputTurnId(), requestId, traceId);
                    providerAttempts = p05ProviderAttempts(requestContext);
                    identity = P05WireIdentity.of(sid, input.request().inputTurnId(), requestId,
                            traceId, selectedProviderAttempt(providerAttempts), traceSampled);
                }
                P05WireIdentity wire = identity;
                String code = failure instanceof AccountQueryL2Observation.Failure accountFailure ? accountFailure.code()
                        : failure instanceof WorkflowAgentHost.Failure || failure instanceof AccountQueryFailure
                        ? failure.getMessage() : "UPSTREAM_ERROR";
                String requestOutcome = isTimeoutFailure(failure, code) ? "timeout"
                        : isCancellationFailure(failure) ? "cancelled" : "error";
                if ("error".equals(requestOutcome) && WorkflowModelObservation.contextLimit(failure)) {
                    NativeTurnRoster.modelEntered(requestId).run();
                }
                if (serverTurn.get() != null) {
                    serverTurn.get().outcome(requestOutcome, "5xx", code);
                } else {
                    WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome(requestOutcome, "5xx", code);
                }
                LOG.error("workflow.chat.failed code={} type={}", code, failure.getClass().getName(), failure);
                Map<String, Object> failureEvent = event("ERROR", null, null, null, code);
                failureEvent.put("errorMessage", failure instanceof AccountQueryL2Observation.Failure l2Failure ? l2Failure.guidance()
                        : failure instanceof AccountQueryFailure accountFailure ? accountFailure.guidance
                        : "ROUTING_EMPTY_RESPONSE".equals(code) ? "模型暂未返回有效识别结果，请稍后重试。"
                        : "OUT_OF_SCOPE".equals(code)
                        ? "该能力不在 Workflow 演示范围内（仅支持余额查询、理财推荐、产品解读与模拟转账）" : "工作流执行失败，请稍后重试");
                if ("ROUTING_EMPTY_RESPONSE".equals(code)) failureEvent.put("retryable", true);
                P05RootDelivery.Result delivery = null;
                if (input != null) {
                    delivery = P05RootDelivery.deliver(input::settleDurably,
                            WorkflowInputBoundary.failed(sid),
                            new P05RootDelivery.Transport() {
                                @Override
                                public void confirmed() throws Exception {
                                    if (!"cancelled".equals(requestOutcome)) {
                                        String reason = "OUT_OF_SCOPE".equals(code) ? "OUT_OF_SCOPE" : "UPSTREAM_ERROR";
                                        publishDemoOutcome(admittedQuestion.get(), sid, wire.turnId(), clientUserId, "error", reason);
                                    }
                                    emitFailureObserved(emitter, wire, failureEvent, eventSeq, serverTurn.get());
                                }

                                @Override
                                public void unconfirmed(String reason) throws Exception {
                                    // 失败路径未结算：仍是失败语义，不写 failed 终态，也不伪造成功。
                                    emitFailureObserved(emitter, wire, failureEvent, eventSeq, serverTurn.get());
                                }
                            });
                    durableSettlement.set(delivery.settled());
                    rememberStopTarget(delivery, wire, sid, requestId);
                    P05RootDelivery.record(p05Journal,
                            journalTurn(wire, sid, requestId, traceId, "failed", providerAttempts), delivery);
                } else {
                    try {
                        emitObserved(emitter, wire.attach(failureEvent, eventSeq.incrementAndGet()), serverTurn.get());
                        finishObserved(emitter, serverTurn.get());
                    } catch (Exception ignored) {
                        emitter.completeWithError(failure);
                    }
                }
                if (root != null) root.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
                if (delivery != null && delivery.transportFailure() != null) {
                    emitter.completeWithError(delivery.transportFailure());
                }
            } finally {
                // Fallback only: normal/error producer terminal has already closed the turn in finishObserved.
                // An abrupt exception/Error must not become completed; no container callback or abort inference.
                if (serverTurn.get() != null) serverTurn.get().terminal(WorkflowServerTurnMetricsOwner.Terminal.ERROR);
                if(input!=null)input.closeObservation();
                if (root != null) {
                    graphTracer.releaseInputSpan(root);
                    root.end();
                }
            }
        };
        if (admission != null) {
            var admitted = admission.submit(admissionIdentity, worker, durableSettlement::get);
            if (admitted != WorkflowAdmissionGate.Admission.ACCEPTED) {
                String reason = admitted == WorkflowAdmissionGate.Admission.QUIESCING
                        ? "WORKFLOW_INPUT_QUIESCING" : "WORKFLOW_CAPACITY_EXHAUSTED";
                WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("error", "5xx",
                        admitted == WorkflowAdmissionGate.Admission.QUIESCING ? "input_quiescing" : "capacity_exhausted");
                return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", reason));
            }
        } else {
            try { workers.execute(worker); }
            catch (java.util.concurrent.RejectedExecutionException full) {
                WorkflowLifecycleMeters.activeOrNoop().recordRequestOutcome("error", "5xx", "capacity_exhausted");
                return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "WORKFLOW_CAPACITY_EXHAUSTED"));
            }
        }
        return ResponseEntity.ok(emitter);
    }

    private record Execution(String intent, String summary, String businessType, List<Map<String, Object>> cards,
            String question, java.util.Optional<List<String>> readonlyRecommendations, Map<String, Object> knowledgeEvidence) {
        private Execution(String intent, String summary, String businessType, List<Map<String, Object>> cards,
                String question, java.util.Optional<List<String>> readonlyRecommendations) {
            this(intent, summary, businessType, cards, question, readonlyRecommendations, null);
        }
        private Execution(String intent, String summary, String businessType, List<Map<String, Object>> cards,
                String question) {
            this(intent, summary, businessType, cards, question, java.util.Optional.empty());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowReadOnlyContext readOnlyContext;

    private BankLayeredIntentRouter layeredRouter;
    private volatile org.springframework.core.env.Environment productRoleEnvironment = new org.springframework.core.env.StandardEnvironment();
    private final java.util.Map<String, java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model>> productRoleModels = new java.util.concurrent.ConcurrentHashMap<>();
    private com.openjiuwen.core.foundation.llm.Model productRoleModel(String role, String fallbackKey, String fallbackModel) {
        return productRoleModels.computeIfAbsent(role, name -> WorkflowModelFactory.productRole(productRoleEnvironment,
                name, this.modelApiBase, fallbackKey, fallbackModel,
                model -> this.genAiOwner == null ? model : this.genAiOwner.observe(model))).get();
    }
    private Map<String, Map<String, Object>> layeredModelBindings = Map.of();
    private TransferL2Service transferL2;
    private WealthFilterL2Service wealthFilterL2;
    private Map<String, String> layeredIntentDescriptions = Map.of();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.opentelemetry.sdk.logs.SdkLoggerProvider layeredLogProvider;
    private final Map<String, BankLayeredIntentRouter.Context> layeredContexts = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model> chatModelSupplier;
    private volatile io.opentelemetry.api.trace.Tracer testTracer;

    void setLayeredRouterForTest(BankLayeredIntentRouter router) {
        this.layeredRouter = router;
    }

    void setChatModelSupplierForTest(java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model> supplier) {
        this.chatModelSupplier = supplier;
    }

    void setTracerForTest(io.opentelemetry.api.trace.Tracer tracer) {
        this.testTracer = tracer;
    }

    private io.opentelemetry.api.trace.Tracer effectiveTracer() {
        if (testTracer != null) {
            return testTracer;
        }
        return graphTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow")
                : graphTracer.modelTracer();
    }

    @org.springframework.beans.factory.annotation.Autowired
    void configureLayeredRouting(org.springframework.core.env.Environment environment) {
        this.productRoleEnvironment = environment;
        if (!executionMode.equals("agent") || !environment.getProperty("workflow.bank.layered-routing.enabled", Boolean.class, true)) return;
        var configuration = BankRoutingConfiguration.from(environment);
        layeredIntentDescriptions = configuration.intentDescriptions;
        var tracer = graphTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow") : graphTracer.modelTracer();
        var roleModels = new java.util.HashMap<String, java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model>>();
        var roleBindings = new java.util.LinkedHashMap<String, Map<String, Object>>();
        for (String role : java.util.List.of("domain", "context", "intent")) {
            var factory = WorkflowModelFactory.routing(environment, role, modelApiBase, modelApiKey, modelName,
                    model -> genAiOwner == null ? model : genAiOwner.observe(model));
            roleModels.put(role, factory);
            var resolved = factory.get().getModelConfig();
            roleBindings.put(role, Map.of("model", resolved.getModelName(),
                    "enable_thinking", Boolean.TRUE.equals(resolved.getExtraFields().get("enable_thinking")),
                    "transport_max_retries", 0));
        }
        layeredModelBindings = Map.copyOf(roleBindings);
        this.chatModelSupplier = resolveChatModelSupplier(environment);
        long routingTimeoutMs = environment.getProperty("models.routing.call-timeout-ms", Long.class,
                BankLayeredIntentRouter.DEFAULT_CALL_TIMEOUT_MILLIS);
        layeredRouter = new BankLayeredIntentRouter(layer -> roleModels.get(switch (layer) {
            case "L0" -> "domain";
            case "L1-LLM1" -> "context";
            default -> "intent";
        }).get(), tracer, configuration.keywords,
                configuration.intents, configuration.intentDescriptions, routingTimeoutMs, role -> sessionEntry(role, null));
        transferL2 = new TransferL2Service(agentHost, pipeline, compiler);
        wealthFilterL2 = new WealthFilterL2Service(agentHost, pipeline, compiler);
    }

    private java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model> resolveChatModelSupplier(
            org.springframework.core.env.Environment environment) {
        String baseUrl = firstNonBlank(
                environment.getProperty("models.chat.base-url"),
                environment.getProperty("models.context.base-url"),
                modelApiBase);
        String apiKey = firstNonBlank(
                environment.getProperty("models.chat.api-key"),
                environment.getProperty("models.context.api-key"),
                modelApiKey);
        String resolvedModel = firstNonBlank(
                environment.getProperty("models.chat.model"),
                environment.getProperty("models.context.model"),
                modelName);
        if (baseUrl.isBlank() || apiKey.isBlank() || resolvedModel.isBlank()) {
            return null;
        }
        Boolean thinking = environment.getProperty("models.thinking.roles.chat", Boolean.class);
        if (thinking == null) {
            thinking = environment.getProperty("models.thinking.enabled", Boolean.class, false);
        }
        var chatEnv = new org.springframework.core.env.StandardEnvironment();
        chatEnv.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("chat-role", Map.of(
                "models.chat.base-url", baseUrl,
                "models.chat.api-key", apiKey,
                "models.chat.model", resolvedModel,
                "models.thinking.roles.chat", Boolean.TRUE.equals(thinking))));
        return WorkflowModelFactory.routing(chatEnv, "chat", modelApiBase, modelApiKey, modelName,
                model -> genAiOwner == null ? model : genAiOwner.observe(model));
    }

    private java.util.function.Supplier<com.openjiuwen.core.foundation.llm.Model> effectiveChatModelSupplier() {
        if (chatModelSupplier != null) {
            return chatModelSupplier;
        }
        if ("agent".equals(executionMode) && !modelApiBase.isBlank() && !modelApiKey.isBlank() && !modelName.isBlank()) {
            chatModelSupplier = WorkflowModelFactory.configured(modelApiBase, modelApiKey, modelName, false,
                    model -> genAiOwner == null ? model : genAiOwner.observe(model));
            return chatModelSupplier;
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private final String modelApiBase;
    private final String modelApiKey;
    private final String modelName;
    /** 按同一会话保留待用户补充的财富筛选条件；类别选定后继续调用原工作流。 */
    private final Map<String, PendingWealthSelection> wealthSelectionSessions = new java.util.concurrent.ConcurrentHashMap<>();
    /** 多轮购买状态：账户追问与复述确认都不重新解析用户原文，只按会话推进。 */
    private final Map<String, PurchaseSession> purchaseSessions = new java.util.concurrent.ConcurrentHashMap<>();
    /** 已提交过的幂等键：同会话同参数重复确认不再产生第二笔演示订单（拒绝而非静默去重）。 */
    private final java.util.Set<String> submittedPurchaseKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 模拟转账同样必须先收集字段并展示待确认摘要，不能由模型直接调用工具。 */
    private final Map<String, TransferSession> transferSessions = new java.util.concurrent.ConcurrentHashMap<>();
    /** 工具调用前即占用演示转账键，避免同会话重复确认产生第二次副作用。 */
    private final java.util.Set<String> submittedTransferKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> completedTransferSessions = new java.util.concurrent.ConcurrentHashMap<>();
    private static final String CONFIRMATION_SEPARATOR = "\\h*(?:[,，;；]\\h*)?";
    private static final String CONFIRMATION_AMOUNT = "[0-9]+(?:\\.[0-9]+)?";

    private enum TransferStage { ASK_RECIPIENT, ASK_AMOUNT, ASK_CONFIRM }

    static final class TransferSession {
        String recipient;
        String amount;
        TransferStage stage;
        final boolean english;

        TransferSession(String recipient, String amount, boolean english) {
            this.recipient = recipient;
            this.amount = amount;
            this.english = english;
        }
    }

    private record TransferDetails(String recipient, String amount, boolean amountProvided,
            boolean amountInvalid) { }

    private enum PurchaseStage { ASK_ACCOUNT, ASK_CONFIRM }

    private record PendingWealthSelection(String query, boolean english) { }

    static final class PurchaseSession {
        final String product;
        final String amount;
        /** 前端按钮携带的稳定产品代码；缺失时提交前按名称复核。 */
        final String productCode;
        String accountLabel;
        String idempotencyKey;
        FundPurchaseSkill skill;
        FundPurchaseSkill.Offer offer;
        FundPurchaseSkill.Preview preview;
        volatile PurchaseStage stage = PurchaseStage.ASK_ACCOUNT;

        PurchaseSession(String product, String amount) {
            this(product, amount, null);
        }

        PurchaseSession(String product, String amount, String productCode) {
            this.product = product;
            this.amount = amount;
            this.productCode = productCode;
        }

        String trustedFlowId;

        PurchaseSession withIdempotencyKey(String key) {
            this.idempotencyKey = key;
            return this;
        }
    }

    /**
     * 提交前能力复核：确认通过后、生成幂等键与回执前重新解析产品并复核起购金额。
     *
     * <p>返回 null 表示可以提交；返回非空字符串表示复核失败，调用方必须摘除会话、
     * 不调用购买工具、不生成成功回执。</p>
     */
    static String recheckBeforeSubmit(PurchaseSession session) {
        if (session == null) {
            return "购买会话已失效，本次未提交。";
        }
        var resolution = BankWorkflowComponents.resolvePurchase(session.product, session.productCode);
        var withAmount = BankWorkflowComponents.applyAmount(resolution, session.amount);
        if (!withAmount.purchasable()) {
            String reason = withAmount.message() == null || withAmount.message().isBlank()
                    ? "产品当前不可购买。" : withAmount.message();
            return "购买前复核未通过：" + reason + " 本次未提交，也未生成回执。";
        }
        return null;
    }

    /**
     * 读取前端按钮携带的结构化产品身份：`productCodes` 数组优先，兼容单项 `productCode` 和手机端 `code`。
     * 代码不参与翻译，只作为稳定身份；名称仍用于展示。
     */
    static List<String> productCodesOf(Map<String, Object> payload) {
        if (payload == null) {
            return List.of();
        }
        var codes = new ArrayList<String>();
        Object raw = payload.get("productCodes");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text && !text.isBlank()) {
                    codes.add(text.trim());
                }
            }
        } else if (payload.get("productCode") instanceof String single && !single.isBlank()) {
            codes.add(single.trim());
        } else if (payload.get("code") instanceof String mobileCode && !mobileCode.isBlank()) {
            codes.add(mobileCode.trim());
        }
        return List.copyOf(codes);
    }

    private static final Pattern EXPLICIT_ACCOUNT_SELECTOR = Pattern.compile(
            "ACC_[A-Z0-9_-]+|(?:尾号|卡号|账户号|账号)\\s*[:：]?\\s*[0-9A-Z*]", Pattern.CASE_INSENSITIVE);

    private Execution executeRequest(String message, WorkflowRequestContext request, List<String> productCodes)
            throws Exception {
        if (layeredRouter == null || P10FixtureCatalog.matches(message)) return executeLegacyRequest(message, request, productCodes);
        try (var routingObservation = request.observationContext().makeCurrent()) {
        String sid = request.sessionId();
        var context = layeredContexts.getOrDefault(sid, new BankLayeredIntentRouter.Context(null, null, null, List.of()));
        PurchaseSession pendingPurchase = purchaseSessions.get(sid);
        boolean requestsHandoff = WorkflowHandoffIntent.requestsHandoff(message);
        // 购买会话进行中且本轮能确定性判定为槽位答复时，路由模型抖动（超时/畸形 JSON）不再让
        // 整轮"工作流执行失败"：落回确定性槽位处理——executePurchase 自带产品/金额/账户三重
        // 校验，isCancel 兜底取消语义；非槽位答复的失败照旧上抛。
        BankLayeredIntentRouter.Decision decision;
        try {
            decision = layeredRouter.route(message, context);
        } catch (RuntimeException routingFailure) {
            if (pendingPurchase != null && !requestsHandoff && isPendingPurchaseReply(message, pendingPurchase)) {
                decision = new BankLayeredIntentRouter.Decision("WEALTH",
                        BankLayeredIntentRouter.ContextDecision.FOLLOW,
                        new BankLayeredIntentRouter.Intent("WEALTH_PURCHASE", message));
            } else {
                throw routingFailure;
            }
        }
        Execution result;
        String rewritten = decision.intent().rewrittenInput();
        String intentName = decision.intent().name();
        boolean nonRequestServiceMention = !requestsHandoff && WorkflowHandoffIntent.mentionsService(message);
        boolean preservePurchase = pendingPurchase != null && nonRequestServiceMention;
        boolean pendingPurchaseReply = !requestsHandoff && pendingPurchase != null
                && isPendingPurchaseReply(message, pendingPurchase);
        if ("HUMAN_SERVICE".equals(intentName) || "TRANSFER_TO_HUMAN".equals(intentName)
                || (preservePurchase && "WEALTH_PURCHASE".equals(intentName)
                        && !pendingPurchaseReply && !isPurchaseIntent(message))) {
            intentName = "CHAT";
        }
        if (requestsHandoff) {
            purchaseSessions.remove(sid);
            result = new Execution("CHAT", HANDSHAKE_REPLY, "chat", List.of(), null);
        } else if (pendingPurchaseReply) {
            if (isCancel(message)
                    || (!nonRequestServiceMention && decision.contextDecision() == BankLayeredIntentRouter.ContextDecision.CANCEL)) {
                purchaseSessions.remove(sid);
                result = new Execution("wealth_purchase", "已取消本次购买，未提交任何扣款。",
                        "wealth_purchase", List.of(), null);
            } else {
                result = executePurchase(message, request, productCodes);
            }
        } else if (decision.intent().ambiguous()) {
            String choices = decision.intent().candidates().stream().map(name -> layeredIntentDescriptions.getOrDefault(name, name))
                    .map(description -> description.split("；", 2)[0].replaceFirst("^\\[[^]]*]\\s*", ""))
                    .collect(java.util.stream.Collectors.joining("、"));
            String question = "您希望办理哪类业务？请选择：" + choices + "。";
            result = new Execution("ROUTING_CLARIFICATION", question, "routing_clarification", List.of(), question);
        } else if (!decision.intent().belongsToDomain() || "UNKNOWN".equals(intentName) || "UNSUPPORTED".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            result = new Execution("UNSUPPORTED", UNSUPPORTED_GUIDANCE_REPLY, "unsupported", List.of(), null);
        } else if ("WEALTH_INTERPRET".equals(intentName) && decision.contextDecision() == BankLayeredIntentRouter.ContextDecision.CANCEL) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            result = new Execution("WEALTH_INTERPRET", "已取消本次产品解读。", "shared_product_knowledge", List.of(), null);
        } else if ("WEALTH_INTERPRET".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            var run = executeProductL2(rewritten, request);
            if (run.output() == null || run.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
                throw new WorkflowAgentHost.Failure("PRODUCT_WORKFLOW_NOT_COMPLETED");
            }
            result = new Execution("WEALTH_INTERPRET", render(run), "shared_product_knowledge", cardsFor(run),
                    ProductInterpretationL2Workflow.question(run.output().getResult()), java.util.Optional.empty(), knowledgeFrom(List.of(run)));
        } else if ("BILL_ACCOUNT_QUERY".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            sessionEntry(WorkflowSessionObservationSource.Role.L2,"BILL_ACCOUNT_QUERY");
            var tracer = graphTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow") : graphTracer.modelTracer();
            var run = AccountQueryL2Observation.handle(pipeline, request,
                    isEnglishWealthMessage(message) ? "en" : "zh-CN", tracer,
                    layeredLogProvider == null ? null : layeredLogProvider.get("bank-workflow.account"));
            result = new Execution("BILL_ACCOUNT_QUERY", render(run), "query_balance", cardsFor(run), null);
        } else if ("TRANSFER".equals(intentName)
                || "WEALTH_FILTER".equals(intentName) || "WEALTH_RECOMMEND".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            result = executeIndependentL2(message, rewritten, decision, request);
        } else if ("CHAT".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            // 天气与 Spring AI 侧对齐：闲聊域内固定话术拒答，不交给闲聊模型自由发挥。
            result = isWeather(message)
                    ? new Execution("CHAT", WEATHER_UNAVAILABLE_REPLY, "chat", List.of(), null)
                    : executeChat(message, context, request);
        } else if ("WEALTH_PURCHASE".equals(intentName)) {
            String purchaseInput = isPurchaseIntent(message) || pendingPurchase != null ? message : rewritten;
            Execution purchase = executePurchase(purchaseInput, request, productCodes);
            result = purchase != null ? purchase : new Execution("WEALTH_PURCHASE",
                    "请告诉我您想购买的产品名称和购买金额，例如「我要购买汇添富稳健债券，金额10000元」。",
                    "wealth_purchase", List.of(),
                    "请告诉我您想购买的产品名称和购买金额，例如「我要购买汇添富稳健债券，金额10000元」。");
        } else if ("WEALTH_PORTFOLIO_COMPARE".equals(intentName) || "ORCHESTRATION".equals(intentName)) {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            result = executeLegacyRequest(rewritten, request, productCodes, false, nonRequestServiceMention);
        } else {
            clearPurchaseOnNewIntent(sid, preservePurchase);
            result = new Execution("UNSUPPORTED", UNSUPPORTED_GUIDANCE_REPLY, "unsupported", List.of(), null);
        }
        var history = new java.util.ArrayList<>(context.history());
        history.add(message.substring(0, Math.min(2000, message.length())));
        history.add(result.summary().substring(0, Math.min(2000, result.summary().length())));
        if (history.size() > 20) history = new java.util.ArrayList<>(history.subList(history.size() - 20, history.size()));
        boolean pendingPurchaseActive = purchaseSessions.containsKey(sid);
        boolean preservePurchaseContext = preservePurchase && purchaseSessions.get(sid) == pendingPurchase
                && result.question() == null;
        String nextActiveIntent = result.question() == null || decision.intent().ambiguous()
                ? null : (pendingPurchaseActive ? "WEALTH_PURCHASE" : decision.intent().name());
        String nextDomain = pendingPurchaseActive ? "WEALTH" : decision.domain();
        layeredContexts.put(sid, new BankLayeredIntentRouter.Context(
                preservePurchaseContext ? "WEALTH_PURCHASE" : nextActiveIntent,
                nextDomain, preservePurchaseContext ? context.pendingQuestion() : result.question(), history));
        return result;
        }
    }

    private void clearPurchaseOnNewIntent(String sessionId, boolean preservePurchase) {
        if (!preservePurchase) {
            purchaseSessions.remove(sessionId);
        }
    }

    private Execution executeIndependentL2(String original, String rewritten, BankLayeredIntentRouter.Decision decision,
            WorkflowRequestContext request) throws Exception {
        String intent = decision.intent().name();
        sessionEntry(WorkflowSessionObservationSource.Role.L2,intent);
        var tracer = graphTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow") : graphTracer.modelTracer();
        var span = tracer.spanBuilder("L2-" + intent).setAttribute("agent.layer", "L2")
                .setAttribute("agent.name", intent).setAttribute("intent", intent).startSpan();
        try (var ignored = span.makeCurrent()) {
            var observedRequest = WorkflowAgentHost.requestAtActiveObservation(request);
            boolean cancel = decision.contextDecision() == BankLayeredIntentRouter.ContextDecision.CANCEL;
            if ("TRANSFER".equals(intent)) {
                // Confirmation comes only from the original user input, never an LLM rewrite.
                var action = TransferL2Service.decision(original, isTransferConfirmation(original), cancel);
                var reply = transferL2.handle(action == TransferL2Service.Decision.INPUT
                        ? rewritten : original, action, observedRequest);
                span.setAttribute("business.outcome", reply.status().name());
                if (reply.status() == TransferL2Service.Status.OUTCOME_UNKNOWN)
                    throw new WorkflowAgentHost.Failure("TRANSFER_OUTCOME_UNKNOWN");
                boolean waiting = java.util.Set.of(TransferL2Service.Status.ASK_RECIPIENT,
                        TransferL2Service.Status.ASK_AMOUNT, TransferL2Service.Status.ASK_CONFIRM).contains(reply.status());
                return new Execution(intent, reply.text(), "mock_transfer", reply.cards(), waiting ? reply.text() : null);
            }
            var action = switch (decision.contextDecision()) {
                case CANCEL -> WealthFilterL2Service.Decision.CANCEL;
                case FOLLOW -> WealthFilterL2Service.Decision.FOLLOW;
                case SWITCH -> WealthFilterL2Service.Decision.INPUT;
            };
            var reply = wealthFilterL2.handle(action == WealthFilterL2Service.Decision.INPUT
                    ? rewritten : original, action, observedRequest);
            span.setAttribute("business.outcome", reply.status().name());
            return new Execution(intent, reply.text(), "recommend_wealth", reply.cards(),
                    reply.status() == WealthFilterL2Service.Status.ASK_CLARIFY ? reply.text() : null);
        } catch (Exception failure) {
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "L2_EXECUTION_FAILED");
            throw failure;
        } finally { span.end(); }
    }

    private WorkflowBankHandler.Result executeProductL2(String input, WorkflowRequestContext request) throws Exception {
        sessionEntry(WorkflowSessionObservationSource.Role.L2,"WEALTH_INTERPRET");
        var tracer = graphTracer == null ? io.opentelemetry.api.OpenTelemetry.noop().getTracer("bank-workflow") : graphTracer.modelTracer();
        var span = tracer.spanBuilder("L2-WEALTH_INTERPRET").setAttribute("agent.layer", "L2")
                .setAttribute("agent.name", "WEALTH_INTERPRET").setAttribute("intent", "WEALTH_INTERPRET").startSpan();
        try (var scope = span.makeCurrent()) {
            return pipeline.handle(compiler, ProductInterpretationL2Workflow.plan(),
                    businessInput(BankWorkflowPlans.PRODUCT, input), WorkflowAgentHost.requestAtActiveObservation(request));
        } catch (Exception error) {
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "PRODUCT_WORKFLOW_FAILED");
            throw error;
        } finally { span.end(); }
    }

    private Execution executeLegacyRequest(String message, WorkflowRequestContext request, List<String> productCodes)
            throws Exception {
        boolean requestsHandoff = WorkflowHandoffIntent.requestsHandoff(message);
        return executeLegacyRequest(message, request, productCodes, requestsHandoff,
                !requestsHandoff && WorkflowHandoffIntent.mentionsService(message));
    }

    private Execution executeLegacyRequest(String message, WorkflowRequestContext request, List<String> productCodes,
            boolean requestsHandoff, boolean nonRequestServiceMention) throws Exception {
        if (readOnlyContext != null && WorkflowReadOnlyContext.asksForFirstRecommendation(message)) {
            return explainFirstRecommendation(message, request);
        }
        if (P10FixtureCatalog.matches(message)) {
            wealthSelectionSessions.remove(request.sessionId());
            boolean english = P10FixtureCatalog.ENGLISH_COMMAND.equals(message);
            var cards = P10FixtureCatalog.read(fixture, java.time.Clock.systemDefaultZone(), english);
            return new Execution("bank.wealth.catalog.readonly.v1",
                    english ? "Read-only wealth catalog" : "只读理财产品目录", "list_wealth_catalog", cards, null);
        }
        String planId = route(message);
        String agentQuery = message;
        Map<String, String> wealthFilters = null;
        String sid = request.sessionId();
        PendingWealthSelection pendingWealth = wealthSelectionSessions.get(sid);
        if (pendingWealth != null) {
            if (isCancel(message)) {
                wealthSelectionSessions.remove(sid, pendingWealth);
                return new Execution(BankWorkflowPlans.WEALTH, "已取消本次理财筛选。",
                        "recommend_wealth", List.of(), null);
            }
            if (planId != null && !BankWorkflowPlans.WEALTH.equals(planId)) {
                // 另一个明确业务意图接管会话时，丢弃未完成的只读筛选追问。
                wealthSelectionSessions.remove(sid, pendingWealth);
            } else if (needsRecommendationClarification(message)) {
                return wealthSelectionQuestion(pendingWealth.english());
            } else {
                wealthSelectionSessions.remove(sid, pendingWealth);
                planId = BankWorkflowPlans.WEALTH;
                agentQuery = pendingWealth.query() + "\n用户补充筛选条件：" + message;
                wealthFilters = recommendationWorkflowInputs(pendingWealth.query(), message);
            }
        } else if (BankWorkflowPlans.WEALTH.equals(planId)) {
            if (needsRecommendationClarification(message)) {
                boolean english = isEnglishWealthMessage(message);
                wealthSelectionSessions.put(sid, new PendingWealthSelection(message, english));
                return wealthSelectionQuestion(english);
            }
            wealthFilters = recommendationWorkflowInputs(message, null);
        }
        if (BankWorkflowPlans.BALANCE.equals(planId)
                && !purchaseSessions.containsKey(sid)
                && !isPurchaseIntent(message)
                && !isTransferIntent(message)
                && EXPLICIT_ACCOUNT_SELECTOR.matcher(message).find()) {
            throw new AccountQueryFailure("UNSUPPORTED_ACCOUNT", "演示模式仅支持已登记的账户别名");
        }
        // 人工客服请求与天气：与 Spring AI 侧对齐，均返回固定引导/拒答话术，不调用闲聊模型。
        if (requestsHandoff) {
            return new Execution("CHAT", HANDSHAKE_REPLY, "chat", List.of(), null);
        }
        if (isWeather(message)) {
            return new Execution("CHAT", WEATHER_UNAVAILABLE_REPLY, "chat", List.of(), null);
        }
        // 转账先走会话状态机：只有用户看到收款人与金额并明确确认后才触发本地 MOCK 工具。
        Execution transfer = executeTransfer(message, request);
        if (transfer != null) {
            return transfer;
        }
        if (isTransferHistory(message)) {
            return new Execution("CHAT", TRANSFER_HISTORY_REPLY, "chat", List.of(), null);
        }
        // 购买链是多轮状态机（账户追问 → 复述确认 → 提交），先于模型路由拦截；
        // 非购买意图且无挂起会话时返回 null，交回原有路由。
        PurchaseSession pendingPurchase = purchaseSessions.get(sid);
        boolean unrelatedToPurchase = nonRequestServiceMention && pendingPurchase != null
                && !isPurchaseIntent(message) && !isPendingPurchaseReply(message, pendingPurchase);
        Execution purchase = unrelatedToPurchase ? null : executePurchase(message, request, productCodes);
        if (purchase != null) {
            return purchase;
        }
        // 产品对比是确定能力（与 Spring AI 侧 WEALTH_PORTFOLIO_COMPARE 对齐），同样先于模型路由拦截。
        Execution compare = executeCompare(message, request, productCodes);
        if (compare != null) {
            return compare;
        }
        if (nonRequestServiceMention && planId == null && agentHost == null) {
            return executeChat(message, null, request);
        }
        if (agentHost != null) {
            if (needsTransferDetails(message)) {
                return new Execution("CHAT", TRANSFER_DETAILS_REPLY, "chat", List.of(), null);
            }
            try {
                var result = agentHost.execute(agentQuery, request, wealthFilters);
                result.runs().forEach(WorkflowBankChatController::requireAccountSuccess);
                return new Execution("workflow_readonly", result.summary(), "readonly_workflows",
                        result.runs().stream().flatMap(run -> cardsFor(run).stream()).distinct().toList(), null,
                        recommendationsFrom(result.runs()), knowledgeFrom(result.runs()));
            } catch (WorkflowAgentHost.Failure failure) {
                String code = failure.getMessage();
                // 裁定 2：输入未被演示支持（负控）、未调用业务工具或模型侧不可用时给可读引导，不把异常/5xx 当兜底结果。
                if ("DEMO_INPUT_UNSUPPORTED".equals(code) || "MODEL_UNAVAILABLE".equals(code)) {
                    return new Execution("CHAT", GUIDANCE_REPLY, "chat", List.of(), null);
                }
                if ("MODEL_NO_WORKFLOW_CALL".equals(code)) {
                    return new Execution("UNSUPPORTED", UNSUPPORTED_GUIDANCE_REPLY, "unsupported", List.of(), null);
                }
                throw failure;
            }
        }
        if (planId == null) throw new WorkflowAgentHost.Failure("OUT_OF_SCOPE");
        Map<String, Object> inputs = new LinkedHashMap<>(businessInput(planId, message));
        if (BankWorkflowPlans.WEALTH.equals(planId) && wealthFilters != null) {
            inputs.putAll(wealthFilters);
        }
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(planId), inputs, request);
        if (result.output() == null || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        requireAccountSuccess(result);
        return new Execution(planId, render(result), businessType(planId), cardsFor(result), null,
                recommendationsFrom(List.of(result)), knowledgeFrom(List.of(result)));
    }

    /** Called only by the durable confirmed COMPLETE sender; never reads client/ambient identities. */
    static void attachClientTiming(Map<String, Object> complete,
            com.mobilebank.contract.ClientTimingIssuer issuer, String sessionId, P05WireIdentity wire) {
        if (issuer == null || wire == null || !"COMPLETE".equals(complete.get("type"))
                || !"completed".equals(complete.get("outcome"))) return;
        String binding = issuer.issue(sessionId, wire.turnId(), wire.traceId());
        if (binding != null) complete.put("client_timing_binding", binding);
    }

    private static Map<String, Object> completeEvent(Execution result) {
        Map<String, Object> complete = event("COMPLETE", result.intent(), null, null, null);
        complete.put("streamingComplete", true); complete.put("terminal", true);
        complete.put("outcome", "completed"); complete.put("businessType", result.businessType());
        Map<String, Object> knowledge = com.mobilebank.contract.KnowledgeEvidence.project(result.knowledgeEvidence());
        if (knowledge != null) complete.put("knowledgeEvidence", knowledge);
        return complete;
    }

    private static Map<String, Object> knowledgeFrom(List<WorkflowBankHandler.Result> runs) {
        var products = runs.stream().filter(run -> BankWorkflowPlans.PRODUCT.equals(run.planId())).toList();
        if (products.size() != 1 || products.get(0).output() == null || products.get(0).output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) return null;
        Object value = products.get(0).output().getResult();
        if (value instanceof Map<?, ?> end && end.get("result") instanceof Map<?, ?> envelope
                && envelope.get("data") instanceof Map<?, ?> data && data.get("ragEvidence") instanceof Map<?, ?> evidence)
            return com.mobilebank.contract.KnowledgeEvidence.project(evidence);
        return null;
    }

    private java.util.Optional<List<String>> recommendationsFrom(List<WorkflowBankHandler.Result> runs) {
        if (readOnlyContext == null || fixture != null || P10BusinessFixture.current() != null) {
            return java.util.Optional.empty();
        }
        var recommendations = runs.stream().filter(run -> BankWorkflowPlans.WEALTH.equals(run.planId())).toList();
        return switch (recommendations.size()) {
            case 0 -> java.util.Optional.empty();
            case 1 -> WorkflowReadOnlyContext.recommendationCodes(recommendations.get(0));
            default -> java.util.Optional.of(List.of());
        };
    }

    private void rememberReadOnlyRecommendations(String sessionId, Execution result) {
        if (readOnlyContext == null || result.readonlyRecommendations().isEmpty()) {
            return;
        }
        try {
            readOnlyContext.remember(sessionId, result.readonlyRecommendations().get());
        } catch (RuntimeException unavailable) {
            LOG.warn("Workflow read-only recommendation context could not be stored");
        }
    }

    private Execution explainFirstRecommendation(String message, WorkflowRequestContext request) throws Exception {
        java.util.Optional<String> selected = java.util.Optional.empty();
        try {
            if (fixture == null && P10BusinessFixture.current() == null) {
                selected = readOnlyContext.firstCode(request.sessionId());
            }
        } catch (RuntimeException unavailable) {
            selected = java.util.Optional.empty();
        }
        if (selected.isEmpty()) {
            return new Execution("workflow_readonly", "没有可继续解读的本会话推荐，请先获取理财推荐。",
                    "read_only_context_unavailable", List.of(), null);
        }
        String plan = BankWorkflowPlans.PRODUCT;
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(plan),
                Map.of("product", selected.get(), "query", message), request);
        if (result.output() == null || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        return new Execution(plan, render(result), businessType(plan), cardsFor(result), null);
    }

    /** 购买入口：挂起会话优先，其次识别新的购买意图；返回 null 表示不属于购买链。 */
    private Execution executePurchase(String message, WorkflowRequestContext request, List<String> productCodes)
            throws Exception {
        String sid = request.sessionId();
        PurchaseSession pending = purchaseSessions.get(sid);
        if (pending != null) {
            if (isCancel(message)) {
                purchaseSessions.remove(sid);
                return new Execution("wealth_purchase", "已取消本次购买，未提交任何扣款。",
                        "wealth_purchase", List.of(), null);
            }
            if (pending.stage == PurchaseStage.ASK_ACCOUNT) {
                if (message != null && message.contains("余额") && !isPurchaseIntent(message)) {
                    purchaseSessions.remove(sid, pending);
                    return null;
                }
                var account = pending.offer.select(message);
                if (account == null) return purchaseTurn("ASK_ACCOUNT", pending, request);
                try {
                    pending.preview = pending.skill.preview(pending.offer, account);
                } catch (FundPurchaseSkill.Rejected rejected) {
                    purchaseSessions.remove(sid, pending);
                    return purchaseSkillRejection(rejected);
                }
                pending.accountLabel = account.label();
                pending.stage = PurchaseStage.ASK_CONFIRM;
                return purchaseSessions.get(sid) == pending ? purchaseTurn("CONFIRM", pending, request)
                        : notSubmitted("购买会话已失效，本次未提交。");
            }
            // 复述确认：在标准 SKILL Span（fund_purchase_confirmation）内完成确定性兜底与模型否决校验。
            var tracer = effectiveTracer();
            var active = io.opentelemetry.api.trace.Span.fromContext(io.opentelemetry.context.Context.current())
                    .getSpanContext().isValid()
                    ? io.opentelemetry.context.Context.current() : request.observationContext();
            var skillSpan = tracer.spanBuilder("skill:fund_purchase_confirmation")
                    .setParent(active)
                    .setAttribute("ai.span.kind", "SKILL")
                    .setAttribute("skill.name", "fund_purchase_confirmation")
                    .setAttribute("agent.layer", "L2")
                    .setAttribute("agent.name", "WEALTH_PURCHASE")
                    .setAttribute("intent", "WEALTH_PURCHASE")
                    .setAttribute("session.id", request.sessionId())
                    .setAttribute("input.turn.id", request.inputTurnId())
                    .setAttribute("system.key", request.systemKey())
                    .setAttribute("producer", request.producer())
                    .startSpan();
            WorkflowModelIo.write(skillSpan, "ai.io.prompt", WorkflowModelIo.ordinaryPayload(
                    "待确认交易：产品=" + pending.product + "，金额=" + pending.amount
                            + "元，扣款账户=" + pending.accountLabel + "\n[USER] " + message));
            String skillResponse = "UNCLEAR";
            String skillOutcome = "UNCLEAR";
            boolean proceedSubmit = false;
            String idempotencyKey = null;
            Execution confirmationOutcome;
            var skillMeters = WorkflowLifecycleMeters.activeOrNoop();
            long skillStartedNanos = System.nanoTime();
            skillMeters.recordSkillStarted("fund_purchase_confirmation");
            boolean skillSucceeded = false;
            try (var skillScope = skillSpan.makeCurrent()) {
                String deterministic = deterministicConfirmation(message, pending);
                if ("MISMATCH_AMOUNT".equals(deterministic)) {
                    skillOutcome = "MISMATCH_AMOUNT";
                    skillResponse = "复述的购买金额与待确认交易不一致，本次未提交。请按提示重新复述正确金额后再确认。";
                    confirmationOutcome = notSubmitted(skillResponse);
                } else if ("MISMATCH_ACCOUNT".equals(deterministic)) {
                    skillOutcome = "MISMATCH_ACCOUNT";
                    skillResponse = "复述的扣款账户尾号与本次选择的账户不一致，本次未提交。请重新选择账户并复述后确认。";
                    confirmationOutcome = notSubmitted(skillResponse);
                } else if ("ACCOUNT_UNOWNED".equals(deterministic)) {
                    skillOutcome = "ACCOUNT_UNOWNED";
                    skillResponse = "所选扣款账户不属于当前会话，本次未提交。请重新选择账户。";
                    confirmationOutcome = notSubmitted(skillResponse);
                } else if (!"CONFIRM".equals(deterministic)) {
                    skillOutcome = "UNCLEAR";
                    confirmationOutcome = purchaseTurn("CONFIRM", pending, request);
                    skillResponse = confirmationOutcome.summary();
                } else {
                    String verdict = judgeConfirmation(message, pending);
                    if ("CANCEL".equals(verdict)) {
                        purchaseSessions.remove(sid);
                        skillOutcome = "CANCEL";
                        skillResponse = "已取消本次购买，未提交任何扣款。";
                        confirmationOutcome = new Execution("wealth_purchase", skillResponse,
                                "wealth_purchase", List.of(), null);
                    } else {
                        // 提交前能力复核：确认通过后重新解析产品并复核起购金额；失败则不提交、不出回执。
                        String recheckFailure = recheckBeforeSubmit(pending);
                        if (recheckFailure != null) {
                            purchaseSessions.remove(sid);
                            skillOutcome = "RECHECK_FAILED";
                            skillResponse = recheckFailure;
                            confirmationOutcome = notSubmitted(recheckFailure);
                        } else {
                            // 订单身份：幂等键由会话 + 产品 + 金额 + 账户决定；同一键第二次确认不再提交。
                            idempotencyKey = purchaseIdempotencyKey(sid, pending);
                            if (!purchaseSessions.remove(sid, pending) || !submittedPurchaseKeys.add(idempotencyKey)) {
                                skillOutcome = "DUPLICATE";
                                skillResponse = "该笔购买已经提交，本次未重复扣款。如需再买一笔，请修改金额或重新选择产品。";
                                confirmationOutcome = new Execution("wealth_purchase", skillResponse,
                                        "wealth_purchase", List.of(), null);
                            } else {
                                skillOutcome = "CONFIRM";
                                skillResponse = "CONFIRM: product=" + pending.product
                                        + ", amount=" + pending.amount + ", account=" + pending.accountLabel;
                                proceedSubmit = true;
                                confirmationOutcome = null;
                            }
                        }
                    }
                }
                skillSpan.setAttribute("skill.outcome", skillOutcome);
                WorkflowModelIo.write(skillSpan, "ai.io.response", WorkflowModelIo.ordinaryPayload(skillResponse));
                skillSpan.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
                skillSucceeded = true;
            } catch (Exception failure) {
                skillSpan.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "CONFIRMATION_SKILL_FAILED");
                throw failure;
            } finally {
                long skillElapsedNanos = Math.max(0L, System.nanoTime() - skillStartedNanos);
                skillMeters.recordSkillExecution(
                        "fund_purchase_confirmation", skillSucceeded ? "success" : "error", skillElapsedNanos);
                skillSpan.end();
            }
            if (!proceedSubmit) {
                return confirmationOutcome;
            }
            // 原始复述确认胜出后已摘除会话。失败或结果未定时不再次调用提交。
            return purchaseTurn("SUBMIT", pending.withIdempotencyKey(idempotencyKey), request);
        }
        if (!isPurchaseIntent(message)) {
            return null;
        }
        String[] parsed = parsePurchase(message);
        if (parsed == null) {
            return null;
        }
        // 缺陷A修复：受理前先按推荐同源解析产品；稳定代码优先、名称仅在代码缺失时回退。
        // 解析不到/不可购买/名称歧义/低于起购价都返回可读终态，不向不存在的产品伪造受理回执。
        String productCode = productCodes.isEmpty() ? null : productCodes.get(0);
        var resolution = BankWorkflowComponents.resolvePurchase(parsed[0], productCode);
        var checked = BankWorkflowComponents.applyAmount(resolution, parsed[1]);
        if (!checked.purchasable()) {
            return new Execution("wealth_purchase", checked.message(), "wealth_purchase", List.of(), null);
        }
        try {
            var skill = FundPurchaseSkill.configured();
            var offer = skill.prepare(sid, checked.code(), checked.product(), parsed[1]);
            var created = new PurchaseSession(offer.product(), offer.amount().toPlainString(), offer.code());
            created.skill = skill;
            created.offer = offer;
            purchaseSessions.put(sid, created);
            Execution initial = purchaseTurn("ASK_ACCOUNT", created, request);
            if (purchaseFunnel != null && ownerRegistered && initial.question() != null) {
                created.trustedFlowId = purchaseFunnel.started(request.sessionId(), request.inputTurnId(), created.productCode);
            }
            return initial;
        } catch (FundPurchaseSkill.Rejected rejected) {
            return purchaseSkillRejection(rejected);
        }
    }

    /**
     * 产品对比入口：识别中英对比表达；前端按钮携带结构化代码时按代码对比，代码缺失才解析名称。
     * 两个产品解析不全时给可读引导而不是丢给模型兜底。
     */
    private Execution executeCompare(String message, WorkflowRequestContext request, List<String> productCodes)
            throws Exception {
        if (!isCompareIntent(message)) {
            return null;
        }
        List<String> refs;
        boolean truncated = false;
        if (!productCodes.isEmpty()) {
            if (productCodes.size() < 2) {
                return new Execution(BankWorkflowPlans.COMPARE,
                        "请选择两款要对比的产品后再试。", "compare_products", List.of(), null);
            }
            truncated = productCodes.size() > 2;
            refs = productCodes.subList(0, 2);
        } else {
            String[] products = parseCompareProducts(message);
            if (products == null) {
                return new Execution(BankWorkflowPlans.COMPARE,
                        "请告诉我两个要对比的产品，例如「对比一下稳利宝和汇添富」或「compare 稳利宝 and 汇添富」。",
                        "compare_products", List.of(), null);
            }
            refs = List.of(products[0], products[1]);
        }
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.COMPARE),
                Map.of("product1", refs.get(0), "product2", refs.get(1)), request);
        if (result.output() == null
                || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        String summary = render(result);
        if (truncated) {
            // 明确选择范围：一次最多对比两款，多的不静默丢弃也不假装已全部覆盖。
            summary = "（一次最多对比两款，已取前两款）\n" + summary;
        }
        return new Execution(BankWorkflowPlans.COMPARE, summary, "compare_products",
                cardsFrom(result.output().getResult()), null);
    }

    private Execution purchaseTurn(String stage, PurchaseSession session, WorkflowRequestContext request)
            throws Exception {
        var inputs = new LinkedHashMap<String, Object>();
        inputs.put("stage", stage);
        inputs.put("product", session.product);
        inputs.put("amount", session.amount);
        inputs.put("accountLabel", session.accountLabel == null ? "" : session.accountLabel);
        inputs.put("idempotencyKey", session.idempotencyKey == null ? "" : session.idempotencyKey);
        if ("ASK_ACCOUNT".equals(stage)) {
            var accounts = new StringBuilder("请选择扣款账户：").append('\n');
            for (int index = 0; index < session.offer.accounts().size(); index++) {
                accounts.append(index + 1).append(". ").append(session.offer.accounts().get(index).label()).append('\n');
            }
            inputs.put("accountQuestion", accounts.toString().stripTrailing());
        } else {
            inputs.put("accountQuestion", "");
        }
        var purchaseCompiler = compiler;
        if ("SUBMIT".equals(stage)) {
            purchaseCompiler = new WorkflowPlanCompiler(toolName -> BankWorkflowPlans.PURCHASE_TOOL.equals(toolName)
                    ? BankWorkflowPurchaseTool.shared(session.skill, session.preview, request.sessionId(), session.idempotencyKey)
                    : null);
        }
        var result = pipeline.handle(purchaseCompiler, BankWorkflowPlans.require(BankWorkflowPlans.PURCHASE), inputs, request);
        if (result.output() == null
                || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        Object value = result.output().getResult();
        String question = questionOf(value);
        if (purchaseFunnel != null && ownerRegistered && "SUBMIT".equals(stage)
                && value instanceof Map<?, ?> output && output.get("result") instanceof Map<?, ?> envelope
                && envelope.get("data") instanceof Map<?, ?> receipt && "COMPLETED".equals(receipt.get("status"))
                && receipt.get("purchaseId") instanceof String orderId && !orderId.isBlank()) {
            purchaseFunnel.accepted(request.sessionId(), request.inputTurnId(), session.productCode,
                    session.trustedFlowId, orderId);
        }
        if (question != null) {
            return new Execution("wealth_purchase", question, "wealth_purchase", List.of(), question);
        }
        return new Execution("wealth_purchase", render(result), "wealth_purchase", cardsFrom(value), null);
    }

    private Execution purchaseSkillRejection(FundPurchaseSkill.Rejected rejected) {
        return notSubmitted(switch (rejected.getMessage()) {
            case "PURCHASE_CUSTOMER_INELIGIBLE" -> "客户资格或购买协议校验未通过，本次未提交。";
            case "PURCHASE_RISK_ASSESSMENT_UNAVAILABLE" -> "风险评估缺失或已过期，本次未提交。";
            case "PURCHASE_SUITABILITY_REJECTED" -> "产品风险与当前风险评估不匹配，本次未提交。";
            case "PURCHASE_FUND_NOT_ON_SALE" -> "产品当前不可购买，本次未提交。";
            case "PURCHASE_FUND_UNRESOLVED" -> "未在当前基金购买目录找到唯一产品，本次未提交。";
            case "PURCHASE_AMOUNT_INVALID" -> "金额不符合基金购买规则，本次未提交。";
            case "PURCHASE_AMOUNT_OR_BALANCE_INVALID" -> "金额或账户余额不满足购买条件，本次未提交。";
            case "PURCHASE_ACCOUNT_UNAVAILABLE", "PURCHASE_NO_ACCOUNT" -> "扣款账户不可用，本次未提交。";
            default -> "基金购买服务暂不可用，本次未提交。";
        });
    }

    /** 从任意分支的 end 结果里取出 question；账户追问与复述确认共用同一出口。 */
    private static String questionOf(Object node) {
        if (node instanceof Map<?, ?> map) {
            if (map.get("question") instanceof String question && !question.isBlank()) {
                return question;
            }
            for (Object child : map.values()) {
                String question = questionOf(child);
                if (question != null) {
                    return question;
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object child : list) {
                String question = questionOf(child);
                if (question != null) {
                    return question;
                }
            }
        }
        return null;
    }

    private static boolean isPurchaseIntent(String message) {
        String text = message == null ? "" : message;
        return text.contains("购买") || text.contains("买入");
    }

    /**
     * 转账多轮对话：收集收款人、金额后先回显确认摘要，只有明确确认才运行 execute_transfer。
     * 余额、推荐等仍走配置的真实模型路径；此状态机只保护 MOCK 转账工具的调用边界。
     */
    private Execution executeTransfer(String message, WorkflowRequestContext request) throws Exception {
        String sid = request.sessionId();
        TransferSession pending = transferSessions.get(sid);
        if (pending == null && completedTransferSessions.containsKey(sid) && isTransferConfirmation(message)) {
            return new Execution(BankWorkflowPlans.TRANSFER,
                    Boolean.TRUE.equals(completedTransferSessions.get(sid)) ? "This demo transfer was already submitted."
                            : "本会话的模拟转账已提交，未重复调用转账工具。",
                    "execute_transfer", List.of(), null);
        }
        if (pending != null && isTransferHistory(message) && !isTransferCancel(message)) {
            // 用户在待确认期间切换到记录查询，关闭待确认状态并交回只读历史提示。
            transferSessions.remove(sid, pending);
            return null;
        }
        if (pending != null && isOtherBankIntent(message)) {
            transferSessions.remove(sid, pending);
            pending = null;
        }
        if (pending != null) {
            if (isTransferCancel(message)) {
                transferSessions.remove(sid, pending);
                return new Execution(BankWorkflowPlans.TRANSFER,
                        pending.english ? "Transfer cancelled. No transfer tool was called."
                                : "已取消本次模拟转账，未调用转账工具。",
                        "execute_transfer", List.of(), null);
            }
            if (pending.stage == TransferStage.ASK_CONFIRM && isTransferConfirmation(message)) {
                String key = transferIdempotencyKey(sid, pending);
                transferSessions.remove(sid, pending);
                if (!submittedTransferKeys.add(key)) {
                    return new Execution(BankWorkflowPlans.TRANSFER,
                            pending.english ? "This demo transfer was already submitted; it was not repeated."
                                    : "该笔模拟转账已提交，本次未重复调用转账工具。",
                            "execute_transfer", List.of(), null);
                }
                Execution result = executeTransferTool(pending, request);
                completedTransferSessions.put(sid, pending.english);
                return result;
            }

            TransferDetails details = parseTransferDetails(message,
                    pending.stage == TransferStage.ASK_RECIPIENT);
            if (details.recipient() != null) {
                pending.recipient = details.recipient();
            }
            if (details.amountProvided()) {
                // 无效的新金额会清掉旧值，避免用户在确认阶段输入 0 后仍误用旧金额。
                pending.amount = details.amountInvalid() ? null : details.amount();
            }
            return transferQuestion(pending);
        }
        if (isTransferHistory(message) || !isTransferIntent(message)) {
            return null;
        }

        TransferDetails details = parseTransferDetails(message, false);
        TransferSession created = new TransferSession(details.recipient(),
                details.amountInvalid() ? null : details.amount(), isEnglishTransferRequest(message));
        completedTransferSessions.remove(sid);
        transferSessions.put(sid, created);
        return transferQuestion(created);
    }

    private Execution transferQuestion(TransferSession session) {
        String question;
        if (session.recipient == null || session.recipient.isBlank()) {
            session.stage = TransferStage.ASK_RECIPIENT;
            question = session.english
                    ? "Who would you like to transfer to? Choose a saved recipient or enter a name."
                    : "请问您要转给谁？可以选择预置收款人，也可以输入姓名。";
        } else if (session.amount == null || session.amount.isBlank()) {
            session.stage = TransferStage.ASK_AMOUNT;
            question = session.english
                    ? "How much would you like to transfer? Enter a positive CNY amount."
                    : "转账金额是多少？请输入正数金额。";
        } else {
            session.stage = TransferStage.ASK_CONFIRM;
            question = session.english
                    ? "Please confirm this demo transfer:\nRecipient: " + session.recipient
                            + "\nTransfer amount: CNY " + session.amount
                            + "\nReply Confirm or Cancel."
                    : "请确认本次模拟转账：\n收款人：" + session.recipient
                            + "\n转账金额：CNY " + session.amount
                            + "\n请回复“确认”或“取消”。";
        }
        return new Execution(BankWorkflowPlans.TRANSFER, question,
                "execute_transfer", List.of(), question);
    }

    private Execution executeTransferTool(TransferSession session, WorkflowRequestContext request)
            throws Exception {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("recipient", session.recipient);
        // validate_transfer parses the UI's amount text and passes a Number to execute_transfer.
        inputs.put("amount", session.amount);
        var result = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.TRANSFER),
                inputs, request);
        if (result.output() == null
                || result.output().getState() != com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED) {
            throw new WorkflowAgentHost.Failure("WORKFLOW_NOT_COMPLETED");
        }
        Object value = result.output().getResult();
        return new Execution(BankWorkflowPlans.TRANSFER, render(result),
                "execute_transfer", cardsFrom(value), null);
    }

    static String transferIdempotencyKey(String sessionId, TransferSession session) {
        return sessionId + "|" + session.recipient + "|" + session.amount;
    }

    private static boolean isOtherBankIntent(String message) {
        String text = message == null ? "" : message;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        if (isPurchaseIntent(text) || isCompareIntent(text)) return true;
        if (BankWorkflowPlans.BALANCE.equals(route(text))
                || BankWorkflowPlans.WEALTH.equals(route(text))
                || BankWorkflowPlans.PRODUCT.equals(route(text))) return true;
        return lower.contains("balance") || lower.contains("recommend")
                || lower.contains("wealth product") || lower.contains("explain product");
    }

    private static boolean isEnglishTransferRequest(String message) {
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("transfer");
    }

    private static boolean isTransferIntent(String message) {
        if (message == null || message.isBlank()) return false;
        String text = message.toLowerCase(java.util.Locale.ROOT);
        return text.contains("转账") || text.contains("汇款") || text.contains("transfer");
    }

    private static boolean isTransferConfirmation(String message) {
        if (message == null) return false;
        String normalized = message.strip().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s，,。.!！?？]+", " ").trim();
        return java.util.Set.of("确认", "确认转账", "同意", "提交", "confirm", "confirm transfer",
                "yes confirm", "yes", "proceed").contains(normalized);
    }

    private static boolean isTransferCancel(String message) {
        if (message == null) return false;
        String normalized = message.strip().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s，,。.!！?？]+", " ").trim();
        return normalized.contains("取消") || normalized.contains("不要转") || normalized.contains("停止转账")
                || java.util.Set.of("cancel", "cancel transfer", "cancel my transfer",
                        "cancel my most recent transfer", "stop", "stop transfer", "no", "no transfer")
                        .contains(normalized);
    }

    private static TransferDetails parseTransferDetails(String message, boolean allowBareRecipient) {
        String text = message == null ? "" : message.strip();
        String recipient = firstGroup(text, "(?i)(?:收款人|收款方)\\s*(?:是|为|[:：])?\\s*([^，,。；;\\s]+)");
        if (recipient == null) {
            recipient = firstGroup(text,
                    "(?:转账给|汇款给|转给|给)\\s*([\\p{IsHan}A-Za-z0-9_.·*\\-]+?)(?=(?:转账|汇款|转|[0-9]|元|人民币|[，,。；;\\s]|$))");
        }
        if (recipient == null) {
            recipient = firstGroup(text,
                    "(?i)\\b(?:recipient(?:\\s+is)?|to)\\s+(?!transfer\\b)([\\p{L}][\\p{L}\\p{N}'._-]*(?:\\s+[\\p{L}][\\p{L}\\p{N}'._-]*)?)");
        }
        if (recipient == null && allowBareRecipient && isBareTransferRecipient(text)) {
            recipient = text;
        }

        java.util.regex.Matcher amountMatcher = java.util.regex.Pattern
                .compile("(?<![A-Za-z\\d])([+-]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?![A-Za-z\\d])")
                .matcher(text);
        boolean amountProvided = amountMatcher.find();
        String amount = null;
        if (amountProvided) {
            try {
                java.math.BigDecimal parsed = new java.math.BigDecimal(amountMatcher.group(1).replace(",", ""));
                if (parsed.signum() > 0 && parsed.scale() <= 2) {
                    amount = parsed.setScale(2).toPlainString();
                }
            } catch (NumberFormatException ignored) {
                // Keep invalid amounts distinct from omitted amounts and ask again without calling a tool.
            }
        }
        return new TransferDetails(cleanRecipient(recipient), amount, amountProvided,
                amountProvided && amount == null);
    }

    private static String firstGroup(String text, String regex) {
        var matcher = java.util.regex.Pattern.compile(regex).matcher(text);
        return matcher.find() ? matcher.group(1).strip() : null;
    }

    private static String cleanRecipient(String value) {
        if (value == null) return null;
        String cleaned = value.strip().replaceAll("[，,。；;]+$", "");
        return cleaned.isBlank() || cleaned.length() > 40 ? null : cleaned;
    }

    private static boolean isBareTransferRecipient(String text) {
        if (text == null || text.isBlank()) return false;
        String normalized = text.strip();
        if (java.util.Set.of("确认", "取消", "confirm", "cancel", "transfer", "money").contains(
                normalized.toLowerCase(java.util.Locale.ROOT))) return false;
        return normalized.matches("[\\p{IsHan}]{2,16}|[A-Za-z][A-Za-z0-9.'-]{0,39}");
    }

    /** 对比意图：中文「对比/比较」，英文 compare/comparison/versus/vs（按钮文案与自然语言都覆盖）。 */
    static boolean isCompareIntent(String message) {
        String text = message == null ? "" : message;
        if (text.contains("对比") || text.contains("比较")) {
            return true;
        }
        return java.util.regex.Pattern
                .compile("(?i)(^|[^a-z])(compare|comparison|versus|vs)([^a-z]|$)")
                .matcher(text).find();
    }

    /** 从「对比一下A和B」/「compare A and B」/「A vs B」抽取两个产品名；抽不出时返回 null。 */
    static String[] parseCompareProducts(String message) {
        String text = message == null ? "" : message.replaceAll("[，,。！？!?]", "").trim();
        var chinese = java.util.regex.Pattern
                .compile("(?:对比|比较)(?:一下|下)?[：:]?\\s*(.+?)\\s*(?:和|与|跟|及|vs|VS)\\s*(.+?)\\s*$")
                .matcher(text);
        if (chinese.find()) {
            return pair(chinese.group(1), chinese.group(2));
        }
        var english = java.util.regex.Pattern
                .compile("(?i)(?:compare|comparison\\s+of)\\s+(.+?)\\s+(?:and|with|vs\\.?|versus)\\s+(.+?)$")
                .matcher(text);
        if (english.find()) {
            return pair(english.group(1), english.group(2));
        }
        var versus = java.util.regex.Pattern
                .compile("(?i)(.+?)\\s+(?:vs\\.?|versus)\\s+(.+?)$")
                .matcher(text);
        if (versus.find()) {
            return pair(versus.group(1), versus.group(2));
        }
        return null;
    }

    private static String[] pair(String rawFirst, String rawSecond) {
        String first = cleanProductName(rawFirst);
        String second = cleanProductName(rawSecond);
        if (first.isBlank() || second.isBlank()) {
            return null;
        }
        return new String[] {first, second};
    }

    private static String cleanProductName(String raw) {
        String name = raw == null ? "" : raw.trim();
        for (String prefix : List.of("一下", "这两款", "两款", "这几款", "这两个", "帮我",
                "the", "these two", "please compare", "compare", "please")) {
            if (name.regionMatches(true, 0, prefix, 0, prefix.length()) && name.length() > prefix.length()) {
                name = name.substring(prefix.length()).trim();
            }
        }
        for (String suffix : List.of("这两款", "两款", "这两个", "这几款", "的产品", "产品", "吧", "呢",
                "please", "products", "funds", "for me")) {
            if (name.regionMatches(true, name.length() - suffix.length(), suffix, 0, suffix.length())
                    && name.length() > suffix.length()) {
                name = name.substring(0, name.length() - suffix.length()).trim();
            }
        }
        return name;
    }

    private static boolean isCancel(String message) {
        String text = message == null ? "" : message;
        if (WorkflowHandoffIntent.mentionsService(text)) {
            text = WorkflowHandoffIntent.withoutChineseNonRequests(text);
        }
        return text.contains("取消") || text.contains("不要了") || text.contains("不买了");
    }

    /** 卡片消息形如「我要购买稳利宝，金额10000元」；解析不到产品与金额时交回原有路由。 */
    static String[] parsePurchase(String message) {
        String text = message == null ? "" : message;
        String product = null;
        var productMatch = java.util.regex.Pattern
                .compile("(?:购买|买入)\\s*[：:]?\\s*([^，,。；;\\s]{2,})").matcher(text);
        if (productMatch.find()) {
            product = productMatch.group(1);
        }
        String amount = null;
        var yuan = java.util.regex.Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(万)?\\s*元").matcher(text);
        if (yuan.find()) {
            var value = new java.math.BigDecimal(yuan.group(1));
            if ("万".equals(yuan.group(2))) {
                value = value.multiply(java.math.BigDecimal.valueOf(10000));
            }
            amount = value.stripTrailingZeros().toPlainString();
        } else {
            var digit = java.util.regex.Pattern.compile("金额\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(text);
            if (digit.find()) {
                amount = new java.math.BigDecimal(digit.group(1)).stripTrailingZeros().toPlainString();
            }
        }
        if (product == null || product.isBlank() || amount == null) {
            return null;
        }
        return new String[] {product, amount};
    }

    /**
     * 五项确定性兜底中的四项（账户归属、金额一致性、账户尾号一致性、确认词表授权）。
     * 只做字符串/数值比对，不调用模型；返回 CONFIRM / UNCLEAR / MISMATCH_AMOUNT /
     * MISMATCH_ACCOUNT / ACCOUNT_UNOWNED。词表外输入一律 UNCLEAR，不得当作确认。
     */
    static String deterministicConfirmation(String message, PurchaseSession session) {
        if (session.offer == null ? !BankWorkflowComponents.knownAccountLabel(session.accountLabel)
                : session.preview == null || !session.preview.account.label().equals(session.accountLabel)) {
            return "ACCOUNT_UNOWNED";
        }
        var confirmation = parsePurchaseRestatement(message == null ? "" : message.strip(), session);
        if (confirmation == null || session.offer != null
                && (!confirmation.productPresent() || confirmation.amount() == null || confirmation.last4() == null)) {
            return "UNCLEAR";
        }
        String restatedAmount = confirmation.amount();
        if (restatedAmount != null) {
            var amount = new java.math.BigDecimal(restatedAmount);
            if (confirmation.tenThousand()) {
                amount = amount.scaleByPowerOfTen(4);
            }
            if (amount.compareTo(new java.math.BigDecimal(session.amount)) != 0) {
                return "MISMATCH_AMOUNT";
            }
        }
        String restatedLast4 = confirmation.last4();
        String expectedLast4 = session.preview == null ? BankWorkflowComponents.accountLast4(session.accountLabel)
                : session.preview.account.last4();
        if (restatedLast4 != null && expectedLast4 != null && !restatedLast4.equals(expectedLast4)) {
            return "MISMATCH_ACCOUNT";
        }
        return "CONFIRM";
    }

    private record PurchaseRestatement(String amount, boolean tenThousand, String last4, boolean productPresent) { }

    private static PurchaseRestatement parsePurchaseRestatement(String text, PurchaseSession session) {
        var explicit = purchaseConfirmationPattern(session).matcher(text);
        if (explicit.matches()) {
            return new PurchaseRestatement(explicit.group("amount"), explicit.group("tenThousand") != null,
                    explicit.group("last4"), explicit.group("reviewedProduct") != null);
        }

        // The shared mobile card restates all three fields without the free-text confirmation prefix.
        String name = session.product.replaceAll("[（(][^）)]*[）)]", "").replaceAll("(?U)\\s+", " ").strip();
        if (name.isEmpty()) {
            return null;
        }
        var chineseCard = Pattern.compile(Pattern.quote(name.replace(" ", ""))
                + "\\h*[,，]\\h*购买\\h*(" + CONFIRMATION_AMOUNT + ")\\h*元\\h*[,，]\\h*(?:扣款账户)?尾号\\h*\\**([0-9]{4})").matcher(text);
        if (chineseCard.matches()) {
            return new PurchaseRestatement(chineseCard.group(1), false, chineseCard.group(2), true);
        }
        String englishProduct = Pattern.quote(name);
        if (session.productCode != null && !session.productCode.isBlank()) {
            englishProduct = "(?:" + englishProduct + "|" + Pattern.quote("fund " + session.productCode) + ")";
        }
        var englishCard = Pattern.compile("Buy " + englishProduct + " for CNY (" + CONFIRMATION_AMOUNT
                + "), debit account ending ([0-9]{4})").matcher(text);
        return englishCard.matches() ? new PurchaseRestatement(englishCard.group(1), false, englishCard.group(2), true) : null;
    }

    /** 只接受完整肯定指令及所选订单的可选复述，避免截取否定或条件句中的确认词。 */
    private static Pattern purchaseConfirmationPattern(PurchaseSession session) {
        String product = Pattern.quote(session.product);
        if (session.productCode != null && !session.productCode.isBlank()) {
            product = "(?:" + product + "|" + Pattern.quote(session.productCode) + ")";
        }
        return Pattern.compile("(?:我\\h*)?(?:确认|确定|同意|提交)(?:\\h*(?:购买|买入|提交(?:购买)?))?"
                + "(?:" + CONFIRMATION_SEPARATOR + "(?:(?:产品名称|产品|基金)\\h*[:：]?\\h*)?(?<reviewedProduct>" + product + "))?"
                + "(?:" + CONFIRMATION_SEPARATOR + "(?:(?:购买金额|金额)\\h*[:：]?\\h*)?"
                + "(?<amount>" + CONFIRMATION_AMOUNT + ")\\h*(?<tenThousand>万)?\\h*(?:元|块))?"
                + "(?:" + CONFIRMATION_SEPARATOR + "(?:扣款账户\\h*)?尾号\\h*[:：]?\\h*\\**(?<last4>[0-9]{4}))?"
                + "\\h*[。.!！]?");
    }

    /** 订单身份：会话 + 产品 + 金额 + 账户；同键重复提交被拒绝，订单号由工具按此键派生。 */
    static String purchaseIdempotencyKey(String sessionId, PurchaseSession session) {
        return sessionId + "|" + session.product + "|" + session.amount + "|"
                + (session.accountLabel == null ? "" : session.accountLabel);
    }

    private Execution notSubmitted(String summary) {
        return new Execution("wealth_purchase", summary, "wealth_purchase", List.of(), null);
    }

    /**
     * 复述确认的模型判定（与 Spring confirmationSkill 同口径）。它只作为额外否决票：
     * 确定性门通过后模型仍可取消，但模型不能单独放行；不可用或不可解析时返回 UNCLEAR，不影响确定性门。
     */
    private String judgeConfirmation(String message, PurchaseSession session) {
        if (modelApiBase.isBlank() || modelApiKey.isBlank() || modelName.isBlank()) {
            return "UNCLEAR";
        }
        try {
            String body = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
                    "model", modelName,
                    "temperature", 0,
                    "messages", List.of(
                            Map.of("role", "system", "content",
                                    "你是银行交易确认校验器。判断用户回复是否明确确认提交这笔理财购买："
                                            + "若复述的产品、金额、扣款账户尾号与待确认交易一致且表达确认，输出 {\"verdict\":\"CONFIRM\"}；"
                                            + "若明确取消，输出 {\"verdict\":\"CANCEL\"}；其余情况输出 {\"verdict\":\"UNCLEAR\"}。只输出 JSON。"),
                            Map.of("role", "user", "content",
                                    "待确认交易：产品=" + session.product + "，金额=" + session.amount
                                            + "元，扣款账户=" + session.accountLabel + "。用户回复：" + message))));
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(modelApiBase.replaceAll("/+$", "") + "/chat/completions"))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + modelApiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var response = java.net.http.HttpClient.newHttpClient()
                    .send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return "UNCLEAR";
            }
            String content = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body())
                    .path("choices").path(0).path("message").path("content").asText("");
            int start = content.indexOf('{');
            int end = content.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return "UNCLEAR";
            }
            String verdict = new com.fasterxml.jackson.databind.ObjectMapper().readTree(content.substring(start, end + 1))
                    .path("verdict").asText("");
            return "CONFIRM".equals(verdict) || "CANCEL".equals(verdict) ? verdict : "UNCLEAR";
        } catch (Exception unavailable) {
            LOG.warn("purchase.confirmation.unavailable type={}", unavailable.getClass().getSimpleName());
            return "UNCLEAR";
        }
    }

    private static boolean isPendingPurchaseReply(String message, PurchaseSession pending) {
        if (message == null || message.isBlank() || pending == null) {
            return false;
        }
        if (isCancel(message)) {
            return true;
        }
        if (message.contains("余额") || message.contains("账单") || message.contains("流水")
                || message.contains("转账") || message.contains("推荐") || message.contains("解读")
                || message.contains("对比") || isWeather(message) || WorkflowHandoffIntent.requestsHandoff(message)) {
            return false;
        }
        if (pending.stage == PurchaseStage.ASK_ACCOUNT) {
            return (pending.offer == null ? BankWorkflowComponents.matchAccount(message) != null
                    : pending.offer.select(message) != null)
                    || message.contains("尾号") || message.contains("卡号")
                    || message.contains("扣款账户") || message.contains("储蓄卡")
                    || message.contains("理财户") || message.contains("信用卡");
        }
        if (!"UNCLEAR".equals(deterministicConfirmation(message, pending))) {
            return true;
        }
        return isPurchaseIntent(message) || message.contains("确认") || message.contains("确定")
                || message.contains("同意") || message.contains("提交")
                || message.contains("尾号") || message.contains("扣款账户")
                || message.contains("debit account");
    }

    private Execution executeChat(String message, BankLayeredIntentRouter.Context context,
            WorkflowRequestContext request) throws Exception {
        var supplier = effectiveChatModelSupplier();
        if (supplier == null) {
            return new Execution("CHAT", isWeather(message) ? WEATHER_REPLY : CHAT_FALLBACK_REPLY,
                    "chat", List.of(), null);
        }
        var messages = new ArrayList<com.openjiuwen.core.foundation.llm.schema.BaseMessage>();
        messages.add(new com.openjiuwen.core.foundation.llm.schema.SystemMessage(CHAT_SYSTEM_PROMPT));
        if (context != null && !context.history().isEmpty()) {
            var history = context.history();
            for (int i = 0; i < history.size(); i++) {
                String text = history.get(i);
                messages.add(i % 2 == 0
                        ? new com.openjiuwen.core.foundation.llm.schema.UserMessage(text)
                        : com.openjiuwen.core.foundation.llm.schema.AssistantMessage.builder().content(text).build());
            }
        }
        messages.add(new com.openjiuwen.core.foundation.llm.schema.UserMessage(message));
        var tracer = effectiveTracer();
        var parent = io.opentelemetry.api.trace.Span.fromContext(io.opentelemetry.context.Context.current())
                .getSpanContext().isValid()
                ? io.opentelemetry.context.Context.current() : request.observationContext();
        var span = tracer.spanBuilder("L1-ChatService")
                .setParent(parent)
                .setAttribute("ai.span.kind", "GEN_AI")
                .setAttribute("gen_ai.operation.name", "chat")
                .setAttribute("agent.layer", "L1")
                .setAttribute("agent.name", "ChatService")
                .setAttribute("intent", "CHAT")
                .setAttribute("session.id", request.sessionId())
                .setAttribute("input.turn.id", request.inputTurnId())
                .setAttribute("system.key", request.systemKey())
                .setAttribute("producer", request.producer())
                .startSpan();
        try (var scope = span.makeCurrent()) {
            var model = java.util.Objects.requireNonNull(supplier.get(), "chatModel");
            WorkflowModelObservation.request(span, model, messages);
            try {
            var response = ProductModelCall.invoke(model, messages, java.time.Duration.ofSeconds(60));
            WorkflowModelObservation.response(span, response);
            String reply = response == null || response.getContentAsString() == null
                    ? "" : response.getContentAsString().strip();
            if (reply.isBlank()) {
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "CHAT_EMPTY_RESPONSE");
                return new Execution("CHAT", isWeather(message) ? WEATHER_REPLY : CHAT_FALLBACK_REPLY,
                        "chat", List.of(), null);
            }
            span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
            return new Execution("CHAT", reply, "chat", List.of(), null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                WorkflowModelObservation.error(model, interrupted);
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "CHAT_INTERRUPTED");
                throw interrupted;
            } catch (Exception unavailable) {
                WorkflowModelObservation.error(model, unavailable);
                LOG.warn("chat.model.unavailable type={}", unavailable.getClass().getSimpleName());
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "CHAT_MODEL_UNAVAILABLE");
                return new Execution("CHAT", isWeather(message) ? WEATHER_REPLY : CHAT_FALLBACK_REPLY,
                        "chat", List.of(), null);
            }
        } finally {
            span.end();
        }
    }

    static final String CHAT_SYSTEM_PROMPT = """
            你是一个专业的手机银行助手。你的能力包括:
            1. 闲聊: 与用户自然对话（如天气、问候等日常话题友好回应，并适度引导银行服务）
            2. 银行知识FAQ: 回答银行业务相关问题，如:
               - 解释概念: "什么是风险等级"、"什么是理财产品"、"什么是账单周期"
               - 说明流程: "怎么转账"、"如何查询账单"
               - 通用咨询: "理财有风险吗"、"活期和定期有什么区别"
            3. 引导: 当用户表达具体操作需求时，引导他们使用对应功能

            回答原则:
            - 简洁专业，不超过3句话
            - 涉及具体操作时，引导用户直接说出需求(如"您可以说'帮我转账'")
            - 不确定的信息不要编造，建议用户咨询客服
            """;

    static final String CHAT_FALLBACK_REPLY =
            "您好，我是手机银行助手，当前对话服务暂时繁忙。您可以直接查询余额、筛选理财产品、解读产品或办理模拟转账。";

    static final String UNSUPPORTED_GUIDANCE_REPLY =
            "当前演示暂不支持该业务场景。您可以体验以下功能：查询账户余额、筛选与推荐理财产品、"
                    + "解读具体理财产品（如稳利宝、汇添富稳健债券）、购买理财、产品对比、办理模拟转账或进行日常对话。";

    static final String WEATHER_REPLY =
            "抱歉，我是手机银行助手，暂时无法提供天气查询服务。您可以关注手机自带的天气应用获取实时气象信息。";

    static final String HANDSHAKE_REPLY =
            "您需要转接人工客服吗？请稍等，我为您接入客服人员。如果有其他问题也可以直接告诉我哦~";

    /** 与 Spring AI ChatService.isUnavailableWeatherCapability 对齐的固定拒答话术。 */
    static final String WEATHER_UNAVAILABLE_REPLY =
            "抱歉，我是手机银行助手，暂时无法提供天气查询服务。您可以关注手机自带的天气应用获取实时气象信息。";

    static final String TRANSFER_HISTORY_REPLY =
            "演示版暂不支持查询转账记录或撤销交易。当前模拟转账仅演示「给某人转账 X 元」的成功回执。";

    /**
     * 负控引导（裁定 2）：模型没听懂输入或模型侧不可用时，返回可执行的说话方式，
     * 不让用户看到「工作流执行失败」而误以为系统坏了；也不把异常当结果。
     */
    static final String GUIDANCE_REPLY = "抱歉，这次没能直接执行银行操作（演示模型也可能暂时不可用）。"
            + "演示版支持四类请求：余额查询请直接说「查询余额」，理财推荐说「推荐理财产品」，"
            + "产品解读说「产品解读 稳利宝」，模拟转账说「给张三转账100元」。稍后再试也可以。";

    static final String TRANSFER_DETAILS_REPLY = "模拟转账请补充收款人和正数金额，例如「给张三转账100元」。"
            + "此演示只返回本地模拟结果，不会动用真实资金。";

    private static boolean isTransferHistory(String message) {
        String text = message == null ? "" : message;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return text.contains("转账记录") || text.contains("交易记录") || text.contains("撤销")
                || lower.contains("transfer history") || lower.contains("cancel my most recent transfer");
    }

    private static boolean isWeather(String message) {
        String text = message == null ? "" : message;
        return text.contains("天气") || text.contains("气温");
    }

    private static List<Map<String, Object>> cardsFor(WorkflowBankHandler.Result result) {
        return result.output() != null && result.output().getState() == com.openjiuwen.core.workflow.WorkflowExecutionState.COMPLETED
                ? java.util.stream.Stream.concat(
                        WorkflowReadonlyCards.from(result.planId(), result.output().getResult()).stream(),
                        cardsFrom(result.output().getResult()).stream()).distinct().toList()
                : List.of();
    }

    private static void requireAccountSuccess(WorkflowBankHandler.Result result) {
        if (BankWorkflowPlans.BALANCE.equals(result.planId()) && result.output() != null
                && result.output().getResult() instanceof Map<?, ?> end
                && end.get("result") instanceof Map<?, ?> envelope && envelope.get("data") instanceof Map<?, ?> data
                && BankWorkflowBalanceTool.SOURCE_TOOL.equals(data.get("sourceTool"))
                && "FAILED".equals(data.get("status"))) {
            throw new AccountQueryFailure((String) data.get("errorCode"), (String) data.get("message"));
        }
    }

    private static final class AccountQueryFailure extends RuntimeException {
        private final String guidance;

        private AccountQueryFailure(String code, String guidance) {
            super(code);
            this.guidance = guidance;
        }
    }

    /** Fixed server-side routing; no client-supplied intent is honored. */
    static String route(String message) {
        String text = message == null ? "" : message;
        if (isCompareIntent(text)) {
            return BankWorkflowPlans.COMPARE;
        }
        // 「解读 活钱A ETF的收益」含“收益”，必须先判解读/产品，再判余额收益类关键词。
        if (text.contains("解读")) {
            return BankWorkflowPlans.PRODUCT;
        }
        if (isPurchaseIntent(text)) {
            return BankWorkflowPlans.PURCHASE;
        }
        if (text.contains("转账") || text.contains("汇款")) {
            return BankWorkflowPlans.TRANSFER;
        }
        // 「看看有什么理财产品」同时含“理财”与“产品”，理财推荐先判。
        if (text.contains("理财") || text.contains("推荐") || text.contains("风险")) {
            return BankWorkflowPlans.WEALTH;
        }
        if (text.contains("产品") || text.contains("介绍")) {
            return BankWorkflowPlans.PRODUCT;
        }
        if (text.contains("余额") || text.contains("收益") || text.contains("持仓")
                || text.contains("收支") || text.contains("资产") || text.contains("账户") || text.contains("总览")) {
            return BankWorkflowPlans.BALANCE;
        }
        return null;
    }

    static boolean needsTransferDetails(String message) {
        if (!isTransferIntent(message)) return false;
        TransferDetails details = parseTransferDetails(message, false);
        return details.recipient() == null || details.amount() == null;
    }

    private static String businessType(String planId) {
        if (BankWorkflowPlans.WEALTH.equals(planId)) {
            return "recommend_wealth";
        }
        if (BankWorkflowPlans.PRODUCT.equals(planId)) {
            return "explain_product";
        }
        if (BankWorkflowPlans.TRANSFER.equals(planId)) {
            return "execute_transfer";
        }
        if (BankWorkflowPlans.COMPARE.equals(planId)) {
            return "compare_products";
        }
        return "query_balance";
    }

    private Execution wealthSelectionQuestion(boolean english) {
        String question = english
                ? "What products would you like to explore? Tell me your risk preference, product type (wealth/fund/stock/insurance/gold), or investment focus."
                : "您想了解哪方面的产品？可以说说您的风险偏好、想看的类型（理财/基金/股票/保险/黄金）或投资方向";
        return new Execution(BankWorkflowPlans.WEALTH, question, "recommend_wealth", List.of(), question);
    }

    private static boolean isEnglishWealthMessage(String message) {
        String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("wealth") || lower.contains("recommend")
                || lower.contains("risk preference") || lower.contains("investment focus");
    }

    static boolean needsRecommendationClarification(String message) {
        return recommendationRisk(message).isBlank()
                && recommendationProductType(message).isBlank()
                && recommendationFocusArea(message).isBlank();
    }

    /** Resolves the Spring wealth-filter inputs, retaining the initial query and applying its defaults. */
    static Map<String, String> recommendationWorkflowInputs(String query, String supplementalInput) {
        String sourceQuery = query == null ? "" : query;
        return Map.of(
                "query", sourceQuery,
                "risk", preferredNonBlank(recommendationRisk(sourceQuery),
                        recommendationRisk(supplementalInput), "稳健"),
                "productType", preferredNonBlank(recommendationProductType(sourceQuery),
                        recommendationProductType(supplementalInput), "全部"),
                "focusArea", preferredNonBlank(recommendationFocusArea(sourceQuery),
                        recommendationFocusArea(supplementalInput), "全部"));
    }

    private static String preferredNonBlank(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return fallback;
    }

    private static Map<String,Object> businessInput(String planId, String message) {
        if (BankWorkflowPlans.WEALTH.equals(planId)) {
            return new LinkedHashMap<>(recommendationWorkflowInputs(message, null));
        }
        if (BankWorkflowPlans.PRODUCT.equals(planId)) {
            return Map.of("query", message, "product", extractProductName(message));
        }
        if (BankWorkflowPlans.TRANSFER.equals(planId)) {
            String marker = message.contains("汇款") ? "汇款" : "转账";
            int start = message.indexOf('给');
            int end = message.indexOf(marker);
            String payee = start >= 0 && end > start ? message.substring(start + 1, end).trim() : "";
            var amount = java.util.regex.Pattern.compile("([0-9]+(?:\\.[0-9]+)?)").matcher(message);
            String value = amount.find() ? amount.group(1) : "";
            return Map.of("recipient", payee, "amount", value);
        }
        if (BankWorkflowPlans.COMPARE.equals(planId)) {
            String[] products = parseCompareProducts(message);
            return products == null ? Map.of("product1", "", "product2", "")
                    : Map.of("product1", products[0], "product2", products[1]);
        }
        String account = message.contains("信用卡") || message.contains("未登记") ? "UNSUPPORTED"
                : message.contains("储蓄卡") ? "储蓄卡" : message.contains("工资卡") ? "工资卡" : "当前账户";
        return Map.of("account", account);
    }

    private static String recommendationRisk(String message) {
        if (message == null) return "";
        if (message.contains("R9")) return "R9";
        if (message.contains("激进") || message.contains("进取") || message.contains("高风险")) return "激进";
        if (message.contains("保守") || message.contains("低风险") || message.contains("安全")
                || message.contains("别太冒险")) return "保守";
        if (message.contains("稳健") || message.contains("中等") || message.contains("平衡")
                || message.contains("适中")) return "稳健";
        if (message.contains("R3")) return "激进";
        if (message.contains("R2")) return "稳健";
        return "";
    }

    private static String recommendationProductType(String message) {
        if (message == null) return "";
        String exact = message.strip();
        if (java.util.Set.of("理财", "基金", "股票", "保险", "黄金").contains(exact)) return exact;
        String english = exact.toLowerCase(java.util.Locale.ROOT);
        if (java.util.Set.of("wealth", "fund", "funds", "stock", "stocks", "insurance", "gold").contains(english)) {
            return switch (english) {
                case "wealth" -> "理财";
                case "fund", "funds" -> "基金";
                case "stock", "stocks" -> "股票";
                case "insurance" -> "保险";
                default -> "黄金";
            };
        }
        if (message.contains("基金") || message.contains("公募") || message.contains("指数")) return "基金";
        if (message.contains("股票") || message.contains("A股")) return "股票";
        if (message.contains("理财型") || message.contains("固收") || message.contains("存款")) return "理财";
        if (message.contains("保险") || message.contains("年金") || message.contains("重疾")) return "保险";
        if (message.contains("黄金") || message.contains("金条") || message.contains("积存金")) return "黄金";
        return "";
    }

    private static String recommendationFocusArea(String message) {
        if (message == null) return "";
        for (String area : List.of("新能源", "科技", "石油", "餐饮", "医疗", "消费")) {
            if (message.contains(area)) return area;
        }
        if (message.contains("全部") || message.contains("不限") || message.contains("无所谓")) return "全部";
        return "";
    }

    /** 去掉“解读/产品”等意图词与“的收益/怎么样”等尾词，只留产品名。 */
    static String extractProductName(String message) {
        String name = message == null ? "" : message;
        for (String token : List.of("产品解读", "帮我解读", "请解读", "解读一下", "解读", "介绍一下", "介绍",
                "看一下", "看看", "一下", "产品", "帮我")) {
            name = name.replace(token, "");
        }
        name = name.replaceAll("[，。！？!?]", "").trim();
        for (String suffix : List.of("的收益怎么样", "收益怎么样", "的收益怎样", "收益怎样",
                "怎么样", "怎样", "如何", "的收益", "收益", "的详情", "详情")) {
            if (name.endsWith(suffix)) {
                name = name.substring(0, name.length() - suffix.length()).trim();
            }
        }
        return name;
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
            String wealth = "理财推荐结果：\n" + text;
            // 双栈展示一致性（2026-11-10）：legacy 理财回答带账户风险等级表述，jiuwen 对齐输出。
            // 值来自夹具 records.risk.level，seam 关闭（OFF 态）时不追加，行为不变。
            P10BusinessFixture seam = P10BusinessFixture.current();
            if (seam != null && seam.riskLevel() != null) {
                wealth += "\n\n账户风险等级：" + seam.riskLevel() + "（请选择与自身风险承受力匹配的产品）";
            }
            return wealth;
        }
        if (result.planId().equals(BankWorkflowPlans.PRODUCT)) {
            return "产品解读结果：\n" + text;
        }
        if (result.planId().equals(BankWorkflowPlans.TRANSFER)) {
            return "模拟转账结果：\n" + text;
        }
        if (result.planId().equals(BankWorkflowPlans.PURCHASE)) {
            return "理财购买结果：\n" + text;
        }
        if (result.planId().equals(BankWorkflowPlans.COMPARE)) {
            return "产品对比结果：\n" + text;
        }
        return "余额查询结果：\n" + text;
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
        Object recommendations = payload.get("recommendations");
        if (recommendations instanceof List<?> rows) {
            if ("WAITING_SOURCE".equals(payload.get("status"))) {
                String message = payload.get("message") instanceof String notice && !notice.isBlank()
                        ? notice : "共享理财产品来源当前不可用，暂不提供推荐。";
                String reason = payload.get("errorCode") instanceof String code && !code.isBlank()
                        ? "，" + code : "";
                return message + "（WAITING_SOURCE" + reason + "）";
            }
            // 前端产品卡要求 `- 名称（代码）: 年化收益X%, 风险标签[, 期限][, 起购X元 币种]`。
            // 与 legacy 侧 MockBankingService.wealthFilter 夹具分支同一行格式（双栈同一套展示）。
            StringBuilder out = new StringBuilder();
            for (Object row : rows) {
                if (row instanceof Map<?, ?> item) {
                    Object pid = item.get("id") != null ? item.get("id") : item.get("code");
                    out.append("- ").append(item.get("product"));
                    if (pid != null) {
                        out.append("（").append(pid).append("）");
                    }
                    // 收益口径与 legacy 同一规则：有年化输出 年化收益X%，否则输出 净值X（db-truth 真目录）
                    out.append(": ").append(item.get("annualRate") != null
                            ? "年化收益" + item.get("annualRate")
                            : "净值" + item.get("nav"))
                            .append(", ").append(item.get("riskLabel") instanceof String label ? label : "风险" + item.get("risk"));
                    if (item.get("term") instanceof String term && !term.isBlank()) {
                        out.append(", ").append(term);
                    }
                    if (item.get("minAmount") != null) {
                        out.append(", 起购").append(item.get("minAmount")).append("元");
                        if (item.get("currency") != null) {
                            out.append(" ").append(item.get("currency"));
                        }
                    }
                    if (item.get("buyEnabled") instanceof Boolean enabled
                            && item.get("purchaseCapability") instanceof String capability) {
                        for (BankProductCatalog.PurchaseStatus status : BankProductCatalog.PurchaseStatus.values()) {
                            if (status.name().equals(capability)
                                    && enabled == (status == BankProductCatalog.PurchaseStatus.PURCHASABLE)) {
                                out.append(", 购买能力：").append(status.label());
                                break;
                            }
                        }
                    }
                    out.append("\n");
                }
            }
            return out.length() > 0
                    ? out.toString().stripTrailing() + "\n\n温馨提示：理财有风险，投资需谨慎。过往收益不代表未来表现。"
                    : "暂无符合条件的产品。请调整筛选条件后再试。";
        }
        if (payload.get("transferId") != null) {
            return "转账成功：已向" + payload.get("recipient") + "转账 "
                    + payload.get("currency") + " " + payload.get("amount")
                    + "。\n交易流水号：" + payload.get("transferId");
        }
        if (payload.get("purchaseId") != null) {
            if (payload.get("message") instanceof String rich && !rich.isBlank()) {
                return rich;
            }
            return "理财购买成功：产品 " + payload.get("product") + "，金额 " + payload.get("amount")
                    + " " + payload.get("currency") + "，订单编号 " + payload.get("purchaseId");
        }
        if (payload.get("product") != null && payload.get("annualRate") != null) {
            if (payload.get("message") instanceof String rich && !rich.isBlank()) {
                return rich;
            }
            return "产品 " + payload.get("product") + "：风险等级 " + payload.get("risk")
                    + "，年化收益 " + payload.get("annualRate");
        }
        if (payload.containsKey("balance")) {
            if (payload.get("message") instanceof String rich && !rich.isBlank()) {
                return rich;
            }
            Object account = payload.get("account");
            Object balance = payload.get("balance");
            Object currency = payload.get("currency");
            return "账户 " + (account == null ? "当前账户" : String.valueOf(account)) + " 余额 "
                    + balance + " " + (currency == null ? "CNY" : String.valueOf(currency));
        }
        if (payload.get("message") instanceof String rich && !rich.isBlank()) {
            return rich;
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
    private List<P05EvidenceJournal.ModelAttempt> p05ProviderAttempts(
            TrustedExecution.P05RequestContext requestContext) {
        return p05ProviderAttempts(genAiOwner, requestContext);
    }

    static List<P05EvidenceJournal.ModelAttempt> p05ProviderAttempts(WorkflowGenAiOwner owner,
            TrustedExecution.P05RequestContext requestContext) {
        if (owner == null || requestContext == null) return List.of();
        var attempts = new ArrayList<P05EvidenceJournal.ModelAttempt>();
        for (var observation : owner.modelObservations()) {
            if (observation == null || observation.call() == null
                    || !requestContext.equals(observation.call().p05Request())) continue;
            for (var exchange : observation.providerExchanges()) {
                Long durationNanos = null;
                if (exchange.startedAtMonotonicNanos() != null && exchange.endedAtMonotonicNanos() != null) {
                    try {
                        long elapsed = Math.subtractExact(exchange.endedAtMonotonicNanos(),
                                exchange.startedAtMonotonicNanos());
                        if (elapsed >= 0) durationNanos = elapsed;
                    } catch (ArithmeticException unavailable) {
                        // Preserve the real timestamps while leaving an invalid duration absent.
                    }
                }
                attempts.add(new P05EvidenceJournal.ModelAttempt(exchange.attemptId(), exchange.model(),
                        exchange.outcome(), exchange.reason(), exchange.startedAtEpochMillis(),
                        exchange.startedAtMonotonicNanos(), exchange.endedAtEpochMillis(),
                        exchange.endedAtMonotonicNanos(), durationNanos));
            }
        }
        return List.copyOf(attempts);
    }

    private static String selectedProviderAttempt(List<P05EvidenceJournal.ModelAttempt> attempts) {
        for (int i = attempts.size() - 1; i >= 0; i--) {
            var attempt = attempts.get(i);
            if (TrustedExecution.COMPLETED.equals(attempt.outcome()) && attempt.attemptId() != null
                    && !attempt.attemptId().isBlank()) return attempt.attemptId();
        }
        for (int i = attempts.size() - 1; i >= 0; i--) {
            var attempt = attempts.get(i);
            if (attempt.attemptId() != null && !attempt.attemptId().isBlank()) return attempt.attemptId();
        }
        return null;
    }

    private static P05EvidenceJournal.Turn journalTurn(P05WireIdentity identity, String sessionId,
            String requestId, String traceId, String rootStatus,
            List<P05EvidenceJournal.ModelAttempt> providerAttempts) {
        return new P05EvidenceJournal.Turn(sessionId, identity.turnId(), requestId, traceId,
                selectedProviderAttempt(providerAttempts), rootStatus, null, 0L,
                null, null, null, providerAttempts);
    }

    /** 失败/未确认终态的唯一写出点：ERROR + [DONE]，不含任何“已完成”语义。 */
    private static void emitFailure(SseEmitter emitter, P05WireIdentity wire,
            Map<String, Object> failureEvent,
            java.util.concurrent.atomic.AtomicInteger eventSeq) throws Exception {
        emit(emitter, wire.attach(failureEvent, eventSeq.incrementAndGet()));
        emitter.send(SseEmitter.event().data("[DONE]"));
        emitter.complete();
    }

    private static void emitObserved(SseEmitter emitter, Map<String, Object> event,
            WorkflowServerTurnMetricsOwner.Turn turn) throws Exception {
        if (turn != null) turn.published(WorkflowTurnBusinessEvent.fromPublishedMap(event));
        try { emit(emitter, event); }
        catch (Exception failure) {
            if (turn != null) turn.logicalFailure();
            throw failure;
        }
    }

    private static void finishObserved(SseEmitter emitter, WorkflowServerTurnMetricsOwner.Turn turn) throws Exception {
        try {
            emitter.send(SseEmitter.event().data("[DONE]"));
            emitter.complete(); // producer termination request, not Servlet/container delivery completion
            if (turn != null) turn.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
        } catch (Exception failure) {
            if (turn != null) turn.terminal(WorkflowServerTurnMetricsOwner.Terminal.ERROR);
            throw failure;
        }
    }

    private static void emitFailureObserved(SseEmitter emitter, P05WireIdentity wire,
            Map<String, Object> failureEvent, java.util.concurrent.atomic.AtomicInteger eventSeq,
            WorkflowServerTurnMetricsOwner.Turn turn) throws Exception {
        emitObserved(emitter, wire.attach(failureEvent, eventSeq.incrementAndGet()), turn);
        finishObserved(emitter, turn);
    }

    private static void applyBusinessTurnOutcome(WorkflowServerTurnMetricsOwner.Turn turn, Execution result) {
        if (turn == null || result == null) {
            return;
        }
        if ("UNSUPPORTED".equals(result.intent())) {
            turn.outcome("rejected", "2xx", "unsupported");
            return;
        }
        if (GUIDANCE_REPLY.equals(result.summary())) {
            turn.outcome("fallback", "2xx", "model_guidance_fallback");
            return;
        }
        if (CHAT_FALLBACK_REPLY.equals(result.summary())) {
            turn.outcome("fallback", "2xx", "chat_fallback");
            return;
        }
        if (result.knowledgeEvidence() != null) {
            Object businessOutcome = result.knowledgeEvidence().get("businessOutcome");
            if ("FALLBACK_HIT".equals(businessOutcome)) {
                turn.outcome("fallback", "2xx", "rag_fallback");
                return;
            }
            if ("ERROR".equals(businessOutcome)) {
                turn.outcome("fallback", "2xx", "rag_error");
            }
        }
    }

    private static boolean isTimeoutFailure(Throwable failure, String code) {
        if (code != null && (code.contains("TIMEOUT") || code.contains("DEADLINE"))) {
            return true;
        }
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static boolean isCancellationFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.CancellationException || current instanceof InterruptedException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static void emit(SseEmitter emitter, Map<String, Object> event) throws Exception {
        emitter.send(SseEmitter.event().data(new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(event)));
    }
}
