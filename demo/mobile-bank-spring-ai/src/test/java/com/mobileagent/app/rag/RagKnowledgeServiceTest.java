package com.mobileagent.app.rag;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 业务接入门面测试（设计 v1.1 §6.1 接入顺序、§6.3 降级矩阵）。
 *
 * <p>本类钉住三件事：
 * <ol>
 *   <li><b>检索结果真正进入业务</b>：命中路径的依据文本来自 {@code RagPipeline} 返回的文档，
 *       而不是"另起炉灶再查一次目录"；</li>
 *   <li><b>降级矩阵逐行可验</b>：EMPTY/ERROR + 目录命中 → {@code FALLBACK_HIT}（只用结构化事实），
 *       目录也不认识 → {@code EMPTY}（业务层必须走受控无资料回答）；</li>
 *   <li><b>依据不得串产品</b>：解读目标产品固定由 {@code ProductCatalog.find(productName)} 决定，
 *       检索顺带召回的其他产品不能顶替它成为事实段（否则收益/费率会被张冠李戴）。</li>
 * </ol>
 *
 * <p>查询构造另有一组断言（SVC-005）：查询只由「规范产品名 + 本轮问题」构成，
 * 手机号与长数字串在进向量库之前就被抹除，且长度受限 —— 账户号、余额、客户名从不进入查询。
 */
class RagKnowledgeServiceTest {

    private static final String KNOWN_PRODUCT = "科技成长基金";
    private static final String KNOWN_CODE = "JJ-KJ-CZ";
    private static final String OTHER_CODE = "JJ-XNY-JQ";
    private static final String KNOWLEDGE_VERSION = "product-catalog-v1";

    // ==================== SVC-001：HIT 走检索依据 ====================

    @Test
    @DisplayName("SVC-001 命中 → HIT，依据取自检索结果，且不产生回退依据")
    void svc001HitKeepsRetrievedEvidence() {
        StubRetriever retriever = new StubRetriever(List.of(catalogDoc(KNOWN_CODE, 0.81, MatchType.EXACT_NAME)));

        RagKnowledgeResult result = service(retriever).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(result.retrievalOutcome()).isEqualTo(RagOutcome.HIT);
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.HIT);
        assertThat(result.hasEvidence()).isTrue();
        assertThat(result.evidenceText())
                .contains("产品名称：科技成长基金")
                .contains("年化收益：6.8%")
                .contains("风险等级：R4");
        assertThat(result.fallbackEvidence()).as("命中路径不该同时给回退依据").isNull();
        assertThat(result.documents()).hasSize(1);
        assertThat(result.knowledgeVersion()).isEqualTo(KNOWLEDGE_VERSION);
        assertThat(result.diagnostics()).containsEntry(
                ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE,
                ProductCatalogRagKnowledgeService.EVIDENCE_SOURCE_RAG);
    }

    // ==================== SVC-002：EMPTY + 目录命中 = FALLBACK_HIT ====================

    @Test
    @DisplayName("SVC-002 向量无候选但目录命中 → FALLBACK_HIT，只用结构化目录事实")
    void svc002EmptyRetrievalFallsBackToCatalog() {
        StubRetriever retriever = new StubRetriever(List.of());

        RagKnowledgeResult result = service(retriever).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(result.retrievalOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.FALLBACK_HIT);
        assertThat(result.hasEvidence()).isTrue();
        assertThat(result.documents()).as("回退路径没有检索文档").isEmpty();
        assertThat(result.fallbackEvidence())
                .contains("产品名称：科技成长基金")
                .contains("起投金额：1000元")
                .contains("底层资产：科技股、成长股");
        assertThat(result.evidenceText()).isEqualTo(result.fallbackEvidence());
        assertThat(result.diagnostics()).containsEntry(
                ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE,
                ProductCatalogRagKnowledgeService.EVIDENCE_SOURCE_PRODUCT_CATALOG);
    }

    // ==================== SVC-003：ERROR + 目录命中 = FALLBACK_HIT ====================

    @Test
    @DisplayName("SVC-003 Provider 故障但目录命中 → ERROR + FALLBACK_HIT，异常不外抛")
    void svc003ProviderFailureFallsBackToCatalog() {
        StubRetriever retriever = new StubRetriever(List.of());
        retriever.failure = new IllegalStateException("Embedding provider unavailable");

        RagKnowledgeResult result = service(retriever).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(result.retrievalOutcome()).as("故障必须如实记为 ERROR，不得被静默改写成 EMPTY")
                .isEqualTo(RagOutcome.ERROR);
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.FALLBACK_HIT);
        assertThat(result.fallbackEvidence()).contains("产品名称：科技成长基金");
    }

    // ==================== SVC-004：目录不认识 → EMPTY ====================

    @Test
    @DisplayName("SVC-004 目录无此产品 → EMPTY 且无任何依据，业务不得编造")
    void svc004UnknownProductHasNoEvidence() {
        StubRetriever retriever = new StubRetriever(List.of());

        RagKnowledgeResult result = service(retriever).retrieve("火星度假理财", "帮我解读火星度假理财");

        assertThat(result.retrievalOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(result.hasEvidence()).isFalse();
        assertThat(result.evidenceText()).isEmpty();
        assertThat(result.fallbackEvidence()).isNull();
        assertThat(result.documents()).isEmpty();
    }

    @Test
    @DisplayName("SVC-004b Provider 故障且目录不命中 → ERROR + EMPTY（仍不编造）")
    void svc004bProviderFailureWithoutCatalogKeepsEmpty() {
        StubRetriever retriever = new StubRetriever(List.of());
        retriever.failure = new IllegalStateException("index not ready");

        RagKnowledgeResult result = service(retriever).retrieve("火星度假理财", "帮我解读火星度假理财");

        assertThat(result.retrievalOutcome()).isEqualTo(RagOutcome.ERROR);
        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(result.hasEvidence()).isFalse();
    }

    // ==================== SVC-005：查询构造 ====================

    @Test
    @DisplayName("SVC-005 查询以规范产品名打头，脱敏手机号/长数字串并限长")
    void svc005QueryIsCanonicalAndDesensitized() {
        StubRetriever retriever = new StubRetriever(List.of());
        retriever.failure = new IllegalStateException("stop here, 只要 query");

        String noisyQuestion = "我的手机号是13800138000，卡号6222021234567890123，余额987654.32元，"
                + "帮我解读一下科技成长基金。" + "很长的补充说明。".repeat(60);

        service(retriever).retrieve("科技成长基金", noisyQuestion);

        String query = retriever.lastQuery;
        assertThat(query).as("规范产品名必须进入查询").startsWith("科技成长基金");
        assertThat(query).as("手机号不得进入向量库").doesNotContain("13800138000");
        assertThat(query).as("卡号/账号不得进入向量库").doesNotContain("6222021234567890123");
        assertThat(query).as("余额金额不得进入向量库").doesNotContain("987654.32");
        assertThat(query.length())
                .as("查询长度必须受限，避免超长输入拖垮检索").isLessThanOrEqualTo(
                        ProductCatalogRagKnowledgeService.MAX_QUERY_CHARS);
    }

    @Test
    @DisplayName("SVC-005b 查询用规范名而非用户口语，避免别名漂移")
    void svc005bQueryUsesCanonicalName() {
        StubRetriever retriever = new StubRetriever(List.of());
        retriever.failure = new IllegalStateException("stop here, 只要 query");

        service(retriever).retrieve("稳利宝", "想了解一下");

        assertThat(retriever.lastQuery).startsWith(ProductCatalog.find("稳利宝").orElseThrow().name());
    }

    // ==================== SVC-006：依据不串产品 ====================

    @Test
    @DisplayName("SVC-006 检索召回别的产品时，事实段仍以目标产品打头")
    void svc006TargetProductComesFirst() {
        StubRetriever retriever = new StubRetriever(List.of(
                catalogDoc(OTHER_CODE, 0.90, MatchType.EXACT_NAME),
                catalogDoc(KNOWN_CODE, 0.72, MatchType.EXACT_NAME)));

        RagKnowledgeResult result = service(retriever).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(result.businessOutcome()).isEqualTo(RagOutcome.HIT);
        assertThat(result.evidenceText())
                .as("事实段必须是目标产品，不能是向量分更高的其他产品")
                .contains("产品名称：科技成长基金")
                .doesNotContain("新能源进取基金");
    }

    @Test
    @DisplayName("SVC-006b 目标产品未被召回时，用目录事实补齐而不是拿别的产品顶替")
    void svc006bMissingTargetDocFallsBackToItsOwnCatalogFacts() {
        StubRetriever retriever = new StubRetriever(List.of(
                catalogDoc(OTHER_CODE, 0.88, MatchType.EXACT_NAME)));

        RagKnowledgeResult result = service(retriever).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(result.businessOutcome()).as("检索确实命中了，判定仍是 HIT").isEqualTo(RagOutcome.HIT);
        assertThat(result.evidenceText())
                .contains("产品名称：科技成长基金")
                .doesNotContain("新能源进取基金");
        assertThat(result.diagnostics()).containsEntry(
                ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE,
                ProductCatalogRagKnowledgeService.EVIDENCE_SOURCE_PRODUCT_CATALOG);
    }

    // ==================== SVC-007：每轮一个结果样本 ====================

    @Test
    @DisplayName("SVC-007 门面不做第二次判定：每轮只产生一个 hit 样本")
    void svc007ExactlyOneOutcomeSamplePerCall() {
        StubRetriever retriever = new StubRetriever(List.of(catalogDoc(KNOWN_CODE, 0.81, MatchType.EXACT_NAME)));
        RecordingRecorder recorder = new RecordingRecorder();

        service(retriever, recorder).retrieve(KNOWN_PRODUCT, "帮我解读一下科技成长基金");

        assertThat(recorder.outcomes).containsExactly(RagOutcome.HIT);
    }

    // ==================== SVC-008：RAG 关闭时的静态回退 ====================

    @Test
    @DisplayName("SVC-008 RAG 关闭（无 Bean）时目录回退仍可用，且不产生 RAG 结果样本")
    void svc008CatalogFallbackOnlyNeedsNoBean() {
        RagKnowledgeResult hit = ProductCatalogRagKnowledgeService.catalogFallbackOnly(KNOWN_PRODUCT);
        assertThat(hit.retrievalOutcome()).as("未进入 RAG，检索结果为空").isNull();
        assertThat(hit.businessOutcome()).isEqualTo(RagOutcome.FALLBACK_HIT);
        assertThat(hit.fallbackEvidence()).contains("产品名称：科技成长基金");

        RagKnowledgeResult miss = ProductCatalogRagKnowledgeService.catalogFallbackOnly("火星度假理财");
        assertThat(miss.businessOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(miss.hasEvidence()).isFalse();
    }

    // ==================== helpers ====================

    private static ProductCatalogRagKnowledgeService service(DocumentRetriever retriever) {
        return service(retriever, null);
    }

    private static ProductCatalogRagKnowledgeService service(DocumentRetriever retriever, RagOutcomeRecorder recorder) {
        RagPipeline pipeline = new RagPipeline(retriever, new PassThroughReRanker(), 0.62, KNOWLEDGE_VERSION, recorder);
        return new ProductCatalogRagKnowledgeService(pipeline, new ProductCatalogDocumentSource(), 8, 3);
    }

    /** 取真实目录文档（与被索引的正文逐字一致），只改写分数与匹配类型。 */
    private static RagDocument catalogDoc(String code, double score, MatchType matchType) {
        ProductCatalog.Product product = ProductCatalog.find(code).orElseThrow();
        RagDocument doc = new ProductCatalogDocumentSource().toDocument(product);
        Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
        meta.put(MatchType.METADATA_KEY, matchType.name());
        return RagDocument.builder()
                .id(doc.getId())
                .content(doc.getContent())
                .metadata(meta)
                .score(score)
                .build();
    }

    /** 可控返回值的假检索器；同时记录收到的 query，供查询构造断言使用。 */
    static final class StubRetriever implements DocumentRetriever {

        private final List<RagDocument> result;
        volatile RuntimeException failure;
        volatile String lastQuery;

        StubRetriever(List<RagDocument> result) {
            this.result = result;
        }

        @Override
        public List<RagDocument> retrieve(String query, int topK) {
            lastQuery = query;
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    /** 保持检索顺序、只做 topK 截断的精排桩（本用例验证的是业务接入，不是排序规则）。 */
    static final class PassThroughReRanker implements ReRanker {

        @Override
        public List<RagDocument> rerank(String query, List<RagDocument> candidates, int topK) {
            if (candidates == null || candidates.isEmpty()) {
                return List.of();
            }
            int k = (topK <= 0) ? candidates.size() : Math.min(topK, candidates.size());
            return new ArrayList<>(candidates.subList(0, k));
        }
    }

    static final class RecordingRecorder implements RagOutcomeRecorder {

        final List<RagOutcome> outcomes = new ArrayList<>();

        @Override
        public void recordOutcome(RagOutcome outcome, java.time.Duration latency, int candidateCount, int topK) {
            outcomes.add(outcome);
        }
    }
}
