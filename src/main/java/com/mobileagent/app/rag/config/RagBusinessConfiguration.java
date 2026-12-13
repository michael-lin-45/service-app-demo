package com.mobileagent.app.rag.config;

import com.mobileagent.app.config.ModelConfig;
import com.mobileagent.app.observability.MetricsRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Duration;

/**
 * 业务 RAG 装配（设计 v1.1 §4、§8）。
 *
 * <p>与观测层 {@code observability.rag.RagConfig} 的分工：
 * <ul>
 *   <li>本类负责<b>真实实现</b>：Embedding 客户端、内存向量索引、产品文档源、精排器、业务门面；</li>
 *   <li>{@code observability.rag.RagConfig} 负责<b>埋点装饰</b>：把真实实现包进 Obs 装饰器。</li>
 * </ul>
 *
 * <p><b>装配严格性（设计 §6.3）</b>：{@code rag.enabled=true} 时这两个 Bean 是必需依赖。
 * API Key 缺失必须让启动失败，不允许退化为"静默无 RAG"。这与既有 {@code ModelConfig}
 * 的 {@link ModelConfig#requireCredential} 策略一致。
 *
 * <p>{@code rag.enabled=false} 时本类整体不装配，业务走目录结构化回退，且不产生任何
 * RAG 查询指标样本（CFG-005 / ANS-006）。
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(RagProperties.class)
@ConditionalOnProperty(prefix = "rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RagBusinessConfiguration {

    @Autowired(required = false)
    private MetricsRegistry metrics;

    /**
     * Embedding 兼容端点的默认相对路径；显式指定而非依赖框架默认值（设计 §4.1）。
     *
     * <p>声明为 {@code public} 是为了让 Provider 契约测试（{@code com.mobileagent.app.rag}
     * 包下的 {@code EmbeddingProviderContractTest}）能以同一常量构造真实客户端，
     * 避免测试与生产两条路径各写一份字面量、日后改一处漏一处。
     *
     * <p><b>为什么路径要可配</b>：Spring AI 的 {@code OpenAiApi} 把 {@code embeddingsPath}
     * 直接作为相对 URI 拼到 {@code baseUrl} 之后（{@code RestClient.baseUrl(baseUrl).post().uri(embeddingsPath)}）。
     * 因此换到「完整路径是 {@code /v2/embeddings}」的供应商时，把整段路径塞进 base-url 会得到
     * {@code /v2/embeddings/v1/embeddings}。正确做法是 base-url 只到 host，路径由
     * {@code models.rag-embedding.embeddings-path} 覆盖；不配置时仍走本常量，现有阿里云端点行为不变。
     */
    public static final String EMBEDDINGS_PATH = "/v1/embeddings";

    /**
     * RAG 文本嵌入模型（{@code qwen3.7-text-embedding-flash}）。
     *
     * <p>显式只尝试一次，避免三参构造使用 Spring AI 的默认退避重试。
     * Provider 不可用时交由索引状态机或查询链路处理目录回退。
     */
    @Bean("ragEmbeddingModel")
    public EmbeddingModel ragEmbeddingModel(
            @Value("${models.rag-embedding.base-url}") String baseUrl,
            @Value("${models.rag-embedding.api-key}") String apiKey,
            @Value("${models.rag-embedding.model}") String model,
            @Value("${models.rag-embedding.embeddings-path:" + EMBEDDINGS_PATH + "}") String embeddingsPath) {
        // 只记录非敏感定位信息；API Key 绝不进日志（CFG-001 / MET-007）。
        log.info("[RagBusinessConfiguration] ragEmbeddingModel: baseUrl={}, model={}, embeddingsPath={}",
                baseUrl, model, embeddingsPath);

        OpenAiApi api = OpenAiApi.builder()
                .restClientBuilder(embeddingRestClientBuilder())
                .baseUrl(baseUrl)
                .apiKey(ModelConfig.requireCredential("models.rag-embedding.api-key", apiKey))
                .embeddingsPath(embeddingsPath)
                .build();

        return new OpenAiEmbeddingModel(
                api,
                MetadataMode.NONE,
                OpenAiEmbeddingOptions.builder().model(model).build(),
                RetryTemplate.builder().maxAttempts(1).build());
    }

    /**
     * Embedding 专用 RestClient —— <b>必须显式指定 JDK request factory</b>。
     *
     * <p>裸 {@code RestClient.builder()} 没有 requestFactory，Spring 会按 classpath 落到
     * reactor-netty。本机实测（VPN 用 fake-ip 劫持 DNS，模型域名解析成 198.18.0.67）：</p>
     * <ul>
     *   <li>reactor-netty 对 {@code POST /v2/embeddings} 约 11s 后抛
     *       {@code io.netty.handler.timeout.ReadTimeoutException}，索引每次
     *       {@code batchesWritten=0}、{@code state=DEGRADED}；</li>
     *   <li>同一端点、同一凭据，JDK HttpClient 481ms 返回 200（768 维向量）；</li>
     *   <li>聊天链路本来就显式用 {@code ClientHttpRequestFactoryBuilder.jdk()}。</li>
     * </ul>
     * <p>所以这里与聊天链路对齐，而不是把 index 失败误判成"模型不可用"。
     * 读超时取 60s：一次批量 16 条 embedding 正常约 1s，留足冷启动余量。</p>
     */
    private RestClient.Builder embeddingRestClientBuilder() {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(10))
                .withReadTimeout(Duration.ofSeconds(60));
        return RestClient.builder()
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(settings))
                .observationRegistry(embeddingObservations());
    }

    private ObservationRegistry embeddingObservations() {
        if (metrics == null) {
            return ObservationRegistry.NOOP;
        }
        ObservationRegistry observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(new ObservationHandler<ClientRequestObservationContext>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ClientRequestObservationContext;
            }

            @Override
            public void onStart(ClientRequestObservationContext context) {
                context.put(this, System.nanoTime());
            }

            @Override
            public void onStop(ClientRequestObservationContext context) {
                long started = context.get(this);
                try {
                    metrics.recordCatalogDuration("REL-015", Duration.ofNanos(System.nanoTime() - started),
                            "dependency", "http", "operation", "rag_embedding",
                            "result", responseSucceeded(context) ? "success" : "error");
                } catch (RuntimeException unavailableMetric) {
                    // Telemetry must not change the transport outcome.
                }
            }
        });
        return observations;
    }

    private static boolean responseSucceeded(ClientRequestObservationContext context) {
        try {
            return context.getError() == null && context.getResponse() != null
                    && context.getResponse().getStatusCode().is2xxSuccessful();
        } catch (IOException unreadableStatus) {
            return false;
        }
    }

    /**
     * 内存向量索引容器。每次进程启动重建，不把派生向量当作新的产品事实源（设计 §4.2）。
     *
     * <p><b>为什么是 {@code prototype}</b>：索引重建要求"写入全新的临时 store，全部批次成功后
     * 才原子换引用发布"（见 {@code SimpleVectorStoreIndexManager}）。若本 Bean 是单例，
     * 重建就会往正在被查询的同一个 store 上写，半成品对查询可见 —— 这恰恰是原子发布要避免的。
     * 故声明为 prototype：每个构建者各取一个全新容器。
     */
    @Bean("ragVectorStore")
    @Scope("prototype")
    public VectorStore ragVectorStore(EmbeddingModel ragEmbeddingModel) {
        return SimpleVectorStore.builder(ragEmbeddingModel).build();
    }
}
