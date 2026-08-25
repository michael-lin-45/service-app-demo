package com.mobileagent.app.config;

import com.mobilebank.memory.advisor.MemoryAutoSaveAdvisor;
import com.mobileagent.app.observability.ObsChatModel;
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

    // ==================== domain: L0 领域路由 ====================

    @Bean("domainChatModel")
    public ChatModel domainChatModel(
            @Value("${models.domain.base-url}") String baseUrl,
            @Value("${models.domain.api-key}") String apiKey,
            @Value("${models.domain.model}") String model) {
        log.info("[ModelConfig] domainChatModel: baseUrl={}, model={}", baseUrl, model);
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .build();
        ChatModel delegate = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .extraBody(Map.of("enable_thinking", false))
                        .build())
                .build();
        return observe(delegate, model);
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
        return buildChatModel(baseUrl, apiKey, model);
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
        return buildChatModel(baseUrl, apiKey, model);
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
        return buildChatModel(baseUrl, apiKey, model);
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
        return buildChatModel(baseUrl, apiKey, model);
    }

    @Bean("wealthInterpretChatClient")
    public ChatClient wealthInterpretChatClient(@org.springframework.beans.factory.annotation.Qualifier("wealthInterpretChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== wealthPurchase: L2 理财产品购买(ReactAgent Skill) ====================

    @Bean("wealthPurchaseChatModel")
    public ChatModel wealthPurchaseChatModel(
            @Value("${models.wealth-purchase.base-url}") String baseUrl,
            @Value("${models.wealth-purchase.api-key}") String apiKey,
            @Value("${models.wealth-purchase.model}") String model) {
        log.info("[ModelConfig] wealthPurchaseChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl, apiKey, model);
    }

    // ==================== chat: L1 闲聊 ====================

    @Bean("chatChatModel")
    public ChatModel chatChatModel(
            @Value("${models.chat.base-url}") String baseUrl,
            @Value("${models.chat.api-key}") String apiKey,
            @Value("${models.chat.model}") String model) {
        log.info("[ModelConfig] chatChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl, apiKey, model);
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
        return buildChatModel(baseUrl, apiKey, model);
    }

    // ==================== orch: 编排Agent模型 ====================

    @Bean("orchModel")
    public ChatModel orchModel(
            @Value("${models.orch.base-url}") String baseUrl,
            @Value("${models.orch.api-key}") String apiKey,
            @Value("${models.orch.model}") String model) {
        log.info("[ModelConfig] orchModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl, apiKey, model);
    }

    // ==================== decompose: 拆解模型 ====================

    @Bean("decomposeChatModel")
    public ChatModel decomposeChatModel(
            @Value("${models.decompose.base-url}") String baseUrl,
            @Value("${models.decompose.api-key}") String apiKey,
            @Value("${models.decompose.model}") String model) {
        log.info("[ModelConfig] decomposeChatModel: baseUrl={}, model={}", baseUrl, model);
        return buildChatModel(baseUrl, apiKey, model);
    }

    @Bean("decomposeChatClient")
    public ChatClient decomposeChatClient(@org.springframework.beans.factory.annotation.Qualifier("decomposeChatModel") ChatModel chatModel) {
        return buildChatClient(chatModel);
    }

    // ==================== 工具方法 ====================

    private ChatModel buildChatModel(String baseUrl, String apiKey, String model) {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .build();
        ChatModel delegate = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .extraBody(Map.of("enable_thinking", false))
                        .build())
                .build();
        return observe(delegate, model);
    }

    private ChatModel observe(ChatModel delegate, String modelName) {
        if (meterRegistry == null) {
            return delegate;
        }
        return new ObsChatModel(delegate, meterRegistry, modelName, "LLM", modelName);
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
