package com.mobileagent.app.observability.rag;

import com.mobileagent.app.rag.RagConstants;

/**
 * RAG 埋点使用的<b>受控标签</b>取值。
 *
 * <p>为什么要抽成一个对象而不是继续扔两个 {@code String} 进构造器：这两个值语义不同却都叫
 * "名字"——{@code collection} 是索引/知识版本（{@code demo-product-catalog-v1}），
 * {@code storeName} 是向量库或重排模型的实现名（{@code simple} / {@code local-product-metadata-v1}）。
 * 早先的实现把 {@code collection} 的值直接当成 RUN-006 的 {@code vector_store}，
 * 于是 {@code vector_store} 这个维度从未表达过"用了哪种向量库"，
 * 一个维度就此虚设。用 record 把两者显式区分，是让这个错误不可能再被写出来。
 *
 * @param collection 索引/集合名 → {@code deepflux.rag.*} 的 {@code collection}、RUN-006 的 {@code index}
 * @param storeName  向量库/重排器受控名 → RUN-006 的 {@code vector_store}、RUN-007 的 {@code rerank_model}
 */
public record RagObservationLabels(String collection, String storeName) {

    public RagObservationLabels {
        collection = blankToUnknown(collection);
        storeName = blankToUnknown(storeName);
    }

    public static RagObservationLabels of(String collection, String storeName) {
        return new RagObservationLabels(collection, storeName);
    }

    /** 诊断端点（最小参考语料）使用的受控标签。 */
    public static RagObservationLabels referenceCorpus() {
        return new RagObservationLabels(RagConstants.DEFAULT_COLLECTION, RagConstants.REFERENCE_VECTOR_STORE);
    }

    /** 受控标签值必须是稳定低基数的，空白一律收敛为 unknown（否则基数里会多出一个无意义取值）。 */
    private static String blankToUnknown(String value) {
        return (value == null || value.isBlank()) ? RagConstants.UNKNOWN_TAG_VALUE : value.trim();
    }
}
