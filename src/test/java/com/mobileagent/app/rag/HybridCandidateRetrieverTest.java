package com.mobileagent.app.rag;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreDocumentRetriever;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 混合候选检索测试（用例 RET-001~004、RET-007）。
 *
 * <p>被测对象是 {@link SimpleVectorStoreDocumentRetriever}（设计与测试方案 §4.1 中的生产文件）；
 * 本类名取自测试方案 §4.3，描述的是被测<b>行为</b>「混合候选」而非类名。
 *
 * <p>本类钉住三条不可退让的性质（设计 v1.1 §5.1）：
 * <ol>
 *   <li><b>确定性实体补入</b>：向量 Top-K 漏掉精确产品时，{@code ProductCatalog} 命中结果必须补进候选集，
 *       否则"目录里明明有的产品"会因向量模型的偏好而检索不到；</li>
 *   <li><b>原始向量分不被伪造</b>：补入是结构化目录检索，只能追加候选与标记 {@code match_type}，
 *       不得把任何候选的相似度改写成"好看的值"（RRK-004 的前置）；</li>
 *   <li><b>目录外产品不回流</b>：Excel 外部产品不得被归一化到同名/近名的 Demo 产品，
 *       否则模型会拿错误产品的事实回答（比无资料严重得多）。</li>
 * </ol>
 *
 * <p>假 VectorStore 只实现 {@code similaritySearch}：本用例验证的是"候选如何被组装与标记"，
 * 不是 Spring AI 的向量相似度计算。
 */
class HybridCandidateRetrieverTest {

    /** 向量候选统一使用的集合名，避免与生产索引名耦合。 */
    private static final String COLLECTION = "demo-product-catalog-v1";

    // ==================== RET-001：规范产品名 → EXACT_NAME ====================

    @Test
    @DisplayName("RET-001 规范产品名：向量漏掉该产品时补入，且 match_type=EXACT_NAME")
    void ret001ExactNameIsBackfilled() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-KJ-JJ", "科技主题理财进取版", "理财", "科技", 0.72),
                vecDoc("JJ-KJ-CZ", "科技成长基金", "基金", "科技", 0.66)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        List<RagDocument> candidates = retriever.retrieve("稳利宝稳健版", 8);

        assertThat(codes(candidates)).as("向量 Top-K 漏掉的目录产品必须被确定性补入")
                .contains("WLB-WJ");
        assertThat(matchTypeOf(candidates, "WLB-WJ")).isEqualTo(MatchType.EXACT_NAME);
    }

    // ==================== RET-002：产品编码 → CODE ====================

    @Test
    @DisplayName("RET-002 产品编码：命中对应产品，match_type=CODE")
    void ret002CodeMatch() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-XNY-JJ", "新能源主题理财", "理财", "新能源", 0.70)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        List<RagDocument> candidates = retriever.retrieve("WLB-WJ", 8);

        assertThat(codes(candidates)).contains("WLB-WJ");
        assertThat(matchTypeOf(candidates, "WLB-WJ")).isEqualTo(MatchType.CODE);
    }

    // ==================== RET-003：目录别名 → ALIAS ====================

    @Test
    @DisplayName("RET-003 目录别名：命中对应产品，match_type=ALIAS")
    void ret003AliasMatch() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-KJ-WJ", "科技蓝筹稳健债", "理财", "科技", 0.61)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        // "沪深300" 只在 JJ-HS300 的 aliases 中登记，规范名是 "沪深300指数基金"。
        List<RagDocument> candidates = retriever.retrieve("沪深300", 8);

        assertThat(codes(candidates)).contains("JJ-HS300");
        assertThat(matchTypeOf(candidates, "JJ-HS300")).isEqualTo(MatchType.ALIAS);
    }

    // ==================== RET-004：补入不伪造原始向量分 ====================

    @Test
    @DisplayName("RET-004 补入候选不改写任何已有候选的向量分，且不重复补入已存在的产品")
    void ret004BackfillDoesNotForgeVectorScores() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-KJ-JJ", "科技主题理财进取版", "理财", "科技", 0.90),
                vecDoc("JJ-KJ-CZ", "科技成长基金", "基金", "科技", 0.80),
                vecDoc("GP-KJ-LT", "科技龙头组合", "股票", "科技", 0.70)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        List<RagDocument> candidates = retriever.retrieve("稳利宝稳健版", 8);

        assertThat(scoreOf(candidates, "WL-KJ-JJ")).as("原始向量分不得被改写").isEqualTo(0.90);
        assertThat(scoreOf(candidates, "JJ-KJ-CZ")).isEqualTo(0.80);
        assertThat(scoreOf(candidates, "GP-KJ-LT")).isEqualTo(0.70);
        assertThat(scoreOf(candidates, "WLB-WJ")).as("补入的目录文档不得冒充向量分").isEqualTo(0.0);
    }

    @Test
    @DisplayName("RET-004b 精确产品已在向量候选中时，不产生重复候选")
    void ret004bNoDuplicateWhenAlreadyPresent() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WLB-WJ", "稳利宝稳健版", "理财", "全部", 0.88)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        List<RagDocument> candidates = retriever.retrieve("稳利宝稳健版", 8);

        assertThat(candidates).hasSize(1);
        assertThat(scoreOf(candidates, "WLB-WJ")).as("已在候选中的产品保留其向量分").isEqualTo(0.88);
        assertThat(matchTypeOf(candidates, "WLB-WJ")).isEqualTo(MatchType.EXACT_NAME);
    }

    // ==================== RET-007：目录外产品不回流 ====================

    @Test
    @DisplayName("RET-007 目录外产品：不归一化到同名/近名 Demo 产品，不产生任何实体命中")
    void ret007ExternalProductIsNotNormalized() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-KJ-JJ", "科技主题理财进取版", "理财", "科技", 0.55)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        List<RagDocument> candidates = retriever.retrieve("天添利货币C", 8);

        assertThat(ProductCatalog.find("天添利货币C")).as("前提：该产品确实不在 Demo 目录中").isEmpty();
        assertThat(candidates).as("不得凭近似名称补入目录产品").hasSize(1);
        assertThat(matchTypes(candidates))
                .as("目录外产品不得获得任何实体级 match_type")
                .doesNotContain(MatchType.EXACT_NAME, MatchType.CODE, MatchType.ALIAS);
    }

    // ==================== 候选数量与向量参数 ====================

    @Test
    @DisplayName("RET-005a 向量检索使用调用方给定的 candidateK，不擅自放大")
    void ret005aVectorSearchUsesCandidateK() {
        StubVectorStore store = new StubVectorStore(List.of());

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);
        retriever.retrieve("稳利宝稳健版", 8);

        assertThat(store.lastRequest).isNotNull();
        assertThat(store.lastRequest.getTopK()).as("向量检索必须按 candidateK 取候选").isEqualTo(8);
        assertThat(store.lastRequest.getQuery()).isEqualTo("稳利宝稳健版");
    }

    @Test
    @DisplayName("RET-008a 空查询不触发向量检索，返回空候选而非异常")
    void ret008aBlankQueryReturnsEmpty() {
        StubVectorStore store = new StubVectorStore(List.of(
                vecDoc("WL-KJ-JJ", "科技主题理财进取版", "理财", "科技", 0.9)));

        SimpleVectorStoreDocumentRetriever retriever =
                new SimpleVectorStoreDocumentRetriever(store, COLLECTION);

        assertThat(retriever.retrieve(null, 8)).isEmpty();
        assertThat(retriever.retrieve("   ", 8)).isEmpty();
        assertThat(store.lastRequest).as("空查询不应打向量库").isNull();
    }

    // ==================== helpers ====================

    /** 构造一篇"来自索引"的向量候选文档（metadata 与 ProductCatalogDocumentSource 一致）。 */
    private static Document vecDoc(String code, String name, String type, String focus, double score) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE, code);
        meta.put(ProductCatalogDocumentSource.METADATA_PRODUCT_NAME, name);
        meta.put(ProductCatalogDocumentSource.METADATA_TYPE, type);
        meta.put(ProductCatalogDocumentSource.METADATA_FOCUS, focus);
        return Document.builder()
                .id("product:" + code)
                .text("产品名称：" + name)
                .metadata(meta)
                .score(score)
                .build();
    }

    private static List<String> codes(List<RagDocument> docs) {
        List<String> out = new ArrayList<>();
        for (RagDocument d : docs) {
            out.add(codeOf(d));
        }
        return out;
    }

    private static String codeOf(RagDocument d) {
        Map<String, Object> meta = d.getMetadata();
        if (meta == null) {
            return null;
        }
        Object code = meta.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE);
        return code == null ? null : String.valueOf(code);
    }

    private static double scoreOf(List<RagDocument> docs, String code) {
        for (RagDocument d : docs) {
            if (code.equals(codeOf(d))) {
                return d.getScore();
            }
        }
        throw new AssertionError("候选集中不存在 product_code=" + code + "，实际=" + codes(docs));
    }

    private static MatchType matchTypeOf(List<RagDocument> docs, String code) {
        for (RagDocument d : docs) {
            if (code.equals(codeOf(d))) {
                return MatchType.of(d.getMetadata());
            }
        }
        throw new AssertionError("候选集中不存在 product_code=" + code + "，实际=" + codes(docs));
    }

    private static List<MatchType> matchTypes(List<RagDocument> docs) {
        List<MatchType> out = new ArrayList<>();
        for (RagDocument d : docs) {
            out.add(MatchType.of(d.getMetadata()));
        }
        return out;
    }

    /** 只实现 {@code similaritySearch} 的假向量库：记录请求并按 topK 截断预置候选。 */
    static final class StubVectorStore implements VectorStore {

        private final List<Document> results;
        volatile SearchRequest lastRequest;

        StubVectorStore(List<Document> results) {
            this.results = results;
        }

        @Override
        public void add(List<Document> documents) {
            throw new UnsupportedOperationException("本用例只验证检索");
        }

        @Override
        public void delete(List<String> ids) {
            throw new UnsupportedOperationException("本用例只验证检索");
        }

        @Override
        public void delete(Filter.Expression filterExpression) {
            throw new UnsupportedOperationException("本用例只验证检索");
        }

        @Override
        public List<Document> similaritySearch(SearchRequest request) {
            this.lastRequest = request;
            int k = request.getTopK();
            if (k <= 0 || results.size() <= k) {
                return results;
            }
            return results.subList(0, k);
        }

        @Override
        public String getName() {
            return "stub-vector-store";
        }
    }
}
