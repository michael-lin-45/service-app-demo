package com.mobileagent.app.rag;

import com.mobileagent.app.rag.adapter.LocalProductMetadataReRanker;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本地产品元数据精排测试（用例 RRK-001~004）。
 *
 * <p>本类钉住设计 v1.1 §5.2 的<b>稳定排序元组</b>：
 * <pre>
 *   (match_type 优先级 ↑)  →  (原始向量分 ↓)  →  (product_code ↑)
 * </pre>
 * 三级排序缺一不可：
 * <ul>
 *   <li>第一级体现"结构化证据优于向量猜测"：编码/规范名命中 &gt; 别名 &gt; 类型或方向 &gt; 无实体匹配；</li>
 *   <li>第二级在同一证据强度内让向量相似度说话；</li>
 *   <li>第三级消除同分漂移，使同一输入每次得到完全相同的顺序（可复现）。</li>
 * </ul>
 *
 * <p>另一条不可退让的性质是 <b>精排只改顺序、不改分数</b>（RRK-004）：
 * 旧实现用 {@code priority} 元数据给所有文档统一加分，制造出一种"精排生效了"的假象；
 * 本用例从分数侧堵死这条路。
 */
class LocalProductMetadataReRankerTest {

    private final LocalProductMetadataReRanker reRanker = new LocalProductMetadataReRanker();

    // ==================== RRK-001：match_type 优先级 ====================

    @Test
    @DisplayName("RRK-001 混合候选：CODE/EXACT_NAME > ALIAS > TYPE_FOCUS > NONE")
    void rrk001MatchTypePriorityWins() {
        List<RagDocument> candidates = List.of(
                doc("N-1", 0.90, MatchType.NONE),
                doc("A-1", 0.50, MatchType.ALIAS),
                doc("E-1", 0.30, MatchType.EXACT_NAME),
                doc("T-1", 0.80, MatchType.TYPE_FOCUS));

        List<RagDocument> out = reRanker.rerank("稳利宝稳健版", candidates, 4);

        assertThat(codes(out)).as("证据强度必须压过向量分").containsExactly("E-1", "A-1", "T-1", "N-1");
    }

    @Test
    @DisplayName("RRK-001b CODE 与 EXACT_NAME 同级：同级内按向量分降序")
    void rrk001bCodeAndExactNameShareSameRank() {
        List<RagDocument> candidates = List.of(
                doc("C-1", 0.10, MatchType.CODE),
                doc("E-1", 0.20, MatchType.EXACT_NAME),
                doc("A-1", 0.99, MatchType.ALIAS));

        List<RagDocument> out = reRanker.rerank("WLB-WJ", candidates, 3);

        assertThat(codes(out))
                .as("CODE 与 EXACT_NAME 同级（同级按分数降序），但都强于 ALIAS（哪怕 ALIAS 分更高）")
                .containsExactly("E-1", "C-1", "A-1");
    }

    @Test
    @DisplayName("RRK-001c topK 生效：只返回前 K 篇")
    void rrk001cTopKLimitsResult() {
        List<RagDocument> candidates = List.of(
                doc("N-1", 0.90, MatchType.NONE),
                doc("A-1", 0.50, MatchType.ALIAS),
                doc("E-1", 0.30, MatchType.EXACT_NAME),
                doc("T-1", 0.80, MatchType.TYPE_FOCUS));

        assertThat(codes(reRanker.rerank("稳利宝稳健版", candidates, 3)))
                .containsExactly("E-1", "A-1", "T-1");
    }

    // ==================== RRK-002：同级按向量分降序 ====================

    @Test
    @DisplayName("RRK-002 match_type 相同：按原始向量分降序")
    void rrk002SameMatchTypeSortsByScoreDesc() {
        List<RagDocument> candidates = List.of(
                doc("A-2", 0.40, MatchType.ALIAS),
                doc("A-1", 0.90, MatchType.ALIAS),
                doc("A-3", 0.60, MatchType.ALIAS));

        assertThat(codes(reRanker.rerank("沪深300", candidates, 3)))
                .containsExactly("A-1", "A-3", "A-2");
    }

    // ==================== RRK-003：同分按 product_code 升序且可复现 ====================

    @Test
    @DisplayName("RRK-003 match_type 与分数都相同：按 product_code 升序，重复执行结果一致")
    void rrk003TiesAreBrokenByProductCodeAndDeterministic() {
        List<RagDocument> candidates = List.of(
                doc("GP-Z", 0.50, MatchType.NONE),
                doc("GP-A", 0.50, MatchType.NONE),
                doc("GP-M", 0.50, MatchType.NONE));

        List<String> first = codes(reRanker.rerank("随便问一句", candidates, 3));
        List<String> second = codes(reRanker.rerank("随便问一句", candidates, 3));

        assertThat(first).as("同分同证据强度必须由编码给出确定顺序").containsExactly("GP-A", "GP-M", "GP-Z");
        assertThat(second).as("同一输入重复执行必须完全一致（可复现）").isEqualTo(first);
    }

    // ==================== RRK-004：精排不改分 ====================

    @Test
    @DisplayName("RRK-004 精排前后 retrieval_score 原样保留，不统一加分")
    void rrk004ScoresArePreservedVerbatim() {
        Map<String, Double> before = new LinkedHashMap<>();
        List<RagDocument> candidates = new ArrayList<>();
        candidates.add(doc("N-1", 0.90, MatchType.NONE));
        candidates.add(doc("A-1", 0.50, MatchType.ALIAS));
        candidates.add(doc("E-1", 0.30, MatchType.EXACT_NAME));
        for (RagDocument d : candidates) {
            before.put(codeOf(d), d.getScore());
        }

        List<RagDocument> out = reRanker.rerank("稳利宝稳健版", candidates, 3);

        for (RagDocument d : out) {
            assertThat(d.getScore())
                    .as("精排不得改写 any 候选的向量分：product_code=%s", codeOf(d))
                    .isEqualTo(before.get(codeOf(d)));
        }
        assertThat(before.values()).as("本用例的前提是候选中确实存在高低不同的分数")
                .contains(0.90, 0.50, 0.30);
    }

    // ==================== 边界 ====================

    @Test
    @DisplayName("RRK-005 空候选返回空列表；topK<=0 返回全部")
    void rrk005Boundaries() {
        assertThat(reRanker.rerank("稳利宝稳健版", null, 3)).isEmpty();
        assertThat(reRanker.rerank("稳利宝稳健版", List.of(), 3)).isEmpty();

        List<RagDocument> candidates = List.of(
                doc("N-1", 0.90, MatchType.NONE),
                doc("A-1", 0.50, MatchType.ALIAS));
        assertThat(codes(reRanker.rerank("稳健", candidates, 0))).containsExactly("A-1", "N-1");
    }

    // ==================== helpers ====================

    private static RagDocument doc(String code, double score, MatchType matchType) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE, code);
        meta.put(MatchType.METADATA_KEY, matchType.name());
        return RagDocument.builder()
                .id("product:" + code)
                .content("产品名称：" + code)
                .metadata(meta)
                .score(score)
                .build();
    }

    private static String codeOf(RagDocument d) {
        return String.valueOf(d.getMetadata().get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE));
    }

    private static List<String> codes(List<RagDocument> docs) {
        List<String> out = new ArrayList<>();
        for (RagDocument d : docs) {
            out.add(codeOf(d));
        }
        return out;
    }
}
