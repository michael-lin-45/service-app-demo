package com.mobileagent.app.rag.config;

import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.RagDocumentSource;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.RagOutcomeRecorder;
import com.mobileagent.app.rag.RagPipeline;
import com.mobileagent.app.rag.ReRanker;
import com.mobileagent.app.config.ModelConfig;
import com.mobileagent.app.rag.adapter.XfyunReRanker;
import org.springframework.beans.factory.annotation.Value;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreDocumentRetriever;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreIndexManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 业务 RAG <b>检索链路</b>装配（设计 v1.1 §4.2、§5、§6.1）。
 *
 * <p>与 {@link RagBusinessConfiguration} 的分工：后者只负责"Provider 契约与最小装配"
 * （Embedding 客户端 + 空的向量容器，由 CFG-001~005 逐条钉住）；本类负责把
 * <b>文档源 → 索引生命周期 → 检索器 → 精排器 → 业务门面</b>串成可运行链路。
 * 拆成两个类的直接原因：CFG-00x 用 {@code ApplicationContextRunner} 只加载
 * {@link RagBusinessConfiguration}，若把依赖 {@code RagOutcomeRecorder} 等外部 Bean 的
 * 链路装配混进去，那几个最小上下文会因缺 Bean 而启动失败 —— 测试会以"配置校验失败"的名义
 * 报错，把真正的装配问题藏起来。
 *
 * <p><b>依赖方向</b>：本类只依赖 {@code app.rag} 内的接口（{@link DocumentRetriever} /
 * {@link ReRanker} / {@link RagOutcomeRecorder}），埋点装饰器的实例由
 * {@code observability.rag.RagConfig} 提供并在此按<b>限定名</b>注入。
 * 于是 {@code app.rag → observability.rag} 的反向依赖不会形成（设计 §3.1）。
 *
 * <p>{@code rag.enabled=false} 时本类整体不装配：业务走目录结构化回退，
 * 且不产生任何 RAG 查询指标（CFG-005 / ANS-006）。
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(RagProperties.class)
@ConditionalOnProperty(prefix = "rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RagRetrievalConfiguration {

    /** 知识源：推荐与 RAG 共用的 Demo 产品目录 Reader。 */
    @Bean
    public ProductCatalogDocumentSource productCatalogDocumentSource(
            SharedProductCatalogReader sharedProductCatalogReader) {
        return new ProductCatalogDocumentSource(sharedProductCatalogReader);
    }

    /**
     * 索引生命周期管理器。
     *
     * <p>{@code storeFactory} 每次都取一个<b>全新</b>的向量容器（{@code ragVectorStore} 声明为
     * prototype）：构建写在临时 store 上，全部成功后才原子换引用发布。
     */
    @Bean
    public SimpleVectorStoreIndexManager ragIndexManager(
            RagDocumentSource productCatalogDocumentSource,
            @Qualifier("ragEmbeddingModel") EmbeddingModel ragEmbeddingModel,
            @Qualifier("ragVectorStore") ObjectProvider<VectorStore> ragVectorStore,
            RagProperties ragProperties) {
        SimpleVectorStoreIndexManager manager = new SimpleVectorStoreIndexManager(
                productCatalogDocumentSource,
                ragEmbeddingModel,
                ragVectorStore::getObject,
                ragProperties.getEmbeddingBatchSize(),
                ragProperties.getInitializationTimeout());
        log.info("[RagRetrievalConfiguration] ragIndexManager built: indexName={}, batchSize={}, timeout={}",
                ragProperties.getIndexName(), ragProperties.getEmbeddingBatchSize(),
                ragProperties.getInitializationTimeout());
        return manager;
    }

    /**
     * {@code ApplicationReadyEvent} 之后异步建索引（设计 §4.2）。
     *
     * <p>异步的原因：48 篇文档的嵌入是网络往返，放在启动主线程会拖长就绪时间；
     * 而这段窗口内业务照常可用 —— 查询侧看到"索引未就绪"就走受控回退，不阻塞用户。
     * {@code rag.index-bootstrap-enabled=false} 仅关闭启动时提交，不影响检索相关 Bean 的装配。
     */
    @Bean
    @ConditionalOnProperty(prefix = "rag", name = "index-bootstrap-enabled", havingValue = "true", matchIfMissing = true)
    public ApplicationListener<ApplicationReadyEvent> ragIndexBootstrapListener(
            SimpleVectorStoreIndexManager ragIndexManager) {
        return event -> {
            boolean submitted = ragIndexManager.onApplicationReady();
            log.info("[RagRetrievalConfiguration] index bootstrap submitted={}", submitted);
        };
    }

    /**
     * 检索器（真实实现，未装饰）。
     *
     * <p>索引以供应器传入而不是固定引用：重建是"原子换引用"，固定引用会让重建后的查询
     * 永远读不到新索引。索引未就绪时供应器返回 {@code null}，由检索器显式失败 → ERROR。
     */
    @Bean
    public SimpleVectorStoreDocumentRetriever ragDocumentRetriever(
            SimpleVectorStoreIndexManager ragIndexManager,
            ProductCatalogDocumentSource productCatalogDocumentSource,
            RagProperties ragProperties) {
        return new SimpleVectorStoreDocumentRetriever(ragIndexManager::publishedStore,
                ragProperties.getIndexName(), productCatalogDocumentSource);
    }

    @Bean
    public XfyunReRanker ragProductReRanker(
            @Value("${models.rag-rerank.url}") String url,
            @Value("${models.rag-rerank.model}") String model,
            @Value("${models.rag-rerank.api-key}") String apiKey) {
        return new XfyunReRanker(url, model, ModelConfig.requireCredential("models.rag-rerank.api-key", apiKey));
    }

    /**
     * 业务知识检索门面。
     *
     * <p>传入的是<b>已装饰</b>的检索器 / 精排器（{@code businessRagRetriever} /
     * {@code businessRagReRanker}），因此 RUN-006 / RUN-007 与 RAG Span 在任何一次真实业务解读
     * 里都会自然产生，业务代码零感知埋点。
     */
    @Bean
    public RagKnowledgeService ragKnowledgeService(
            @Qualifier("businessRagRetriever") DocumentRetriever businessRagRetriever,
            @Qualifier("businessRagReRanker") ReRanker businessRagReRanker,
            RagOutcomeRecorder ragOutcomeRecorder,
            ProductCatalogDocumentSource productCatalogDocumentSource,
            RagProperties ragProperties) {
        RagPipeline pipeline = new RagPipeline(businessRagRetriever, businessRagReRanker,
                ragProperties.getMinScore(), ragProperties.getIndexName(), ragOutcomeRecorder);
        log.info("[RagRetrievalConfiguration] RagKnowledgeService built: indexName={}, minScore={}, candidateK={}, topK={}",
                ragProperties.getIndexName(), ragProperties.getMinScore(),
                ragProperties.getCandidateK(), ragProperties.getTopK());
        return new ProductCatalogRagKnowledgeService(pipeline, productCatalogDocumentSource,
                ragProperties.getCandidateK(), ragProperties.getTopK());
    }
}
