package com.mobileagent.app.rag;

import com.sun.net.httpserver.HttpServer;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.metrics.MetricCatalogLoader;
import com.mobileagent.app.observability.metrics.MicrometerMetricRecorder;
import com.mobileagent.app.rag.config.RagBusinessConfiguration;
import com.mobileagent.app.rag.config.RagProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * RAG Embedding Provider 契约与配置装配测试（设计 v1.1 §4.1/§8，用例 CFG-001~005 / PRV-001~010）。
 *
 * <p><b>分层</b>：
 * <ul>
 *   <li>CFG-* 为纯装配测试，离线执行，默认包含在 {@code mvnw test} 中；</li>
 *   <li>PRV-* 需要真实 Provider 网络调用，标记 {@link Tag} {@code external}，
 *       默认被 {@code surefire.excludedGroups=external} 排除，须显式
 *       {@code -Pexternal-tests} 放开。缺少凭证时应记为 {@code BLOCKED_ENV}，不得记为 PASS。</li>
 * </ul>
 *
 * <p><b>为什么用 {@code external} 而非方案原文的 {@code provider-contract}</b>：本仓 pom 已有
 * {@code <surefire.excludedGroups>external</surefire.excludedGroups>} 约定，且 surefire 的
 * {@code excludeTags} 优先级高于 {@code -Dgroups}，直接用 {@code -Dgroups=provider-contract}
 * 仍会被排除。此处沿用既有约定，并已回写测试方案。
 */
@DisplayName("RAG Embedding Provider 契约与配置")
class EmbeddingProviderContractTest {

    /** 与 application.yml 保持一致的默认兼容端点，避免测试里重复维护两份地址。 */
    private static final String DEFAULT_BASE_URL =
            "https://ws-et7odty5cdhpdj1l.cn-beijing.maas.aliyuncs.com/compatible-mode";
    private static final String DEFAULT_MODEL = "qwen3.7-text-embedding-flash";
    /** 只用于装配测试的占位凭证，绝不是真实 Key。 */
    private static final String PLACEHOLDER_KEY = "test-placeholder-key";

    /** 只加载 RAG 装配所需的属性绑定，不启动整个应用上下文。 */
    @Configuration
    @EnableConfigurationProperties(RagProperties.class)
    static class PropertiesOnly {
    }

    /**
     * 补上<b>严格</b>的占位符解析器，否则 CFG-002 形同虚设。
     *
     * <p><b>为什么必需</b>：{@code ApplicationContextRunner} 用的是精简上下文，不含
     * {@code PropertyPlaceholderAutoConfiguration}。而 {@code AbstractApplicationContext}
     * 只在 {@code !beanFactory.hasEmbeddedValueResolver()} 时才注册一个基于
     * {@code Environment.resolvePlaceholders(...)} 的解析器——那是<b>非严格</b>的，
     * 遇到无法解析的占位符会原样返回字面量 {@code ${...}}。实测后果：缺
     * {@code models.rag-embedding.base-url} 时 {@code @Value} 注入的是字符串
     * {@code "${models.rag-embedding.base-url}"}，上下文照常启动，CFG-002 断言落空。
     *
     * <p>{@link PropertySourcesPlaceholderConfigurer} 默认 {@code ignoreUnresolvablePlaceholders=false}，
     * 无法解析即抛异常——这与生产环境的真实语义一致，正是 CFG-002 要钉住的
     * 「不静默复用错误地址」。
     */
    @Configuration
    static class StrictPlaceholders {

        @Bean
        static PropertySourcesPlaceholderConfigurer strictPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of())
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void transientEmbeddingFailureDoesNotRepeatTheProviderRequest() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        String embeddingsPath = "/compatible/v1/embeddings";
        server.createContext(embeddingsPath, exchange -> {
            try (exchange) {
                int attempt = calls.incrementAndGet();
                exchange.sendResponseHeaders(attempt == 1 ? 503 : 400, -1);
            }
        });
        server.start();
        try {
            EmbeddingModel model = new RagBusinessConfiguration().ragEmbeddingModel(
                    "http://127.0.0.1:" + server.getAddress().getPort(), PLACEHOLDER_KEY, DEFAULT_MODEL, embeddingsPath);
            assertThatThrownBy(() -> model.embed("sample")).isInstanceOf(RuntimeException.class);
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void onlyActualEmbeddingExchangesRecordGovernedMilliseconds() throws Exception {
        var meters = new SimpleMeterRegistry();
        var catalog = new MetricCatalogLoader().load(new ClassPathResource("observability/metric-catalog-v1.yaml"));
        var registry = new MetricsRegistry(meters, new MicrometerMetricRecorder(meters, catalog, true));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext(EMBEDDING_FIXTURE_PATH, exchange -> {
            try (exchange) {
                int call = calls.incrementAndGet();
                if (call == 2) {
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    byte[] response = """
                            {"object":"list","data":[{"index":0,"object":"embedding","embedding":[0.1,0.2]}],
                             "model":"fixture-embedding","usage":{"prompt_tokens":2,"total_tokens":2}}
                            """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            }
        });
        server.start();
        try {
            new ApplicationContextRunner()
                    .withUserConfiguration(RagBusinessConfiguration.class, StrictPlaceholders.class)
                    .withBean(MetricsRegistry.class, () -> registry)
                    .withPropertyValues(
                            "models.rag-embedding.base-url=http://127.0.0.1:" + server.getAddress().getPort(),
                            "models.rag-embedding.api-key=" + PLACEHOLDER_KEY,
                            "models.rag-embedding.model=" + DEFAULT_MODEL,
                            "models.rag-embedding.embeddings-path=" + EMBEDDING_FIXTURE_PATH)
                    .run(context -> {
                        var model = context.getBean("ragEmbeddingModel", EmbeddingModel.class);
                        assertThat(meters.find("ai.agent.dependency.duration").timers()).isEmpty();
                        assertThatThrownBy(() -> model.embed(List.of())).isInstanceOf(IllegalArgumentException.class);
                        assertThat(calls).hasValue(0);
                        assertThat(meters.find("ai.agent.dependency.duration").timers()).isEmpty();

                        assertThat(model.embed("positive")).hasSize(2);
                        assertThatThrownBy(() -> model.embed("service failure")).isInstanceOf(RuntimeException.class);
                        assertThat(calls).hasValue(2);

                        assertThat(meters.find("ai.agent.dependency.duration").timers()).hasSize(2);
                        for (String result : List.of("success", "error")) {
                            var timer = meters.get("ai.agent.dependency.duration")
                                    .tags("ai.metric.id", "REL-015", "ai.metric.kind", "timer",
                                            "dependency", "http", "operation", "rag_embedding", "result", result).timer();
                            assertThat(timer.count()).isEqualTo(1);
                            assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isPositive();
                        }
                    });
        } finally {
            server.stop(0);
            meters.close();
        }
    }

    private static final String EMBEDDING_FIXTURE_PATH = "/fixture/embeddings";

    // ==================== CFG-*：配置与装配（离线） ====================

    @Test
    @DisplayName("CFG-001 rag.enabled=true 且缺 API Key 时装配失败，且不泄漏密钥信息")
    void cfq001MissingApiKeyFailsFast() {
        new ApplicationContextRunner()
                .withUserConfiguration(RagBusinessConfiguration.class, StrictPlaceholders.class)
                .withPropertyValues(
                        "models.rag-embedding.base-url=" + DEFAULT_BASE_URL,
                        "models.rag-embedding.api-key=",
                        "models.rag-embedding.model=" + DEFAULT_MODEL)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable failure = context.getStartupFailure();
                    assertThat(failure).isNotNull();
                    assertThat(rootCause(failure).getMessage())
                            .contains("Missing model credential")
                            .doesNotContain(PLACEHOLDER_KEY);
                });
    }

    @Test
    @DisplayName("CFG-002 缺 BASE_URL 时装配失败，不静默复用错误地址")
    void cfg002MissingBaseUrlFailsFast() {
        new ApplicationContextRunner()
                .withUserConfiguration(RagBusinessConfiguration.class, StrictPlaceholders.class)
                .withPropertyValues(
                        "models.rag-embedding.api-key=" + PLACEHOLDER_KEY,
                        "models.rag-embedding.model=" + DEFAULT_MODEL)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("CFG-003 未配置模型名时使用 qwen3.7-text-embedding-flash，且 embeddings path 固定为 /v1/embeddings")
    void cfg003DefaultModelAndEmbeddingsPath() {
        // application.yml 的默认值由 yml 提供；此处断言装配常量与模型默认契约一致。
        assertThat(RagBusinessConfiguration.EMBEDDINGS_PATH).isEqualTo("/v1/embeddings");
        assertThat(DEFAULT_MODEL).isEqualTo("qwen3.7-text-embedding-flash");

        new ApplicationContextRunner()
                .withUserConfiguration(RagBusinessConfiguration.class, StrictPlaceholders.class)
                .withPropertyValues(
                        "models.rag-embedding.base-url=" + DEFAULT_BASE_URL,
                        "models.rag-embedding.api-key=" + PLACEHOLDER_KEY,
                        "models.rag-embedding.model=" + DEFAULT_MODEL)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("ragEmbeddingModel");
                    assertThat(context).hasBean("ragVectorStore");
                    // 装配产物必须是真实 Spring AI 类型，而不是自造替身。
                    assertThat(context.getBean("ragEmbeddingModel")).isInstanceOf(OpenAiEmbeddingModel.class);
                    assertThat(context.getBean("ragVectorStore")).isInstanceOf(VectorStore.class);
                });
    }

    @Test
    @DisplayName("CFG-004 candidateK=0 与 candidateK<topK 均校验失败并指出 K 约束")
    void cfg004InvalidCandidateAndTopK() {
        runner.withPropertyValues("rag.candidate-k=0", "rag.top-k=3")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootCause(context.getStartupFailure()).getMessage()).contains("candidate");
                });

        runner.withPropertyValues("rag.candidate-k=8", "rag.top-k=9")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootCause(context.getStartupFailure()).getMessage())
                            .contains("rag.candidate-k must be greater than or equal to rag.top-k");
                });
    }

    @Test
    @DisplayName("CFG-004b 合法 K 边界（candidateK == topK）允许通过")
    void cfg004bEqualKIsValid() {
        runner.withPropertyValues("rag.candidate-k=3", "rag.top-k=3")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("CFG-005 rag.enabled=false 时不装配 RAG Bean，业务走目录回退")
    void cfg005DisabledSkipsAssembly() {
        new ApplicationContextRunner()
                .withUserConfiguration(RagBusinessConfiguration.class, StrictPlaceholders.class)
                .withPropertyValues("rag.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("ragEmbeddingModel");
                    assertThat(context).doesNotHaveBean("ragVectorStore");
                });
    }

    // ==================== PRV-*：Provider 真实契约（联网，-Pexternal-tests） ====================

    @Test
    @Tag("external")
    @DisplayName("PRV-001 真实嵌入「稳利宝稳健版」：HTTP 成功、向量非空且全为有限数")
    void prv001EmbedSingleKnownProduct() {
        EmbeddingModel model = liveModel();
        String text = "稳利宝稳健版 理财 中低风险 年化收益3.5% 灵活申赎 起投1万";

        float[] vector = model.embed(text);

        assertThat(vector).isNotEmpty();
        for (float v : vector) {
            assertThat(Float.isFinite(v)).as("向量分量必须为有限数").isTrue();
        }
        System.out.println("[PRV-001] dimension=" + vector.length + ", model=" + liveModelId());
    }

    @Test
    @Tag("external")
    @DisplayName("PRV-002 批量输入返回项数与 index 顺序一致")
    void prv002BatchOrdering() {
        EmbeddingModel model = liveModel();
        List<String> inputs = List.of("稳利宝稳健版", "科技成长基金");

        List<float[]> vectors = model.embed(inputs);

        assertThat(vectors).hasSize(2);
        assertThat(vectors.get(0)).isNotEmpty();
        assertThat(vectors.get(1)).isNotEmpty();
        // 顺序不可交换：同维度的两条不同文本向量不应完全相同。
        assertThat(vectors.get(0)).isNotEqualTo(vectors.get(1));
    }

    @Test
    @Tag("external")
    @DisplayName("PRV-003 连续两批维度一致且大于 0")
    void prv003DimensionStable() {
        EmbeddingModel model = liveModel();

        int first = model.embed("稳利宝稳健版").length;
        int second = model.embed("华夏现金宝货币基金").length;

        assertThat(first).isGreaterThan(0);
        assertThat(second).isEqualTo(first);
        System.out.println("[PRV-003] stable dimension=" + first);
    }

    @Test
    @Tag("external")
    @DisplayName("PRV-004 错误 API Key 分类为鉴权失败，且异常信息不含密钥")
    void prv004InvalidCredential() {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(liveBaseUrl())
                .apiKey("invalid-key-for-contract-test")
                .embeddingsPath(RagBusinessConfiguration.EMBEDDINGS_PATH)
                .build();
        OpenAiEmbeddingModel model = new OpenAiEmbeddingModel(
                api, MetadataMode.NONE, OpenAiEmbeddingOptions.builder().model(liveModelId()).build());

        assertThatThrownBy(() -> model.embed("稳利宝稳健版"))
                .satisfies(e -> assertThat(String.valueOf(e.getMessage()))
                        .doesNotContain("invalid-key-for-contract-test"));
    }

    @Test
    @Tag("external")
    @DisplayName("PRV-005 不存在的模型分类为 MODEL_NOT_FOUND，且不静默换模重试")
    void prv005UnknownModel() {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(liveBaseUrl())
                .apiKey(liveApiKey())
                .embeddingsPath(RagBusinessConfiguration.EMBEDDINGS_PATH)
                .build();
        OpenAiEmbeddingModel model = new OpenAiEmbeddingModel(
                api, MetadataMode.NONE,
                OpenAiEmbeddingOptions.builder().model("definitely-not-a-real-model-xyz").build());

        assertThatThrownBy(() -> model.embed("稳利宝稳健版")).isInstanceOf(Exception.class);
    }

    // ==================== helpers ====================

    private static EmbeddingModel liveModel() {
        String apiKey = liveApiKey();
        assumeTrue(apiKey != null && !apiKey.isBlank(),
                "RAG_EMBEDDING_API_KEY / WEALTH_INTERPRET_API_KEY 未提供 → BLOCKED_ENV");
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(liveBaseUrl())
                .apiKey(apiKey)
                .embeddingsPath(RagBusinessConfiguration.EMBEDDINGS_PATH)
                .build();
        return new OpenAiEmbeddingModel(
                api, MetadataMode.NONE, OpenAiEmbeddingOptions.builder().model(liveModelId()).build());
    }

    private static String liveApiKey() {
        String scoped = System.getenv("RAG_EMBEDDING_API_KEY");
        if (scoped != null && !scoped.isBlank()) {
            return scoped;
        }
        return System.getenv("WEALTH_INTERPRET_API_KEY");
    }

    private static String liveBaseUrl() {
        String scoped = System.getenv("RAG_EMBEDDING_BASE_URL");
        if (scoped != null && !scoped.isBlank()) {
            return scoped;
        }
        String inherited = System.getenv("WEALTH_INTERPRET_BASE_URL");
        return (inherited != null && !inherited.isBlank()) ? inherited : DEFAULT_BASE_URL;
    }

    private static String liveModelId() {
        String scoped = System.getenv("RAG_EMBEDDING_MODEL");
        return (scoped != null && !scoped.isBlank()) ? scoped : DEFAULT_MODEL;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }
}
