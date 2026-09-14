package com.mobileagent.app.rag;

import java.util.Locale;
import java.util.Map;

/**
 * 候选文档与用户查询的匹配方式（设计 v1.1 §5.1、§5.2）。
 *
 * <p>它是精排的第一排序键：结构化证据（编码/规范名 &gt; 别名）强于词面线索（类型/方向），
 * 二者都强于"纯向量猜测"。这样"目录里确实有这个产品"就不会被向量模型的偏好挤掉。
 *
 * <p>{@link #priority()} 是排序用的自然序；{@link #CODE} 与 {@link #EXACT_NAME} 刻意同级 ——
 * 用户给编码还是给名字，只反映输入形态，不反映证据强度。
 *
 * <p>实例以 {@link #METADATA_KEY} 为键存在 {@code RagDocument.metadata} 中。
 * 选择 metadata 而非新增 DTO 字段的理由：{@code match_type} 是"产品目录检索"这一具体领域的语义，
 * 而 {@code RagDocument} 是通用检索文档模型 —— 领域标签应待在 metadata 里。
 */
public enum MatchType {

    /** 命中产品编码（如 {@code WLB-WJ}）。 */
    CODE(0),

    /** 命中规范产品名（如 {@code 稳利宝稳健版}）。 */
    EXACT_NAME(0),

    /** 命中目录登记别名（如 {@code 沪深300} → 沪深300指数基金）。 */
    ALIAS(1),

    /** 未命中目录实体，但查询词面包含该文档的产品类型或投资方向。 */
    TYPE_FOCUS(2),

    /** 无任何结构性匹配，仅有向量相似度。 */
    NONE(3);

    /** metadata 键名。 */
    public static final String METADATA_KEY = "match_type";

    private final int priority;

    MatchType(int priority) {
        this.priority = priority;
    }

    /** 排序优先级，数值越小越靠前。 */
    public int priority() {
        return priority;
    }

    /**
     * 是否为"目录实体级命中"。
     *
     * <p>设计 §5.3：规范名、编码或别名命中 {@code ProductCatalog} 时，即视为有可用产品事实 ——
     * 此时即便向量分很低（向量模型对短产品名不敏感是常态），也判 HIT。
     *
     * @return 编码 / 规范名 / 别名命中时为 {@code true}
     */
    public boolean isCatalogEntityHit() {
        return this == CODE || this == EXACT_NAME || this == ALIAS;
    }

    /**
     * 从文档 metadata 解析匹配方式。
     *
     * <p>缺失、为空或取值未知一律回落 {@link #NONE}：索引里存在旧版本写入的文档时，
     * 宁可当作"无结构性证据"（走分数判定），也不要让整个精排因一个脏标签而抛异常。
     *
     * @param metadata 文档元数据，可为 {@code null}
     * @return 解析结果，永不返回 {@code null}
     */
    public static MatchType of(Map<String, Object> metadata) {
        if (metadata == null) {
            return NONE;
        }
        Object raw = metadata.get(METADATA_KEY);
        if (raw == null) {
            return NONE;
        }
        String text = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) {
            return NONE;
        }
        try {
            return MatchType.valueOf(text);
        } catch (IllegalArgumentException unknown) {
            return NONE;
        }
    }
}
