package com.mobileagent.app.rag.adapter;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagKnowledgeResult;
import com.mobileagent.app.rag.RagKnowledgeService;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.RagPipeline;
import com.mobileagent.app.rag.RagRetrieveResult;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 以 {@link ProductCatalog} 为知识源的知识检索门面（设计 v1.1 §6.1、§6.3）。
 *
 * <p><b>为什么事实段只放一篇文档</b>：解读的目标产品是唯一的（{@code wealthInterpret.productName}），
 * 而风险等级、年化收益、期限、费率、起投、底层资产这些字段一旦混入第二篇文档，
 * 模型就可能把 A 产品的收益率配到 B 产品名下 —— 这是比"检索不到"严重得多的错误。
 * 因此本类固定选出「目标产品」的文档置于首位，Prompt 只用首位（见 {@link RagKnowledgeResult#evidenceText()}），
 * 其余候选保留在结果里供诊断与后续多产品对比扩展。
 *
 * <p><b>目标产品未进候选时不许拿别的产品顶替</b>：直接以目录渲染补齐该产品的文档
 * （与索引内正文同源同构），而不是把向量分最高的其他产品当成"依据"。
 *
 * <p><b>降级矩阵（§6.3）的落点</b>：
 * <pre>
 *   HIT          + 目录命中 → HIT          （用检索依据）
 *   EMPTY/ERROR  + 目录命中 → FALLBACK_HIT （只用结构化目录事实，fallbackEvidence）
 *   EMPTY/ERROR  + 目录不识别 → EMPTY      （业务层必须走受控无资料回答）
 *   rag.enabled=false        → 见 catalogFallbackOnly()（不进入 RAG，不产生查询指标）
 * </pre>
 *
 * <p><b>retrievalOutcome 一概如实回传</b>：ERROR 不会被改写成 EMPTY。指标口径宁可难看，
 * 也不能因为"故障看起来不好"而把故障从分母里抹掉。
 */
@Slf4j
public class ProductCatalogRagKnowledgeService implements RagKnowledgeService {

    /** 进入向量库的查询长度上限。超长问题只保留前段，避免把整篇聊天记录塞进嵌入请求。 */
    public static final int MAX_QUERY_CHARS = 200;

    /** 诊断键：本轮依据来自哪里。 */
    public static final String DIAG_EVIDENCE_SOURCE = "evidence_source";
    public static final String DIAG_FALLBACK_DOCUMENT_ID = "fallback_document_id";
    public static final String DIAG_FALLBACK_PRODUCT_CODE = "fallback_product_code";
    public static final String DIAG_FALLBACK_PRODUCT_NAME = "fallback_product_name";
    public static final String DIAG_FALLBACK_SOURCE_VERSION = "fallback_source_version";

    /** 依据来自向量检索结果。 */
    public static final String EVIDENCE_SOURCE_RAG = "RAG_KNOWLEDGE_BASE";

    /** 依据来自产品目录结构化事实（含"目标产品未被召回，用目录补齐"这一情形）。 */
    public static final String EVIDENCE_SOURCE_PRODUCT_CATALOG = "PRODUCT_CATALOG";

    /** 无任何依据。 */
    public static final String EVIDENCE_SOURCE_NONE = "NONE";

    private static final String DIAG_BUSINESS_OUTCOME = "business_outcome";
    private static final String DIAG_RETRIEVAL_OUTCOME = "retrieval_outcome";
    private static final String DIAG_CANDIDATE_COUNT = "candidate_count";
    public static final String DIAG_TARGET_PRODUCT_CODE = "target_product_code";
    public static final String DIAG_TARGET_PRODUCT_NAME = "target_product_name";

    /**
     * 银行卡号 / 账号：连续 12 位以上数字。
     *
     * <p>必须<b>先</b>于 11 位手机号规则执行：19 位的卡号若先被 {@code \d{11}} 吃掉前 11 位，
     * 剩下的 8 位会留在查询里 —— 脱敏做一半比不做更危险（看着像脱敏过，实际还带着账号片段）。
     */
    private static final String PATTERN_LONG_DIGITS = "\\d{12,}";

    /** 手机号：11 位，1 开头。 */
    private static final String PATTERN_PHONE = "1[3-9]\\d{9}";

    /** 金额：数字（可含千分位与小数）紧跟"元"。余额、转账金额都落在这里。 */
    private static final String PATTERN_AMOUNT = "\\d[\\d,]*(?:\\.\\d+)?\\s*元";

    private final RagPipeline pipeline;
    private final ProductCatalogDocumentSource documentSource;
    private final int candidateK;
    private final int topK;

    /**
     * @param pipeline       检索编排器（持有已装饰的检索器 / 精排器）
     * @param documentSource 目录文档源，用于"目标产品未被召回时以目录事实补齐"
     * @param candidateK     向量初检候选数
     * @param topK           精排后返回数
     */
    public ProductCatalogRagKnowledgeService(RagPipeline pipeline, ProductCatalogDocumentSource documentSource,
                                            int candidateK, int topK) {
        if (pipeline == null || documentSource == null) {
            throw new IllegalArgumentException("pipeline / documentSource must not be null");
        }
        if (candidateK < 1 || topK < 1 || candidateK < topK) {
            throw new IllegalArgumentException("invalid K: candidateK=" + candidateK + ", topK=" + topK);
        }
        this.pipeline = pipeline;
        this.documentSource = documentSource;
        this.candidateK = candidateK;
        this.topK = topK;
    }

    @Override
    public RagKnowledgeResult retrieve(String productName, String userQuestion) {
        Optional<ProductCatalog.Product> resolved = documentSource.findProduct(productName);
        String query = buildQuery(resolved, productName, userQuestion);

        log.info("[ProductCatalogRagKnowledgeService] retrieve: targetResolved={}, queryChars={}, candidateK={}, topK={}",
                resolved.isPresent(), query.length(), candidateK, topK);

        RagRetrieveResult retrieved = pipeline.retrieveAndRerank(query, candidateK, topK);
        return classify(resolved, retrieved);
    }

    /**
     * RAG 关闭（或门面 Bean 缺失）时的受控目录回退。
     *
     * <p>声明为静态工厂，是为了让"不进入 RAG"这条降级路径在<b>没有 Bean</b> 的情况下也能复用
     * 同一套判定与渲染逻辑（设计 §6.3 末行：{@code rag.enabled=false} 且目录命中 → 受控目录回答）。
     * 本方法不触碰向量库、不产生任何 RAG 查询指标，因此 {@code retrievalOutcome} 为 {@code null}。
     *
     * @param productName 目标产品名
     * @return 目录命中 → {@code FALLBACK_HIT} + 结构化事实；未识别 → {@code EMPTY}
     */
    public static RagKnowledgeResult catalogFallbackOnly(String productName) {
        return catalogFallbackOnly(productName, new ProductCatalogDocumentSource());
    }

    /** Same no-RAG fallback using an explicitly supplied catalog source. */
    public static RagKnowledgeResult catalogFallbackOnly(String productName,
                                                         ProductCatalogDocumentSource documentSource) {
        if (documentSource == null) {
            throw new IllegalArgumentException("documentSource must not be null");
        }
        Optional<ProductCatalog.Product> resolved = documentSource.findProduct(productName);
        String knowledgeVersion = documentSource.knowledgeVersion();

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put(DIAG_CANDIDATE_COUNT, 0);
        diagnostics.put("retrieval_entered", false);

        if (resolved.isEmpty()) {
            diagnostics.put(DIAG_EVIDENCE_SOURCE, EVIDENCE_SOURCE_NONE);
            diagnostics.put(DIAG_BUSINESS_OUTCOME, RagOutcome.EMPTY.name());
            return new RagKnowledgeResult(null, RagOutcome.EMPTY, List.of(), 0, knowledgeVersion, null, diagnostics);
        }

        ProductCatalog.Product target = resolved.get();
        diagnostics.put(DIAG_EVIDENCE_SOURCE, EVIDENCE_SOURCE_PRODUCT_CATALOG);
        diagnostics.put(DIAG_BUSINESS_OUTCOME, RagOutcome.FALLBACK_HIT.name());
        diagnostics.put(DIAG_TARGET_PRODUCT_CODE, target.code());
        diagnostics.put(DIAG_TARGET_PRODUCT_NAME, target.name());
        RagDocument fallbackDocument = documentSource.toDocument(target);
        recordFallbackReference(diagnostics, fallbackDocument);
        return new RagKnowledgeResult(null, RagOutcome.FALLBACK_HIT, List.of(), 0, knowledgeVersion,
                fallbackDocument.getContent(), diagnostics);
    }

    /** The same catalog document supplies both the evidence body and its reference metadata. */
    private static void recordFallbackReference(Map<String, Object> diagnostics, RagDocument document) {
        if (document == null || document.getMetadata() == null) return;
        diagnostics.put(DIAG_FALLBACK_DOCUMENT_ID, document.getId());
        diagnostics.put(DIAG_FALLBACK_PRODUCT_CODE,
                document.getMetadata().get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE));
        diagnostics.put(DIAG_FALLBACK_PRODUCT_NAME,
                document.getMetadata().get(ProductCatalogDocumentSource.METADATA_PRODUCT_NAME));
        diagnostics.put(DIAG_FALLBACK_SOURCE_VERSION,
                document.getMetadata().get(ProductCatalogDocumentSource.METADATA_SOURCE_VERSION));
    }

    // ==================== 判定 ====================

    private RagKnowledgeResult classify(Optional<ProductCatalog.Product> resolved, RagRetrieveResult retrieved) {
        RagOutcome retrievalOutcome = (retrieved.getOutcome() == null) ? RagOutcome.ERROR : retrieved.getOutcome();
        List<RagDocument> retrievedDocs = (retrieved.getDocuments() == null) ? List.of() : retrieved.getDocuments();
        String knowledgeVersion = (retrieved.getKnowledgeVersion() != null)
                ? retrieved.getKnowledgeVersion() : documentSource.knowledgeVersion();

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        if (retrieved.getDiagnostics() != null) {
            diagnostics.putAll(retrieved.getDiagnostics());
        }
        diagnostics.put(DIAG_CANDIDATE_COUNT, retrieved.getCandidateCount());
        diagnostics.put(DIAG_RETRIEVAL_OUTCOME, retrievalOutcome.name());

        if (resolved.isEmpty()) {
            return classifyWithoutCatalog(retrievalOutcome, retrievedDocs, retrieved, knowledgeVersion, diagnostics);
        }
        return classifyWithCatalog(resolved.get(), retrievalOutcome, retrievedDocs, retrieved, knowledgeVersion, diagnostics);
    }

    /** 目录不认识这个产品：检索命中就给检索依据，否则如实无依据。 */
    private RagKnowledgeResult classifyWithoutCatalog(RagOutcome retrievalOutcome, List<RagDocument> retrievedDocs,
                                                     RagRetrieveResult retrieved, String knowledgeVersion,
                                                     Map<String, Object> diagnostics) {
        boolean hit = retrievalOutcome == RagOutcome.HIT;
        RagOutcome businessOutcome = hit ? RagOutcome.HIT : RagOutcome.EMPTY;
        diagnostics.put(DIAG_EVIDENCE_SOURCE, hit ? EVIDENCE_SOURCE_RAG : EVIDENCE_SOURCE_NONE);
        diagnostics.put(DIAG_BUSINESS_OUTCOME, businessOutcome.name());

        return new RagKnowledgeResult(retrievalOutcome, businessOutcome,
                hit ? retrievedDocs : List.of(),
                retrieved.getCandidateCount(), knowledgeVersion, null, diagnostics);
    }

    /** 目录认识这个产品：事实段固定是该产品，检索没给就用目录补齐。 */
    private RagKnowledgeResult classifyWithCatalog(ProductCatalog.Product target, RagOutcome retrievalOutcome,
                                                   List<RagDocument> retrievedDocs, RagRetrieveResult retrieved,
                                                   String knowledgeVersion, Map<String, Object> diagnostics) {
        diagnostics.put(DIAG_TARGET_PRODUCT_CODE, target.code());
        diagnostics.put(DIAG_TARGET_PRODUCT_NAME, target.name());

        if (retrievalOutcome != RagOutcome.HIT) {
            // EMPTY / ERROR → 受控回退：只用结构化目录事实。
            diagnostics.put(DIAG_EVIDENCE_SOURCE, EVIDENCE_SOURCE_PRODUCT_CATALOG);
            diagnostics.put(DIAG_BUSINESS_OUTCOME, RagOutcome.FALLBACK_HIT.name());
            RagDocument fallbackDocument = documentSource.toDocument(target);
            recordFallbackReference(diagnostics, fallbackDocument);
            return new RagKnowledgeResult(retrievalOutcome, RagOutcome.FALLBACK_HIT, List.of(),
                    retrieved.getCandidateCount(), knowledgeVersion,
                    fallbackDocument.getContent(), diagnostics);
        }

        RagDocument targetDoc = targetDocument(target, retrievedDocs);
        List<RagDocument> ordered = new ArrayList<>(retrievedDocs.size() + 1);
        ordered.add(targetDoc);
        for (RagDocument doc : retrievedDocs) {
            if (doc != null && !targetDoc.getId().equals(doc.getId())) {
                ordered.add(doc);
            }
        }

        boolean rebuiltFromCatalog = !containsProductCode(retrievedDocs, target.code());
        diagnostics.put(DIAG_EVIDENCE_SOURCE,
                rebuiltFromCatalog ? EVIDENCE_SOURCE_PRODUCT_CATALOG : EVIDENCE_SOURCE_RAG);
        diagnostics.put(DIAG_BUSINESS_OUTCOME, RagOutcome.HIT.name());

        return new RagKnowledgeResult(retrievalOutcome, RagOutcome.HIT, ordered,
                retrieved.getCandidateCount(), knowledgeVersion, null, diagnostics);
    }

    /**
     * 选出目标产品的依据文档。
     *
     * <p>候选里有就用候选里的（保留其真实向量分，便于诊断）；
     * 没有就用目录渲染补齐 —— <b>绝不</b>退化成"把检索到的其他产品当依据"。
     */
    private RagDocument targetDocument(ProductCatalog.Product target, List<RagDocument> candidates) {
        for (RagDocument doc : candidates) {
            if (doc != null && target.code().equals(productCodeOf(doc))) {
                return doc;
            }
        }
        log.debug("[ProductCatalogRagKnowledgeService] target product not retrieved, rebuilt from catalog: code={}",
                target.code());
        return documentSource.toDocument(target);
    }

    private static boolean containsProductCode(List<RagDocument> docs, String code) {
        for (RagDocument doc : docs) {
            if (doc != null && code.equals(productCodeOf(doc))) {
                return true;
            }
        }
        return false;
    }

    private static String productCodeOf(RagDocument doc) {
        Map<String, Object> metadata = doc.getMetadata();
        if (metadata == null) {
            return null;
        }
        Object code = metadata.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE);
        return code == null ? null : String.valueOf(code);
    }

    // ==================== 查询构造 ====================

    /**
     * 构造进入向量库的查询（设计 §4.3）：只含「规范产品名 + 本轮问题」。
     *
     * <p>用当前文档源解析出的<b>规范名</b>而不是用户口语，是为了让查询与索引内
     * 文档的正文用同一套词；口语/别名由检索器的实体补入负责，不靠嵌入模型去猜。
     */
    static String buildQuery(Optional<ProductCatalog.Product> resolved, String productName, String userQuestion) {
        StringBuilder sb = new StringBuilder();
        String canonical = resolved.map(ProductCatalog.Product::name)
                .orElseGet(() -> productName == null ? "" : productName.trim());
        if (!canonical.isEmpty()) {
            sb.append(canonical).append(' ');
        }
        if (userQuestion != null && !userQuestion.isBlank()) {
            sb.append(userQuestion);
        }
        return sanitizeQuery(sb.toString());
    }

    /**
     * 脱敏并限长。
     *
     * <p>账户号、余额与手机号在进向量库<b>之前</b>就被抹除。客户名不在处理范围内，因为它根本不会
     * 进入查询 —— 查询只由"规范产品名 + 本轮问题"拼成，不取自账户上下文。
     *
     * @param raw 原始文本，可为 {@code null}
     * @return 脱敏后的查询；永不为 {@code null}
     */
    static String sanitizeQuery(String raw) {
        if (raw == null) {
            return "";
        }
        String masked = raw.replaceAll("\\p{Cntrl}", " ")
                .replaceAll(PATTERN_LONG_DIGITS, " ")
                .replaceAll(PATTERN_PHONE, " ")
                .replaceAll(PATTERN_AMOUNT, " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (masked.length() <= MAX_QUERY_CHARS) {
            return masked;
        }
        return masked.substring(0, MAX_QUERY_CHARS).trim();
    }
}
