package com.mobileagent.app.rag.adapter;

import com.mobileagent.app.rag.MatchType;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.ReRanker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 本地产品元数据精排器（设计 v1.1 §5.2）。
 *
 * <p>排序元组（三级，缺一不可）：
 * <pre>
 *   match_type 优先级 ↑  →  原始向量分 ↓  →  product_code ↑
 * </pre>
 *
 * <p><b>它刻意"只排序、不算分"</b>：改造前的 {@code MinimalReferenceReRanker} 依赖
 * metadata 里的 {@code priority} 给文档统一加 bonus（high +0.15 / medium +0.05），
 * 结果是所有文档一起上浮、"精排生效了"却看不出任何顺序变化 —— 既有 review 已点名这类
 * "通过统一加分制造精排效果"的做法。本实现改为让结构化证据决定顺序，分数<b>逐字保留</b>，
 * 便于下游按真实相似度做阈值判定（RRK-004）。
 *
 * <p>第三级 {@code product_code} 升序不是为了"看起来整齐"，而是为了<b>可复现</b>：
 * 没有它，同分候选的相对顺序取决于向量库的返回顺序，同一个问题两次提问可能得到不同的最终文档。
 */
public class LocalProductMetadataReRanker implements ReRanker {

    /**
     * 稳定排序元组。
     *
     * <p>写成常量而非每次调用现构：{@code Comparator} 是无状态的，复用可避免每题一次的分配。
     */
    private static final Comparator<RagDocument> STABLE_ORDER =
            Comparator.comparingInt((RagDocument d) -> MatchType.of(d.getMetadata()).priority())
                    .thenComparing(Comparator.comparingDouble(RagDocument::getScore).reversed())
                    .thenComparing(LocalProductMetadataReRanker::productCodeOf,
                            Comparator.nullsLast(Comparator.<String>naturalOrder()));

    @Override
    public List<RagDocument> rerank(String query, List<RagDocument> candidates, int topK) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<RagDocument> sorted = new ArrayList<>(candidates);
        sorted.sort(STABLE_ORDER);

        int k = (topK <= 0) ? sorted.size() : Math.min(topK, sorted.size());
        return new ArrayList<>(sorted.subList(0, k));
    }

    private static String productCodeOf(RagDocument doc) {
        if (doc == null) {
            return null;
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return null;
        }
        Object code = meta.get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE);
        return code == null ? null : String.valueOf(code);
    }
}
