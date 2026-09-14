package com.mobileagent.app.rag;


import java.util.List;

/**
 * RAG 知识文档源（端口）。
 *
 * <p>设计 v1.1 §3.1：业务 RAG 核心包只依赖本端口，由适配器决定"米从哪来"。
 * 当前唯一生产实现是 {@code ProductCatalogDocumentSource}（Demo 产品目录）。
 * 将来换成真实知识库时，只需新增一个实现并改装配，检索/精排/指标链路零改动。
 *
 * <p><b>为什么返回 {@code List<RagDocument>} 而不是 Spring AI 的 {@code Document}</b>：
 * 本端口是业务语义（产品事实），不应把向量库框架类型泄漏到知识层；
 * 到向量的转换发生在索引管理器内部（{@code SimpleVectorStoreIndexManager}）。
 *
 * <p><b>包归属</b>：{@link RagDocument} 与本源已同属 {@code com.mobileagent.app.rag}（Task3 按主人拍板
 * 执行了 A 方案搬迁），依赖方向为 {@code observability.rag → app.rag} 单向。
 */
public interface RagDocumentSource {

    /** 知识版本号，写入文档 metadata，并作为业务检索事件的 `knowledge_version` 上报。 */
    String knowledgeVersion();

    /** 来源类型标识，写入文档 metadata 用于溯源与审计。 */
    String sourceType();

    /**
     * 加载全部知识文档。
     *
     * <p>实现必须保证：ID 唯一、顺序稳定（便于分批与断言）、不含任何用户输入或凭证。
     *
     * @return 文档列表；不可为 {@code null}
     */
    List<RagDocument> loadAll();
}
