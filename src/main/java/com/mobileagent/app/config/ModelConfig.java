package com.mobileagent.app.config;

import com.mobilebank.memory.advisor.MemoryAutoSaveAdvisor;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.ObsChatModel;
import com.mobileagent.app.observability.ReasoningCapture;
import com.mobileagent.app.observability.WealthPosthocExplanation;
import com.mobileagent.app.observability.SenseNovaReasoningCallCodec;
import com.mobileagent.app.observability.SenseNovaReasoningSseReader;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;

import java.util.Map;

/**
 * 多模型配置 - L0/L1/L2各层独立ChatClient
 *
 * Bean命名规范:
 *   {用途}ChatModel   - ChatModel实例(供需要ChatModel的代码注入)
 *   {用途}ChatClient  - ChatClient实例(供需要ChatClient的代码注入)
 *
 * 用途:
 *   domain        - L0 领域路由 (DomainRouter)
 *   context       - L1 上下文路由判断 (ContextRouter, FOLLOW/SWITCH/RESUME)
 *   intent        - L1 意图识别+上下文改写 (SubGraphRouter)
 *   paramExtract  - L2 子Graph参数提取+取消意图判断
 *   chat          - L1 闲聊 (ChatService)
 *   wealthInterpret - L2 理财产品解读(流式)
 *
 * Advisor 模式:
 *   当 memory.strategy.active=advisor 时，MemoryAutoSaveAdvisor bean 存在，
 *   自动注册到所有 ChatClient 的 defaultAdvisors，拦截 ChatClient 调用自动保存消息。
 *   explicit 模式下 advisor 为 null，不注册。
 */
@Slf4j
@Configuration
public class ModelConfig {

    /** Advisor 模式时自动注入，explicit 模式下为 null */
    @Autowired(required = false)
    private MemoryAutoSaveAdvisor memoryAutoSaveAdvisor;

    /** Optional in unit tests; present in the application through Actuator/Micrometer. */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private com.mobileagent.app.observability.MetricsRegistry metricsRegistry;

    /** v1.3 D1：观测治理配置（include-prompt / include-completion），非 Web 切片测试下可为 null。 */
    @Autowired(required = false)
    private com.mobileagent.app.observability.config.ObservabilityProperties observabilityProperties;

    /** thinking 开关：默认关，按角色显式打开（models.thinking.*）。 */
    @Autowired(required = false)
    private ModelThinkingProperties modelThinkingProperties;

    /** R 轨推理元数据旁路嗅探；无绑定调用时完全透传。 */
    @Value("${models.wealth-recommend.reasoning-provider:}")
    private String reasoningProvider;

    /** Producer-side capture gate. Provider requests and SDK decoding remain independent. */
    @Value("${OBS_REASONING_CAPTURE_ENABLED:true}")
    private boolean reasoningCaptureEnabled = true;

    @Value("${models.wealth-recommend.reasoning-profile-id:}")
    private String reasoningProfileId = "";

    @Value("${models.wealth-recommend.reasoning-profile-revision:}")
    private String reasoningProfileRevision = "";

    @Value("${models.wealth-recommend.reasoning-profile-endpoint:}")
    private String reasoningProfileEndpoint = "";

    @Value("${models.wealth-recommend.reasoning-profile-model:}")
    private String reasoningProfileModel = "";

    @Value("${models.wealth-recommend.summary-implementation-ref:}")
    private String summaryImplementationRef;

    @Value("${models.wealth-recommend.posthoc-explanation-enabled:false}")
    private boolean posthocExplanationEnabled;

    @Autowired
    private WealthPosthocExplanation posthocExplanation;

    private final ReasoningCapture reasoningCapture = new ReasoningCapture();

    /** Bank-side switch only; a separately approved live grant and platform RAW window are still mandatory. */
    @Value("${observability.reasoning.raw-source.enabled:false}")
    private boolean rawSourceEnabled;

    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.mobileagent.app.observability.RawSourceProducerFactory> rawSourceFactories;


    /** Spring AI auto-configured retry policy derived from spring.ai.retry.*. */
    @Autowired
    private RetryTemplate retryTemplate;

    // ==================== domain: L0 领域路由 ====================

    @Bean("domainChatModel")
    public ChatModel domainChatModel(
            @Value("${models.domain.base-url}") String baseUrl,
            @Value("${models.domain.api-key}") String apiKey,
            @Value("${models.domain.model}") String model) {
        log.info("[ModelConfig] domainChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.domain.api-key", apiKey), model, "domain");
    }

    @Bean("domainChatClient")
    public ChatClient domainChatClient(@org.springframework.beans.factory.annotation.Qualifier("domainChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== context: L1 上下文路由 ====================

    @Bean("contextChatModel")
    public ChatModel contextChatModel(
            @Value("${models.context.base-url}") String baseUrl,
            @Value("${models.context.api-key}") String apiKey,
            @Value("${models.context.model}") String model) {
        log.info("[ModelConfig] contextChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.context.api-key", apiKey), model, "context");
    }

    @Bean("contextChatClient")
    public ChatClient contextChatClient(@org.springframework.beans.factory.annotation.Qualifier("contextChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== intent: L1 意图识别+改写 ====================

    @Bean("intentChatModel")
    public ChatModel intentChatModel(
            @Value("${models.intent.base-url}") String baseUrl,
            @Value("${models.intent.api-key}") String apiKey,
            @Value("${models.intent.model}") String model) {
        log.info("[ModelConfig] intentChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.intent.api-key", apiKey), model, "intent");
    }

    @Bean("intentChatClient")
    public ChatClient intentChatClient(@org.springframework.beans.factory.annotation.Qualifier("intentChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== paramExtract: L2 子Graph提参 ====================

    @Bean("paramExtractChatModel")
    public ChatModel paramExtractChatModel(
            @Value("${models.param-extract.base-url}") String baseUrl,
            @Value("${models.param-extract.api-key}") String apiKey,
            @Value("${models.param-extract.model}") String model) {
        log.info("[ModelConfig] paramExtractChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.param-extract.api-key", apiKey), model, "param-extract");
    }

    @Bean("paramExtractChatClient")
    public ChatClient paramExtractChatClient(@org.springframework.beans.factory.annotation.Qualifier("paramExtractChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== wealthInterpret: L2 理财产品解读(流式) ====================

    @Bean("wealthInterpretChatModel")
    public ChatModel wealthInterpretChatModel(
            @Value("${models.wealth-interpret.base-url}") String baseUrl,
            @Value("${models.wealth-interpret.api-key}") String apiKey,
            @Value("${models.wealth-interpret.model}") String model) {
        log.info("[ModelConfig] wealthInterpretChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.wealth-interpret.api-key", apiKey), model, "wealth-interpret");
    }

    @Bean("wealthInterpretChatClient")
    public ChatClient wealthInterpretChatClient(@org.springframework.beans.factory.annotation.Qualifier("wealthInterpretChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    @Bean("wealthRecommendChatModel")
    public ChatModel wealthRecommendChatModel(
            @Value("${models.wealth-recommend.base-url}") String baseUrl,
            @Value("${models.wealth-recommend.api-key}") String apiKey,
            @Value("${models.wealth-recommend.model}") String model) {
        return buildChatModel(baseUrl, requireCredential("models.wealth-recommend.api-key", apiKey),
                model, "wealth-recommend");
    }

    @Bean("wealthRecommendChatClient")
    public ChatClient wealthRecommendChatClient(
            @Value("${models.wealth-recommend.base-url}") String baseUrl,
            @Value("${models.wealth-recommend.api-key}") String apiKey,
            @Value("${models.wealth-recommend.model}") String model) {
        // This call only streams the already completed answer.
        return buildChatClient(buildChatModel(baseUrl, requireCredential("models.wealth-recommend.api-key", apiKey),
                model, "wealth-recommend-output"));
    }

    // ==================== wealthPurchase: L2 理财产品购买(ReactAgent Skill) ====================

    @Bean("wealthPurchaseChatModel")
    public ChatModel wealthPurchaseChatModel(
            @Value("${models.wealth-purchase.base-url}") String baseUrl,
            @Value("${models.wealth-purchase.api-key}") String apiKey,
            @Value("${models.wealth-purchase.model}") String model) {
        log.info("[ModelConfig] wealthPurchaseChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.wealth-purchase.api-key", apiKey), model, "wealth-purchase");
    }

    // ==================== chat: L1 闲聊 ====================

    @Bean("chatChatModel")
    public ChatModel chatChatModel(
            @Value("${models.chat.base-url}") String baseUrl,
            @Value("${models.chat.api-key}") String apiKey,
            @Value("${models.chat.model}") String model) {
        log.info("[ModelConfig] chatChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.chat.api-key", apiKey), model, "chat");
    }

    @Bean("chatChatClient")
    public ChatClient chatChatClient(@org.springframework.beans.factory.annotation.Qualifier("chatChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== orch-planner: 编排规划模型 ====================

    @Bean("orchPlannerModel")
    public ChatModel orchPlannerModel(
            @Value("${models.orch-planner.base-url}") String baseUrl,
            @Value("${models.orch-planner.api-key}") String apiKey,
            @Value("${models.orch-planner.model}") String model) {
        log.info("[ModelConfig] orchPlannerModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.orch-planner.api-key", apiKey), model, "orch-planner");
    }

    // ==================== orch: 编排Agent模型 ====================

    @Bean("orchModel")
    public ChatModel orchModel(
            @Value("${models.orch.base-url}") String baseUrl,
            @Value("${models.orch.api-key}") String apiKey,
            @Value("${models.orch.model}") String model) {
        log.info("[ModelConfig] orchModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.orch.api-key", apiKey), model, "orch");
    }

    // ==================== decompose: 拆解模型 ====================

    @Bean("decomposeChatModel")
    public ChatModel decomposeChatModel(
            @Value("${models.decompose.base-url}") String baseUrl,
            @Value("${models.decompose.api-key}") String apiKey,
            @Value("${models.decompose.model}") String model) {
        log.info("[ModelConfig] decomposeChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl,
                requireCredential("models.decompose.api-key", apiKey), model, "decompose");
    }

    @Bean("decomposeChatClient")
    public ChatClient decomposeChatClient(@org.springframework.beans.factory.annotation.Qualifier("decomposeChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== 工具方法 ====================

    /**
     * 校验模型凭证存在性；缺失即抛异常让启动失败。
     *
     * <p>提升为 {@code public} 供 {@code com.mobileagent.app.rag.config.RagBusinessConfiguration}
     * 复用同一套「缺 Key 即启动失败、且不泄漏 Key 名/值」的语义（RAG 设计 v1.1 §4.1 / §6.3）。
     */
    public static String requireCredential(String logicalName, String value) {
        if (value == null || value.isBlank()) {
            String configId = logicalName != null && logicalName.endsWith(".api-key")
                    ? logicalName.substring(0, logicalName.length() - ".api-key".length())
                    : "model";
            // Do not log the credential property name or value: the throwable is intentionally
            // filtered by the telemetry leak guard, so emit a separate safe diagnostic first.
            log.error("Model credential missing: config={}", configId);
            throw new IllegalStateException("Missing model credential: " + logicalName);
        }
        return value;
    }

    /**
     * LLM HTTP 客户端超时配置。
     * 背景：SenseNova 端点偶发"黑洞"（连接建立、请求送达、响应永不来）。
     * 无读超时时，失败连接要等 OS 层 TCP 放弃(~20min)才触发重试，
     * 导致单个用户请求拖到十几分钟以上（jstack 实测 RetryTemplate 退避循环）。
     * 读超时让失败在 60s 内快速暴露，交由 Spring AI 重试机制快速换新连接。
     */
    private static final java.time.Duration LLM_CONNECT_TIMEOUT = java.time.Duration.ofSeconds(10);
    private static final java.time.Duration LLM_READ_TIMEOUT = java.time.Duration.ofSeconds(60);
    private static final java.time.Duration LLM_STREAM_RESPONSE_TIMEOUT = java.time.Duration.ofSeconds(180);

    /** 阻塞调用路径(RestClient)的读/连接超时 */
    private org.springframework.web.client.RestClient.Builder llmRestClientBuilder(ReasoningCapture capture) {
        var settings = org.springframework.boot.http.client.ClientHttpRequestFactorySettings
                .defaults()
                .withConnectTimeout(LLM_CONNECT_TIMEOUT)
                .withReadTimeout(LLM_READ_TIMEOUT);
        var factory = org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder.jdk()
                .build(settings);
        var builder = org.springframework.web.client.RestClient.builder().requestFactory(factory);
        if (capture != null) builder.requestInterceptor(capture.restClientInterceptor());
        return builder;
    }

    /** 流式调用路径(WebClient/reactor-netty)的响应超时（理财解读/推荐等 streamable 意图） */
    private org.springframework.web.reactive.function.client.WebClient.Builder llmWebClientBuilder(ReasoningCapture capture) {
        reactor.netty.http.client.HttpClient httpClient = reactor.netty.http.client.HttpClient.create()
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS,
                        (int) LLM_CONNECT_TIMEOUT.toMillis())
                .responseTimeout(LLM_STREAM_RESPONSE_TIMEOUT);
        var builder = org.springframework.web.reactive.function.client.WebClient.builder()
                .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(httpClient));
        if (capture != null) builder.filter(capture.webClientFilter());
        return builder;
    }

    private ChatModel buildChatModel(String baseUrl, String apiKey, String model, String role) {
        boolean thinking = !"wealth-recommend-output".equals(role)
                && modelThinkingProperties != null && modelThinkingProperties.thinkingEnabledFor(role);
        log.info("[ModelConfig] role={} thinking={}", role, thinking);
        boolean senseNovaReasoning = thinking && "wealth-recommend".equals(role) && "sensenova".equals(reasoningProvider);
        ReasoningCapture capture = senseNovaReasoning && reasoningCaptureEnabled ? recommendationCapture() : null;
        var restClient = llmRestClientBuilder(capture);
        if ("intent".equals(role)) {
            restClient.requestInterceptor((request, body, execution) -> {
                var response = execution.execute(request, body);
                var status = response.getStatusCode();
                if (!status.is2xxSuccessful()) {
                    log.warn("[ModelConfig] Upstream response role=intent status={}", status.value());
                }
                return response;
            });
        }
        var webClient = llmWebClientBuilder(capture);
        if (senseNovaReasoning) {
            SenseNovaReasoningCallCodec.configure(restClient);
            webClient.codecs(codecs -> codecs.customCodecs()
                    .registerWithDefaultConfig(new SenseNovaReasoningSseReader(meterRegistry != null)));
        }
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .restClientBuilder(restClient)
                .webClientBuilder(webClient)
                .build();
        ChatModel delegate = OpenAiChatModel.builder()
                .openAiApi(api)
                .retryTemplate(retryTemplate)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .extraBody(Map.of("enable_thinking", thinking))
                        .build())
                .build();
        ChatModel explanation = capture != null && posthocExplanationEnabled && meterRegistry != null
                ? buildPosthocModel(baseUrl, apiKey, model) : null;
        return observe(delegate, model, senseNovaReasoning, capture, explanation);
    }

    private ReasoningCapture recommendationCapture() {
        if (reasoningProfileId.isBlank() && reasoningProfileRevision.isBlank()
                && reasoningProfileEndpoint.isBlank() && reasoningProfileModel.isBlank()) return reasoningCapture;
        try {
            ReasoningCapture capture = ReasoningCapture.boundSenseNovaChat(reasoningProfileId, reasoningProfileRevision,
                    reasoningProfileEndpoint, reasoningProfileModel);
            if (!rawSourceEnabled || rawSourceFactories == null) return capture;
            try {
                var factory = rawSourceFactories.getIfUnique();
                if (factory == null) return capture;
                capture = capture.withRawFactory(factory);
                var preparation = factory.preparation();
                return preparation == null ? capture : capture.withRawPreparation(preparation);
            } catch (RuntimeException unavailableFactory) {
                log.warn("[ModelConfig] RAW source unavailable; keeping ordinary model output");
                return capture;
            }
        } catch (IllegalArgumentException invalidProfile) {
            log.warn("[ModelConfig] recommendation reasoning capture disabled: invalid fixed profile");
            return ReasoningCapture.disabled();
        }
    }

    private ChatModel buildPosthocModel(String baseUrl, String apiKey, String model) {
        var settings = org.springframework.boot.http.client.ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(java.time.Duration.ofSeconds(3))
                .withReadTimeout(java.time.Duration.ofSeconds(8));
        var rest = org.springframework.web.client.RestClient.builder().requestFactory(
                org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder.jdk().build(settings));
        OpenAiApi api = OpenAiApi.builder().baseUrl(baseUrl).apiKey(apiKey).restClientBuilder(rest).build();
        return OpenAiChatModel.builder().openAiApi(api)
                .retryTemplate(org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build())
                .defaultOptions(OpenAiChatOptions.builder().model(model).maxTokens(128)
                        .extraBody(Map.of("reasoning_effort", "none")).build())
                .build();
    }

    private ChatModel observe(ChatModel delegate, String modelName) {
        return observe(delegate, modelName, false, null, null);
    }

    private ChatModel observe(ChatModel delegate, String modelName, boolean senseNovaReasoning,
                              ReasoningCapture capture, ChatModel explanation) {
        delegate = new com.mobileagent.app.observability.InferenceTurnChatModel(delegate);
        if (meterRegistry == null) {
            return delegate;
        }
        // v1.3 D1：接线 observability.trace.include-prompt / include-completion 治理开关
        boolean includePrompt = observabilityProperties != null
                && observabilityProperties.getTrace().isIncludePrompt();
        boolean includeCompletion = observabilityProperties != null
                && observabilityProperties.getTrace().isIncludeCompletion();
        AgentSpanContext.configureGovernedContent(includePrompt);
        if (includePrompt || includeCompletion) {
            log.info("[ModelConfig] governed span content enabled: includePrompt={}, includeCompletion={}",
                    includePrompt, includeCompletion);
        }
        return new ObsChatModel(delegate, meterRegistry, modelName, "LLM", modelName,
                includePrompt, includeCompletion, metricsRegistry, capture != null,
                capture, capture != null ? summaryImplementationRef : "",
                posthocExplanation, explanation, senseNovaReasoning);
    }

    /** 构建 ChatClient — advisor 模式时注册 MemoryAutoSaveAdvisor */
    private ChatClient buildChatClient(ChatModel chatModel) {
        ChatClient.Builder builder = ChatClient.builder(chatModel);
        if (memoryAutoSaveAdvisor != null) {
            builder.defaultAdvisors(memoryAutoSaveAdvisor);
            log.debug("[ModelConfig] registered MemoryAutoSaveAdvisor for ChatClient");
        }
        return builder.build();
    }
}
