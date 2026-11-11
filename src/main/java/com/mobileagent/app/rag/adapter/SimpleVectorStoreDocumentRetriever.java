package com.mobileagent.app.rag.adapter;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.MatchType;
import com.mobileagent.app.rag.RagDocument;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 基于 {@code SimpleVectorStore} 的混合候选检索器（设计 v1.1 §5.1）。
 *
 * <p>「混合」的含义是把两类证据合到同一个候选集：
 * <ol>
 *   <li><b>向量召回</b>：用文本嵌入查询内存索引，取前 {@code candidateK} 篇；</li>
 *   <li><b>确定性实体补入</b>：用 {@link ProductCatalog#find(String)} 做结构化归一化。
 *       若命中的产品文档没进向量 Top-K，就把它补进候选集 —— 因为"目录里登记过的产品"
 *       是<b>已知事实</b>，不该由向量模型的小数点决定它能不能被解读。</li>
 * </ol>
 *
 * <p><b>不伪造分数</b>：补入的目录文档分值是文档源给的 {@code 0.0}，而不是什么"为了排在前面
 * 所以给 1.0"。它排前面靠的是 {@code match_type} 这一结构化证据（见 {@link LocalProductMetadataReRanker}），
 * 而不是伪造的相似度。这条约束由 RRK-004 守护。
 *
 * <p><b>为什么 match_type 判定放在这里而不是精排器里</b>：精排器只负责"排序"，不该
 * 反查产品目录；而检索器本来就要调 {@code ProductCatalog.find}，判定所需的上下文在这里是现成的。
 *
 * <p>本类不持有可变状态，可安全并发调用。
 */
@Slf4j
public class SimpleVectorStoreDocumentRetriever implements DocumentRetriever {
    private static final com.fasterxml.jackson.databind.ObjectMapper SOURCE_JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final java.util.concurrent.atomic.AtomicLong SOURCE_SEQUENCE = new java.util.concurrent.atomic.AtomicLong();

    /** Read-only evidence. Raw vector score remains nullable; post-conversion score is named separately. */
    private void sourceEvidence(String stage, long invocation, String query, int topK,
                                List<?> docs, String entityCode, boolean supplemented, String errorType) {
        try {
            var context = io.opentelemetry.api.trace.Span.current().getSpanContext();
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("stage", stage);
            evidence.put("pid", ProcessHandle.current().pid());
            evidence.put("retrievalInvocation", invocation);
            evidence.put("traceId", context.isValid() ? context.getTraceId() : null);
            evidence.put("spanId", context.isValid() ? context.getSpanId() : null);
            evidence.put("querySha256", java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(query.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
            evidence.put("knowledgeVersion", collection);
            evidence.put("requestedTopK", topK);
            evidence.put("resolvedEntityCode", entityCode);
            evidence.put("entitySupplemented", supplemented);
            evidence.put("errorType", errorType);
            List<Map<String, Object>> hits = new ArrayList<>();
            if (docs != null) for (Object value : docs) {
                if (value == null) continue;
                String id; Map<String, Object> metadata; Double rawScore = null; Double businessScore = null;
                if (value instanceof Document doc) {
                    id = doc.getId(); metadata = doc.getMetadata(); rawScore = doc.getScore();
                } else if (value instanceof RagDocument doc) {
                    id = doc.getId(); metadata = doc.getMetadata(); businessScore = doc.getScore();
                } else continue;
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("rank", hits.size() + 1);
                hit.put("documentId", id);
                hit.put("productCode", metadata == null ? null : metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE));
                hit.put("rawVectorScoreEvidence", sourceScoreEvidence(rawScore));
                hit.put("businessScoreEvidence", sourceScoreEvidence(businessScore));
                hit.put("matchType", MatchType.of(metadata).name());
                hit.put("sourceVersion", metadata == null ? null : metadata.get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION));
                hits.add(hit);
            }
            evidence.put("documents", docs == null ? null : hits);
            log.info("rag.source.stage {}", SOURCE_JSON.writeValueAsString(evidence));
        } catch (Exception unavailable) {
            log.warn("rag.source.stage unavailable errorType={}", unavailable.getClass().getSimpleName());
        }
    }

    /** Display-only precision plus a digest of the original nullable score. No original precision is exported.
     * Existing content/PII filters remain authoritative; this method only receives technical Double values. */
    private static Map<String, Object> sourceScoreEvidence(Double value) throws Exception {
        Map<String, Object> score = new LinkedHashMap<>();
        String kind = value == null ? "NULL" : Double.isNaN(value) ? "NAN"
                : value == Double.POSITIVE_INFINITY ? "POSITIVE_INFINITY"
                : value == Double.NEGATIVE_INFINITY ? "NEGATIVE_INFINITY" : "FINITE";
        score.put("valueKind", kind);
        score.put("displayScore", value != null && Double.isFinite(value)
                ? java.math.BigDecimal.valueOf(value).setScale(4, java.math.RoundingMode.HALF_UP).doubleValue() : null);
        score.put("displayPrecision", "DECIMAL_SCALE_4_HALF_UP");
        score.put("canonicalEncoding", "JAVA_DOUBLE_TO_HEX_STRING_V1");
        score.put("canonicalSha256Base64Url", value == null ? null : java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(
                        ("JAVA_DOUBLE_TO_HEX_STRING_V1:" + Double.toHexString(value))
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        score.put("originalValueExported", false);
        return score;
    }

    /** 调用方未指定 topK 时的兜底候选数（与 {@code rag.candidate-k} 默认值一致）。 */
    private static final int DEFAULT_CANDIDATE_K = 8;

    /** 目录中"无区分度"的取值，不参与词面匹配，否则几乎每句查询都会命中。 */
    private static final String GENERIC_FACET = "全部";

    private final Supplier<VectorStore> storeSupplier;
    private final String collection;
    private final ProductCatalogDocumentSource documentSource;

    /**
     * @param store      内存向量索引（固定引用；测试与单次构建场景使用）
     * @param collection 索引/集合名（用于日志与诊断，不参与匹配）
     */
    public SimpleVectorStoreDocumentRetriever(VectorStore store, String collection) {
        this(store, collection, new ProductCatalogDocumentSource());
    }

    /**
     * 测试用构造：注入自定义文档源，使补入文档的渲染方式与索引侧完全一致。
     *
     * @param store          内存向量索引
     * @param collection     索引名
     * @param documentSource 目录文档源（补入时复用其渲染，保证与索引内文档同构）
     */
    public SimpleVectorStoreDocumentRetriever(VectorStore store, String collection,
                                              ProductCatalogDocumentSource documentSource) {
        this(fixedStore(store), collection, documentSource);
    }

    /**
     * 生产用构造：索引以"供应器"而非固定引用传入。
     *
     * <p><b>为什么必须是供应器</b>：{@code SimpleVectorStoreIndexManager} 的重建是
     * "写入全新 store → 成功后原子替换引用"，固定引用会让重建后的查询永远读不到新索引
     * （表现为"重建成功但检索结果不变"这种极难排查的现象）。
     *
     * @param storeSupplier  每次检索时取"当前已发布索引"；返回 {@code null} 表示索引未就绪
     * @param collection     索引名（治理标签与日志用）
     * @param documentSource 目录文档源
     */
    public SimpleVectorStoreDocumentRetriever(Supplier<VectorStore> storeSupplier, String collection,
                                              ProductCatalogDocumentSource documentSource) {
        if (storeSupplier == null) {
            throw new IllegalArgumentException("vector store supplier must not be null");
        }
        if (documentSource == null) {
            throw new IllegalArgumentException("document source must not be null");
        }
        this.storeSupplier = storeSupplier;
        this.collection = (collection == null || collection.isBlank()) ? "unknown" : collection;
        this.documentSource = documentSource;
    }

    private static Supplier<VectorStore> fixedStore(VectorStore store) {
        if (store == null) {
            throw new IllegalArgumentException("vector store must not be null");
        }
        return () -> store;
    }

    @Override
    public List<RagDocument> retrieve(String query, int topK) {
        if (query == null || query.isBlank()) {
            // 空查询既不该打向量库，也不该被当成"检索到了 0 篇"而污染指标口径：
            // 调用方过滤空查询，这里只保持确定性返回。
            return List.of();
        }

        int candidateK = (topK > 0) ? topK : DEFAULT_CANDIDATE_K;
        long sourceInvocation = SOURCE_SEQUENCE.incrementAndGet();
        sourceEvidence("VECTOR_INPUT", sourceInvocation, query, candidateK, null, null, false, null);
        List<RagDocument> candidates;
        try {
            candidates = new ArrayList<>(vectorSearch(query, candidateK, sourceInvocation));
        } catch (RuntimeException failure) {
            sourceEvidence("VECTOR_ERROR", sourceInvocation, query, candidateK, null, null, false,
                    failure.getClass().getSimpleName());
            throw failure;
        }
        boolean sourceEntityAdded = false;
        String sourceEntityCode = null;

        Optional<ProductCatalog.Product> entity = ProductCatalog.find(query);
        if (entity.isPresent()) {
            ProductCatalog.Product product = entity.get();
            sourceEntityCode = product.code();
            MatchType entityMatch = classifyEntityMatch(query, product);

            boolean alreadyPresent = false;
            for (int i = 0; i < candidates.size(); i++) {
                if (product.code().equals(codeOf(candidates.get(i)))) {
                    candidates.set(i, withMatchType(candidates.get(i), entityMatch));
                    alreadyPresent = true;
                }
            }
            if (!alreadyPresent) {
                candidates.add(withMatchType(documentSource.toDocument(product), entityMatch));
                sourceEntityAdded = true;
                log.debug("[SimpleVectorStoreDocumentRetriever] backfilled catalog entity: code={}, matchType={}",
                        product.code(), entityMatch);
            }
        }

        // 未被任何目录实体覆盖的候选，按产品类型 / 投资方向做词面标注。
        // 这一档的意义：用户问"科技类的理财有哪些"时，向量候选虽无实体命中，但方向确实相关。
        for (int i = 0; i < candidates.size(); i++) {
            RagDocument candidate = candidates.get(i);
            if (MatchType.of(candidate.getMetadata()) == MatchType.NONE) {
                MatchType facet = classifyFacetMatch(query, candidate);
                if (facet != MatchType.NONE) {
                    candidates.set(i, withMatchType(candidate, facet));
                }
            }
        }

        sourceEvidence("POST_ENTITY_AUGMENTATION", sourceInvocation, query, candidateK, candidates,
                sourceEntityCode, sourceEntityAdded, null);

        if (log.isDebugEnabled()) {
            // 检索可复核性：候选、向量分、匹配方式逐条留痕（不含正文，避免把知识库内容写进日志）。
            List<String> trace = candidates.stream()
                    .map(d -> codeOf(d) + ":" + MatchType.of(d.getMetadata()) + ":" + d.getScore())
                    .toList();
            log.debug("[SimpleVectorStoreDocumentRetriever] candidates: queryChars={}, candidateK={}, docs={}",
                    query.length(), candidateK, trace);
        }

        return candidates;
    }

    // ==================== 向量召回 ====================

    private List<RagDocument> vectorSearch(String query, int candidateK, long sourceInvocation) {
        VectorStore store = storeSupplier.get();
        if (store == null) {
            // 索引未就绪（INITIALIZING/DEGRADED）时显式失败，而不是"安静地返回空候选"：
            // 后者会被记成 EMPTY，于是"索引坏了"在 QLT-011 里反而更好看。
            // 显式抛出 → 装饰器记 retrieval.error → RagPipeline 判 ERROR 并计入分母（设计 §6.3）。
            throw new IllegalStateException(
                    "RAG vector index is not ready, collection=" + collection);
        }
        List<Document> raw = store.similaritySearch(
                SearchRequest.builder().query(query).topK(candidateK).build());
        sourceEvidence("VECTOR_OUTPUT", sourceInvocation, query, candidateK, raw, null, false, null);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<RagDocument> out = new ArrayList<>(raw.size());
        for (Document d : raw) {
            if (d == null) {
                continue;
            }
            Map<String, Object> meta = (d.getMetadata() == null)
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(d.getMetadata());
            out.add(RagDocument.builder()
                    .id(d.getId())
                    .content(d.getText())
                    .metadata(meta)
                    // 向量分原样透传：null 视为"无分"，不臆造成好看的数。
                    .score(d.getScore() == null ? 0.0 : d.getScore())
                    .build());
        }
        return out;
    }

    // ==================== 匹配类型判定 ====================

    /**
     * 判定查询与目录实体的匹配方式。
     *
     * <p>先看精确命中（规范名 / 编码 / 别名），再看包含命中。
     * {@code ProductCatalog.find} 的包含匹配是"用户话里带了产品名"的常见形态
     * （如「帮我解读一下稳利宝稳健版」），此时按命中的具体键归类比笼统标成 {EXACT_NAME} 更准确。
     */
    private static MatchType classifyEntityMatch(String query, ProductCatalog.Product product) {
        String key = norm(query);
        if (key.isEmpty()) {
            return MatchType.EXACT_NAME;
        }
        if (key.equals(norm(product.code()))) {
            return MatchType.CODE;
        }
        if (key.equals(norm(product.name()))) {
            return MatchType.EXACT_NAME;
        }
        List<String> aliases = product.aliases() == null ? List.of() : product.aliases();
        for (String alias : aliases) {
            if (key.equals(norm(alias))) {
                return MatchType.ALIAS;
            }
        }

        // 包含匹配：按"最具体的命中键"归类
        if (key.contains(norm(product.code()))) {
            return MatchType.CODE;
        }
        for (String alias : aliases) {
            if (!alias.isBlank() && key.contains(norm(alias))) {
                return MatchType.ALIAS;
            }
        }
        // find() 只会因名称/编码/别名的包含匹配而命中，兜底按规范名处理。
        return MatchType.EXACT_NAME;
    }

    /** 查询词面是否包含该候选的产品类型或投资方向。 */
    private static MatchType classifyFacetMatch(String query, RagDocument doc) {
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return MatchType.NONE;
        }
        String key = norm(query);
        if (key.isEmpty()) {
            return MatchType.NONE;
        }
        String type = str(meta.get(ProductCatalogDocumentSource.METADATA_TYPE));
        String focus = str(meta.get(ProductCatalogDocumentSource.METADATA_FOCUS));
        if (containsFacet(key, type) || containsFacet(key, focus)) {
            return MatchType.TYPE_FOCUS;
        }
        return MatchType.NONE;
    }

    private static boolean containsFacet(String normalizedQuery, String facet) {
        String normalizedFacet = norm(facet);
        if (normalizedFacet.isEmpty() || GENERIC_FACET.equals(normalizedFacet)) {
            return false;
        }
        return normalizedQuery.contains(normalizedFacet);
    }

    // ==================== 工具 ====================

    /** 复制文档并写入 match_type，保持内容与分数逐字不变。 */
    private static RagDocument withMatchType(RagDocument src, MatchType matchType) {
        Map<String, Object> meta = (src.getMetadata() == null)
                ? new LinkedHashMap<>() : new LinkedHashMap<>(src.getMetadata());
        meta.put(MatchType.METADATA_KEY, matchType.name());
        return RagDocument.builder()
                .id(src.getId())
                .content(src.getContent())
                .metadata(meta)
                .score(src.getScore())
                .build();
    }

    private static String codeOf(RagDocument doc) {
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return null;
        }
        Object code = meta.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE);
        return code == null ? null : String.valueOf(code);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 与 {@code ProductCatalog} 内部归一化保持一致的键归一化（去全角空格与空白 + 小写）。 */
    private static String norm(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\u3000", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return "SimpleVectorStoreDocumentRetriever{collection=" + collection + '}';
    }
}
