package com.mobileagent.app.observability.rag;

import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagOutcomeRecorder;
import com.mobileagent.app.rag.RagPipeline;
import com.mobileagent.app.rag.ReRanker;
import com.mobileagent.app.rag.adapter.LocalProductMetadataReRanker;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreDocumentRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RAG 埋点层 Spring 装配。
 *
 * <p>把「最小参考实现」套上埋点装饰器，组装 {@link RagPipeline}：
 * <pre>
 *   MinimalReferenceRetriever  → ObsDocumentRetriever  (装饰)
 *   MinimalReferenceReRanker   → ObsReRanker          (装饰)
 *   ObsDocumentRetriever + ObsReRanker → RagPipeline
 * </pre>
 *
 * <p>返回的 Bean 类型是接口（{@link DocumentRetriever} / {@link ReRanker}），业务方仅依赖接口，
 * 将来接真实 VectorStore / 重排模型时只需替换 {@link #ragRetriever} / {@link #ragReRanker} 内部的
 * 实现，装饰器与编排层零改动（扩展点）。
 *
 * <p>本配置<b>始终加载</b>（与既有 {@code ModelConfig} 一致），埋点层作为独立基础设施存在；
 * 仅诊断端点 {@link RagController} 经 {@code @Profile("dev")} + {@code observability.rag.reference.enabled}
 * 双重守卫，生产不暴露、不侵入真实问答链路。
 */
@Slf4j
@Configuration
public class RagConfig {

    /** 种子语料（参考检索器的知识源） */
    @Bean
    public RagSampleCorpus ragSampleCorpus() {
        return new RagSampleCorpus();
    }

    /**
     * 参考检索器：MinimalReferenceRetriever 套 ObsDocumentRetriever 装饰器。
     * 返回 DocumentRetriever 接口，业务方零感知埋点。
     */
    @Bean
    public DocumentRetriever ragRetriever(RagSampleCorpus corpus, RagMetrics ragMetrics) {
        MinimalReferenceRetriever base = new MinimalReferenceRetriever(corpus);
        ObsDocumentRetriever obs = new ObsDocumentRetriever(base, ragMetrics,
                "minimal-reference", RagObservationLabels.referenceCorpus(),
                RagConstants.DEFAULT_AGENT_LAYER, "MinimalReferenceRetriever");
        log.info("[RagConfig] ragRetriever built: MinimalReferenceRetriever wrapped by ObsDocumentRetriever");
        return obs;
    }

    /**
     * 参考重排器：MinimalReferenceReRanker 套 ObsReRanker 装饰器。
     */
    @Bean
    public ReRanker ragReRanker(RagMetrics ragMetrics) {
        MinimalReferenceReRanker base = new MinimalReferenceReRanker();
        ObsReRanker obs = new ObsReRanker(base, ragMetrics,
                "minimal-reference", RagObservationLabels.referenceCorpus(),
                RagConstants.DEFAULT_AGENT_LAYER, "MinimalReferenceReRanker");
        log.info("[RagConfig] ragReRanker built: MinimalReferenceReRanker wrapped by ObsReRanker");
        return obs;
    }

    /**
     * 编排器：持有装饰后的检索器 / 重排器，并承担<b>唯一的命中判定</b>（设计 v1.1 §5.3）。
     *
     * <p>阈值与知识版本用 {@code @Value} 直接解析，而不是注入 {@code RagProperties}：
     * 本配置<b>始终加载</b>（无 {@code @Profile}），而 {@code RagProperties} 只在
     * {@code rag.enabled=true} 时装配。若在此强依赖它，关闭 RAG 会让整个应用起不来，
     * 违反 CFG-005「{@code rag.enabled=false} 时业务目录回退仍可用」。
     *
     * <p>本 Bean 服务的是<b>诊断端点</b>（最小参考语料）。真实业务的编排器由
     * {@code RagRetrievalConfiguration} 基于下面两个 {@code businessRag*} Bean 组装，
     * 两条路径互不影响：诊断端点的参考语料与治理指标基线都不会被业务切换改动。
     */
    @Bean
    public RagPipeline ragPipeline(DocumentRetriever ragRetriever, ReRanker ragReRanker,
                                   RagOutcomeRecorder ragOutcomeRecorder,
                                   @Value("${rag.min-score:0.62}") double minScore,
                                   @Value("${rag.index-name:demo-product-catalog-v1}") String knowledgeVersion) {
        return new RagPipeline(ragRetriever, ragReRanker, minScore, knowledgeVersion, ragOutcomeRecorder);
    }

    // ==================== 真实业务链路的埋点装配 ====================

    /**
     * RUN-006 受控标签 {@code vector_store} 的取值（设计 §7.1）。
     *
     * <p>标签值属于告警基线的一部分，改名等同于改口径，不要顺手"美化"。
     */
    static final String BUSINESS_RETRIEVER_NAME = "simple";

    /** RUN-007 受控标签 {@code rerank_model} 的取值（设计 §7.1）。 */
    static final String BUSINESS_RERANKER_NAME = "local-product-metadata-v1";

    /**
     * 业务检索器：{@code SimpleVectorStoreDocumentRetriever} 套 {@link ObsDocumentRetriever}。
     *
     * <p>暴露为 {@code DocumentRetriever} 接口，业务侧的装配（{@code RagRetrievalConfiguration}）
     * 因此只依赖核心接口，不必 import 观测包 —— 这正是"装饰器模式 + 限定名注入"用来维持
     * 依赖单向的手段（设计 §3.1）。
     *
     * <p>条件与 {@code RagRetrievalConfiguration} 完全对齐：{@code rag.enabled=false} 时
     * 基础实现不装配，本 Bean 也必须一起消失，否则会以"缺依赖"的形式让应用启动失败。
     */
    @Bean("businessRagRetriever")
    @ConditionalOnProperty(prefix = "rag", name = "enabled", havingValue = "true", matchIfMissing = true)
    public DocumentRetriever businessRagRetriever(SimpleVectorStoreDocumentRetriever ragDocumentRetriever,
                                                 RagMetrics ragMetrics,
                                                 @Value("${rag.index-name:demo-product-catalog-v1}") String indexName) {
        ObsDocumentRetriever obs = new ObsDocumentRetriever(ragDocumentRetriever, ragMetrics,
                BUSINESS_RETRIEVER_NAME,
                RagObservationLabels.of(indexName, BUSINESS_RETRIEVER_NAME),
                RagConstants.DEFAULT_AGENT_LAYER, "SimpleVectorStoreDocumentRetriever");
        log.info("[RagConfig] businessRagRetriever built: {} wrapped by ObsDocumentRetriever, collection={}",
                ragDocumentRetriever.getClass().getSimpleName(), indexName);
        return obs;
    }

    /** 业务精排器：{@code LocalProductMetadataReRanker} 套 {@link ObsReRanker}。 */
    @Bean("businessRagReRanker")
    @ConditionalOnProperty(prefix = "rag", name = "enabled", havingValue = "true", matchIfMissing = true)
    public ReRanker businessRagReRanker(LocalProductMetadataReRanker ragProductMetadataReRanker,
                                        RagMetrics ragMetrics,
                                        @Value("${rag.index-name:demo-product-catalog-v1}") String indexName) {
        ObsReRanker obs = new ObsReRanker(ragProductMetadataReRanker, ragMetrics,
                BUSINESS_RERANKER_NAME,
                RagObservationLabels.of(indexName, BUSINESS_RERANKER_NAME),
                RagConstants.DEFAULT_AGENT_LAYER, "LocalProductMetadataReRanker");
        log.info("[RagConfig] businessRagReRanker built: {} wrapped by ObsReRanker, collection={}",
                ragProductMetadataReRanker.getClass().getSimpleName(), indexName);
        return obs;
    }
}
