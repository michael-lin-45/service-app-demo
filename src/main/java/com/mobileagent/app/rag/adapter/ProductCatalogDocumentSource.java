package com.mobileagent.app.rag.adapter;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagDocumentSource;
import com.mobileagent.app.rag.RagEvidenceFormat;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 以 {@link ProductCatalog} 为知识源的文档源适配器（设计 v1.1 §2.1）。
 *
 * <p><b>为什么是产品目录而不是 FAQ/Excel</b>：Demo 里唯一有权威性、有自检、有责任边界的
 * 产品事实源就是 {@code ProductCatalog}（其类注释自述为 mock 产品的 Single Source of Truth）。
 * 三张 Excel 产品映射表包含大量不在目录里的产品，两份 FAQ 也不是产品事实；
 * 二者一旦进入运行时索引，模型就会拿"目录里没有的产品"当依据回答——那比指标为零严重得多。
 * 这条边界由用例 DOC-007 / DOC-008 钉住。
 *
 * <p><b>字段与解读口径的对应</b>：文档带上 type/family（是什么）、riskLevel/riskLabel（风险）、
 * yieldText（收益）、term（期限）、fee（费率）、minInvest（起投）、assets（底层资产），
 * 正好覆盖 {@code buildWealthInterpretSystemPrompt()} 原先要求模型"基于产品名称给出参考范围"的那几项，
 * 从而让「有依据就只说依据、没依据就说未获取」成为可能。
 *
 * <p>本类不持有任何可变状态，可安全并发调用。
 */
@Slf4j
public class ProductCatalogDocumentSource implements RagDocumentSource {

    // ───────────────── metadata 键名（公开常量，供测试、精排器与事件上报复用符号而非字面量） ─────────────────

    /** 来源类型。 */
    public static final String METADATA_SOURCE_TYPE = "source_type";

    /** 知识版本。 */
    public static final String METADATA_SOURCE_VERSION = "source_version";

    /** 产品编码。 */
    public static final String METADATA_PRODUCT_CODE = "product_code";

    /** 规范产品名。 */
    public static final String METADATA_PRODUCT_NAME = "product_name";

    /** 产品族。 */
    public static final String METADATA_FAMILY = "family";

    /** 产品类型。 */
    public static final String METADATA_TYPE = "type";

    /** 投资方向。 */
    public static final String METADATA_FOCUS = "focus";

    /** 风险等级。 */
    public static final String METADATA_RISK_LEVEL = "risk_level";

    /** 风险中文标签。 */
    public static final String METADATA_RISK_LABEL = "risk_label";

    /** 年化收益文本。 */
    public static final String METADATA_YIELD_TEXT = "yield_text";

    /** 投资期限文本。 */
    public static final String METADATA_TERM = "term";

    /** 费率文本。 */
    public static final String METADATA_FEE = "fee";

    /** 起投金额文本。 */
    public static final String METADATA_MIN_INVEST = "min_invest";

    /** 底层资产文本。 */
    public static final String METADATA_ASSETS = "assets";

    /** 别名（逗号连接）。 */
    public static final String METADATA_ALIASES = "aliases";

    /** 事实正文的字段顺序；标签改动会影响模型对依据的阅读顺序，故显式固定。 */
    private static final List<String> FACT_LABELS = List.of(
            "产品名称", "产品编码", "产品族", "产品类型", "投资方向",
            "风险等级", "风险标签", "年化收益", "投资期限", "费率",
            "起投金额", "底层资产", "别名");

    private final Supplier<Collection<ProductCatalog.Product>> catalog;

    /** 生产用构造：直接读 {@link ProductCatalog} 全量目录。 */
    public ProductCatalogDocumentSource() {
        this(ProductCatalog::all);
    }

    /**
     * 测试用构造：注入自定义产品集合。
     *
     * <p>存在的理由是用例 DOC-006 需要喂入含分界符、换行等**恶意字段**的产品来验证清洗，
     * 而 {@code ProductCatalog} 是编译期常量、无法从外部注入。生产装配一律用无参构造。
     *
     * @param catalog 产品集合供应器
     */
    public ProductCatalogDocumentSource(Supplier<Collection<ProductCatalog.Product>> catalog) {
        if (catalog == null) {
            throw new IllegalArgumentException("catalog supplier must not be null");
        }
        this.catalog = catalog;
    }

    @Override
    public String knowledgeVersion() {
        return RagEvidenceFormat.KNOWLEDGE_VERSION;
    }

    @Override
    public String sourceType() {
        return RagEvidenceFormat.SOURCE_TYPE;
    }

    @Override
    public List<RagDocument> loadAll() {
        List<ProductCatalog.Product> products = new ArrayList<>(catalog.get());
        // 按编码升序，保证每次启动的文档顺序、分批边界与索引内容完全可复现。
        products.sort(Comparator.comparing(ProductCatalog.Product::code));

        List<RagDocument> docs = new ArrayList<>(products.size());
        for (ProductCatalog.Product p : products) {
            docs.add(toDocument(p));
        }
        log.info("[ProductCatalogDocumentSource] loaded {} documents, knowledgeVersion={}",
                docs.size(), knowledgeVersion());
        return docs;
    }

    /**
     * 把单个目录产品渲染成一篇知识文档。
     *
     * <p>公开此方法是为了让精排器/测试能对单个产品做定点断言，而不必反复构造整份目录。
     *
     * @param p 目录产品
     * @return 文档 ID 为 {@code product:{code}}；正文为「标签：值」多行事实；metadata 为白名单字段
     */
    public RagDocument toDocument(ProductCatalog.Product p) {
        if (p == null) {
            throw new IllegalArgumentException("product must not be null");
        }

        String aliases = (p.aliases() == null || p.aliases().isEmpty())
                ? "" : String.join(",", p.aliases());

        // 正文与 metadata 都走同一套清洗，杜绝分界符/换行逃逸（DOC-006）。
        // metadata 同样要清洗：它会被原样拼进 Prompt 的事实段与事件上报，逃逸面与正文等价。
        String content = RagEvidenceFormat.renderFacts(FACT_LABELS, List.of(
                clean(p.name()), clean(p.code()), clean(p.family()), clean(p.type()), clean(p.focus()),
                clean(p.riskLevel()), clean(p.riskLabel()), clean(p.yieldText()), clean(p.term()),
                clean(p.fee()), clean(p.minInvest()), clean(p.assets()), aliases));

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(METADATA_SOURCE_TYPE, sourceType());
        metadata.put(METADATA_SOURCE_VERSION, knowledgeVersion());
        // 产品编码是匹配/排序主键，必须是洁净的 ASCII 标识，否则索引去重与稳定排序都会失真。
        metadata.put(METADATA_PRODUCT_CODE, clean(p.code()));
        metadata.put(METADATA_PRODUCT_NAME, clean(p.name()));
        metadata.put(METADATA_FAMILY, clean(p.family()));
        metadata.put(METADATA_TYPE, clean(p.type()));
        metadata.put(METADATA_FOCUS, clean(p.focus()));
        metadata.put(METADATA_RISK_LEVEL, clean(p.riskLevel()));
        metadata.put(METADATA_RISK_LABEL, clean(p.riskLabel()));
        metadata.put(METADATA_YIELD_TEXT, clean(p.yieldText()));
        metadata.put(METADATA_TERM, clean(p.term()));
        metadata.put(METADATA_FEE, clean(p.fee()));
        metadata.put(METADATA_MIN_INVEST, clean(p.minInvest()));
        metadata.put(METADATA_ASSETS, clean(p.assets()));
        metadata.put(METADATA_ALIASES, RagEvidenceFormat.sanitize(aliases));

        return RagDocument.builder()
                .id("product:" + p.code())
                .content(content)
                .metadata(metadata)
                // 初始分为 0；真实分由检索/精排阶段写入，文档源不预置任何"好看的分"。
                .score(0.0)
                .build();
    }

    /** 先归一 null，再清除分界符与结构性字符。 */
    private static String clean(String v) {
        return RagEvidenceFormat.sanitize(v);
    }
}
