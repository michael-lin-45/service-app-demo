package com.mobileagent.app.mock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 理财产品目录 — mock 产品数据的**单一事实源（Single Source of Truth）**。
 *
 * <h3>为什么存在这个类</h3>
 * <p>修复前，"产品"这个概念散落在 {@link MockBankingService} 的四处互不同步的硬编码里：
 * <ol>
 *   <li>{@code wealthFilter()} 里 ~40 条 {@code sb.append("- 产品名: ...")} 字符串</li>
 *   <li>{@code wealthInterpret()} 的 {@code switch (productName)} — 只认 4 个精确名字</li>
 *   <li>{@code getUnitPrice()} 的 {@code switch (productName)} — 同样只认 4 个精确名字</li>
 *   <li>{@code getProductInfoMap()} — 8 条 map，供 {@code portfolioCompare()} 使用</li>
 * </ol>
 *
 * <p>后果是：{@code wealthFilter()} 推荐出去的 {@code 稳利宝稳健版}、{@code 汇添富稳健债券}、
 * {@code 优选理财组合A} 等名字，回传给 {@code wealthInterpret()} 时落到 {@code default} 分支，
 * 回传给 {@code getUnitPrice()} 时单价被兜底成 {@code 1.0000} —— 用户点"购买"后金额是错的。
 *
 * <h3>修复方式</h3>
 * <p>本类收录 {@code wealthFilter()} 可能输出的**每一个产品名**（以及别名、基金代码），
 * 并为每个产品标注所属<b>产品族</b>（{@code family}）。解读与定价一律先经过
 * {@link #find(String)} 归一化，再做产品族级兜底，从而保证：
 * <pre>
 *   前端拿到的产品名 → 回传后端 → 一定能被解读 &amp; 定价链路解析
 * </pre>
 *
 * <h3>不变量（由 {@code ProductCatalogInvariantTest} 守护）</h3>
 * <p>{@code wealthFilter()} 在任意 (风险偏好 × 产品类型 × 投资方向) 组合下输出的每个产品名，
 * 都必须能被 {@link #find(String)} 命中。任何新增推荐产品如果忘了登记目录，测试会失败。
 *
 * <h3>与基金产品的边界</h3>
 * <p>真实的公募基金数据（华夏现金宝、易方达蓝筹等 9 只，含净值/费率/起购）
 * 存放于 {@code scripts/wealth/db/customer_risk.db}，由 {@code scripts/wealth/FUND_PURCHASE/} 下的
 * Python 脚本消费，服务于"基金购买"这条独立链路。本类只登记它们的名称与代码，
 * 让 {@code wealthInterpret()} 也能解读基金名称，不复刻其净值等实时字段。
 */
public final class ProductCatalog {

    private ProductCatalog() {
    }

    /**
     * 单个产品条目。
     *
     * @param code      产品代码（唯一；基金用真实 6 位代码，理财用内部编码）
     * @param name      规范产品名 —— 必须与 {@code wealthFilter()} 输出的名字逐字一致
     * @param family    产品族 —— 解读模板与申购单价的兜底粒度
     * @param type      产品类型：理财 / 基金 / 股票 / 保险 / 黄金
     * @param focus     投资方向：科技 / 新能源 / 石油 / 消费 / 医疗 / 全部
     * @param riskLevel 风险等级 R1–R5
     * @param riskLabel 风险中文标签，与 {@code wealthFilter()} 输出一致
     * @param yieldText 年化收益文本，如 {@code 3.5%}、{@code 3.0%~3.8%}
     * @param term      投资期限文本，如 {@code 灵活申赎}、{@code 锁定3个月}
     * @param fee       费率文本
     * @param minInvest 起投金额文本
     * @param assets    底层资产文本
     * @param unitPrice 申购单价（元/份）—— {@code wealthPurchase()} 用于计算总金额
     * @param aliases   别名（用户口语、短名、基金代码等），参与 {@link #find(String)} 匹配
     */
    public record Product(
            String code,
            String name,
            String family,
            String type,
            String focus,
            String riskLevel,
            String riskLabel,
            String yieldText,
            String term,
            String fee,
            String minInvest,
            String assets,
            String unitPrice,
            List<String> aliases) {
    }

    // ==================================================================
    // 产品族：决定申购单价兜底；解读模板由 Product 自身字段生成
    // ==================================================================

    /** 产品族 → 申购单价（元/份）。未登记的族一律 1.0000。 */
    private static final Map<String, String> FAMILY_UNIT_PRICE = Map.of(
            "稳利宝", "1.0000",
            "汇添富", "1.2500",
            "天天利", "1.0000",
            "安心宝", "1.0000");

    private static final String DEFAULT_UNIT_PRICE = "1.0000";

    /**
     * 产品购买能力标注：只描述**渠道能力**，不代表适当性/额度校验通过。
     *
     * <p>推荐候选不做“可购买性过滤”，而是显式标注能力，让前端决定是否显示「买入」；
     * 提交前仍由购买侧（Python 申购校验）重新核验。
     */
    public enum PurchaseCapability {
        /** 可在线购买 */
        PURCHASABLE("可在线购买", "Available online"),
        /** 仅展示（股票 / 保险 / 黄金） */
        DISPLAY_ONLY("仅展示", "Display only"),
        /** 停售或暂停申购 */
        OFF_SALE("停售或暂停申购", "Off sale or suspended"),
        /** 需进一步选择（展示款，未对应具体可申购 SKU） */
        NEED_CHOICE("需进一步选择", "Needs selection"),
        /** 不支持在线购买（私募等非 PUBLIC 身份） */
        NOT_SUPPORTED_ONLINE("不支持在线购买", "Not available online");

        private final String zh;
        private final String en;

        PurchaseCapability(String zh, String en) {
            this.zh = zh;
            this.en = en;
        }

        /**
         * 与 Jiuwen 词表一致的稳定能力码。
         *
         * <p>只用于卡片字段 / 请求契约，不参与翻译；展示文案另由 {@link #label(String)} 给出。
         */
        public String code() {
            return name();
        }

        public String label(String locale) {
            return com.mobileagent.app.i18n.AppLocale.isEnglish(locale) ? en : zh;
        }

        /** 是否允许在卡片上显示「买入」入口；前端只按该字段决定，不按类型推导。 */
        public boolean buyEnabled() {
            return this == PURCHASABLE;
        }
    }

    /** 展示款代码：只是展示身份，不对应任何具体可申购 SKU。 */
    private static final java.util.Set<String> DISPLAY_ENTRY_CODES = java.util.Set.of("HTF");

    /** 购买图拒绝在线申购的产品身份（非 PUBLIC）：不能标成“可在线购买”。 */
    private static final java.util.Set<String> NON_PUBLIC_CODES = java.util.Set.of("P00001");

    /**
     * 目录产品的购买能力。按“购买渠道 + 销售状态 + 产品身份”判定，不只按展示类型：
     * <ul>
     *   <li>期限/状态含“停售” → {@link PurchaseCapability#OFF_SALE}</li>
     *   <li>展示款（{@code HTF}）→ {@link PurchaseCapability#NEED_CHOICE}</li>
     *   <li>非 PUBLIC 身份（{@code P00001} 私募）→ {@link PurchaseCapability#NOT_SUPPORTED_ONLINE}</li>
     *   <li>理财 / 基金 → {@link PurchaseCapability#PURCHASABLE}</li>
     *   <li>股票 / 保险 / 黄金 → {@link PurchaseCapability#DISPLAY_ONLY}</li>
     * </ul>
     */
    public static PurchaseCapability capabilityOf(Product product) {
        if (product == null) {
            return null;
        }
        if (product.term() != null && product.term().contains("停售")) {
            return PurchaseCapability.OFF_SALE;
        }
        if (DISPLAY_ENTRY_CODES.contains(product.code())) {
            return PurchaseCapability.NEED_CHOICE;
        }
        if (NON_PUBLIC_CODES.contains(product.code())) {
            return PurchaseCapability.NOT_SUPPORTED_ONLINE;
        }
        if ("理财".equals(product.type()) || "基金".equals(product.type())) {
            return PurchaseCapability.PURCHASABLE;
        }
        return PurchaseCapability.DISPLAY_ONLY;
    }

    /** 按代码或名称查能力；未识别返回 {@code null}（调用方不得把 null 当成可购买）。 */
    public static PurchaseCapability capabilityOf(String codeOrName) {
        return find(codeOrName).map(ProductCatalog::capabilityOf).orElse(null);
    }


    // ==================================================================
    // 产品目录
    // ==================================================================

    private static final List<Product> PRODUCTS = List.of(

            // ─────────────── 理财 · 进取型（激进） ───────────────
            p("WL-KJ-JJ", "科技主题理财进取版", "稳利宝", "理财", "科技", "R5", "高风险",
                    "5.5%", "锁定6个月", "0", "1万", "科技股、可转债", al()),
            p("WL-XNY-JJ", "新能源主题理财", "稳利宝", "理财", "新能源", "R5", "高风险",
                    "5.8%", "锁定1年", "0", "1万", "新能源产业链股票、可转债", al()),
            p("WL-YX-JJ", "优选理财进取版", "稳利宝", "理财", "全部", "R5", "高风险",
                    "5.5%", "锁定6个月", "0", "1万", "权益类资产、混合策略", al("进取版理财")),
            p("WL-GK-JJ", "激进成长股组合", "稳利宝", "股票", "全部", "R5", "高风险",
                    "8.0%", "灵活交易", "0.025%", "1万", "成长型股票", al()),

            // ─────────────── 基金 · 进取型（激进） ───────────────
            p("JJ-KJ-CZ", "科技成长基金", "科技成长基金", "基金", "科技", "R4", "高风险",
                    "6.8%", "锁定1年", "1.2%", "1000元", "科技股、成长股", al("科技成长")),
            p("JJ-XNY-JQ", "新能源进取基金", "新能源进取基金", "基金", "新能源", "R4", "高风险",
                    "6.2%", "锁定1年", "1.0%", "1000元", "新能源股票", al("新能源进取")),
            p("JJ-NY-JX", "能源精选基金", "能源精选基金", "基金", "石油", "R5", "高风险",
                    "5.9%", "锁定1年", "1.0%", "1000元", "石油石化板块股票", al("能源精选")),
            p("JJ-CZ-YX", "成长优选基金", "成长优选基金", "基金", "全部", "R5", "高风险",
                    "6.5%", "锁定1年", "1.2%", "1000元", "成长型股票、混合策略", al("成长优选")),

            // ─────────────── 股票 · 进取型（激进） ───────────────
            p("GP-KJ-LT", "科技龙头组合", "科技龙头组合", "股票", "科技", "R5", "高风险",
                    "8.5%", "灵活交易", "0.025%", "1万", "科技板块龙头股", al()),
            p("GP-XNY-LT", "新能源龙头股", "新能源龙头股", "股票", "新能源", "R5", "高风险",
                    "7.8%", "灵活交易", "0.025%", "1万", "新能源板块龙头股", al()),

            // ─────────────── 保险 · 黄金 · 进取型（激进） ───────────────
            p("BX-TL-JJ", "投连险进取版", "投连险进取版", "保险", "全部", "R5", "高风险",
                    "5.0%", "锁定3年", "0", "1万", "权益类投资账户", al("投连险")),
            p("HJ-ETF-LJ", "黄金ETF联接", "黄金ETF联接", "黄金", "全部", "R5", "高风险",
                    "8.2%(浮动)", "灵活申赎", "0.5%", "1元", "上海金交所黄金现货合约", al("黄金ETF")),

            // ─────────────── 跨类型兜底（激进 · 类型=全部） ───────────────
            p("TLL-JJ", "天天利进取版", "天天利", "理财", "全部", "R4", "中高风险",
                    "4.2%", "灵活申赎", "0", "1元", "同业存单、短债", al("天天利进取")),
            p("HTF-JX", "汇添富精选混合", "汇添富", "基金", "全部", "R5", "高风险",
                    "5.8%", "锁定6个月", "1.5%", "1000元", "股票60%+债券40%", al("汇添富精选")),

            // ─────────────── 理财 · 稳健型（保守） ───────────────
            p("WL-KJ-WJ", "科技蓝筹稳健债", "稳利宝", "理财", "科技", "R1", "低风险",
                    "3.0%", "灵活申赎", "0", "1万", "科技板块蓝筹债、金融债", al()),
            p("WL-XNY-WJ-BS", "新能源稳健理财（保守型）", "稳利宝", "理财", "新能源", "R1", "低风险",
                    "2.9%", "锁定3个月", "0", "1万", "新能源板块信用债、金融债", al("新能源稳健理财保守")),
            p("AXB-DQ", "安心宝定期", "安心宝", "理财", "全部", "R1", "低风险",
                    "2.8%", "锁定3个月", "0", "5万", "银行存款、国债", al("安心宝定期版")),
            p("WLB-BB", "稳利宝保本版", "稳利宝", "理财", "全部", "R1", "低风险",
                    "3.0%", "灵活申赎", "0", "1万", "国债、政策性金融债", al("稳利宝保本")),
            p("GZ-NHG", "国债逆回购", "国债逆回购", "理财", "全部", "R1", "极低风险",
                    "2.5%", "隔夜", "0", "1000元", "国债回购", al("逆回购")),
            // Demo 历史主路径产品。收益只保留仓内已有事实“按日计提”，不补造年化数值。
            p("ZZY", "朝朝盈", "朝朝盈", "理财", "全部", "R1", "低风险",
                    "收益按日计提（Demo 未提供年化数值）", "随时申赎", "0", "1元",
                    "现金管理类资产（类似货币基金）", al("朝朝盈理财", "朝朝盈理财产品")),

            // ─────────────── 基金 · 稳健型（保守） ───────────────
            p("JJ-KJ-WJ", "科技稳健债基", "科技稳健债基", "基金", "科技", "R1", "低风险",
                    "3.2%", "灵活申赎", "0.12%", "100元", "科技板块信用债", al("科技稳健债基")),
            p("WLB-HB", "稳利宝货币基金", "稳利宝", "基金", "全部", "R1", "极低风险",
                    "2.3%", "灵活申赎", "0", "1元", "国债、同业存单", al("稳利宝货币")),

            // ─────────────── 股票 · 稳健型（保守） ───────────────
            p("GP-GX-LC", "高股息蓝筹股", "高股息蓝筹股", "股票", "全部", "R1", "低风险",
                    "4.5%", "长期持有", "0.025%", "1万", "高股息蓝筹股", al("高股息蓝筹")),

            // ─────────────── 保险 · 黄金 · 稳健型（保守） ───────────────
            p("BX-NJ-WJ", "年金险稳健版", "年金险稳健版", "保险", "全部", "R1", "低风险",
                    "3.0%", "锁定5年", "0", "1万", "固定收益类资产", al("年金险")),
            p("HJ-JCJ", "积存金", "积存金", "黄金", "全部", "R1", "低风险",
                    "3.5%(浮动)", "灵活申赎", "0.5%", "1元", "上海金交所实物黄金", al("积存金")),

            // ─────────────── 理财 · 稳健型（默认/稳健） ───────────────
            p("WL-KJ-HH", "科技稳健混合理财", "稳利宝", "理财", "科技", "R2", "中低风险",
                    "4.2%", "锁定6个月", "0", "1万", "科技板块债券+混合资产", al()),
            p("WL-XNY-WJ", "新能源稳健理财", "稳利宝", "理财", "新能源", "R2", "中低风险",
                    "3.9%", "锁定3个月", "0", "1万", "新能源板块债券+混合资产", al()),
            // ★ 注意：wealthFilter 稳健分支输出的"稳利宝稳健版"是目录里最重要的条目 ——
            //   它既是推荐列表的头号产品，也是用户最可能回传的名字。
            p("WLB-WJ", "稳利宝稳健版", "稳利宝", "理财", "全部", "R2", "中低风险",
                    "3.5%", "灵活申赎", "0", "1万", "国债、政策性金融债、银行存款", al("稳利宝")),

            // ─────────────── 基金 · 稳健型（默认/稳健） ───────────────
            p("JJ-KJ-HH", "科技稳健混合基金", "科技稳健混合基金", "基金", "科技", "R2", "中低风险",
                    "4.5%", "锁定6个月", "0.15%", "100元", "科技板块债券+股票", al("科技稳健混合")),
            p("JJ-XNY-WJ", "新能源稳健债基", "新能源稳健债基", "基金", "新能源", "R2", "中低风险",
                    "3.9%", "锁定3个月", "0.12%", "100元", "新能源板块债券", al("新能源稳健债基")),
            p("JJ-HS300", "沪深300指数基金", "沪深300指数基金", "基金", "全部", "R3", "中风险",
                    "4.5%", "灵活申赎", "0.5%", "10元", "沪深300成分股", al("沪深300", "300指数基金")),

            // ─────────────── 股票 · 稳健型（默认/稳健） ───────────────
            p("GP-HL-DB", "红利低波组合", "红利低波组合", "股票", "全部", "R3", "中风险",
                    "5.0%", "灵活交易", "0.025%", "1万", "高股息低波动股票", al("红利低波")),

            // ─────────────── 保险 · 黄金 · 稳健型（默认/稳健） ───────────────
            p("BX-ZE-SS", "增额终身寿险", "增额终身寿险", "保险", "全部", "R1", "低风险",
                    "3.2%", "长期持有", "0", "1万", "固定收益类资产", al("增额寿险")),
            p("HJ-JCJH", "黄金积存计划", "黄金积存计划", "黄金", "全部", "R2", "中低风险",
                    "4.0%(浮动)", "定投", "0.5%", "1元", "上海金交所实物黄金", al("黄金积存")),

            // ─────────────── 理财/基金 · 稳健型（默认/稳健 · 类型=全部） ───────────────
            p("HTF-WJ", "汇添富稳健债券", "汇添富", "基金", "全部", "R2", "中低风险",
                    "3.8%", "锁定3个月", "0.12%", "100元", "债券80%+股票20%", al("汇添富稳健")),
            p("YX-A", "优选理财组合A", "优选理财组合A", "理财", "全部", "R3", "中风险",
                    "4.0%", "锁定6个月", "0.3%", "1万", "债券+混合基金", al("优选理财组合")),

            // ─────────────── 四款基础理财（wealthInterpret 传统四大产品） ───────────────
            p("WLB", "稳利宝", "稳利宝", "理财", "全部", "R2", "中低风险",
                    "3.0%~3.8%", "灵活申赎", "0", "1万", "国债、政策性金融债、银行存款", al("稳利宝基础版")),
            p("HTF", "汇添富", "汇添富", "基金", "全部", "R3", "中风险",
                    "3.8%~5.8%", "锁定3~6个月", "0.5%", "1000元", "债券80%+股票20%", al("汇添富基础版")),
            p("TTL", "天天利", "天天利", "理财", "全部", "R1", "低风险",
                    "2.8%~4.2%", "灵活申赎", "0", "1元", "同业存单、央行票据", al("天天利基础版")),
            p("AXB", "安心宝", "安心宝", "理财", "全部", "R1", "低风险",
                    "2.8%~3.0%", "锁定3个月", "0", "5万", "银行存款、国债", al("安心宝基础版")),

            // ─────────────── 公募基金（真实种子数据，来源 scripts/wealth/db/init_db.py） ───────────────
            // 仅登记名称/代码/风险/起购，供 wealthInterpret 解读与 portfolioCompare 对比；
            // 净值、实际申购请走 FUND_PURCHASE 链路。
            p("001051", "华夏现金宝货币基金", "华夏现金宝货币基金", "基金", "全部", "R1", "低风险",
                    "1.8%~2.2%", "灵活申赎", "0.12%", "100元", "货币市场工具、同业存单", al("华夏现金宝", "001051")),
            p("003171", "鹏华安盈增新货币A", "鹏华安盈增新货币A", "基金", "全部", "R1", "低风险",
                    "1.8%~2.2%", "灵活申赎", "0.12%", "100元", "货币市场工具、同业存单", al("鹏华安盈增", "003171")),
            p("519066", "汇添富蓝筹稳健混合", "汇添富", "基金", "全部", "R2", "中低风险",
                    "3.5%~4.5%", "灵活申赎", "0.12%", "100元", "蓝筹股+债券", al("汇添富蓝筹", "519066")),
            p("005827", "易方达蓝筹精选混合", "易方达蓝筹精选混合", "基金", "全部", "R3", "中风险",
                    "4.0%~6.0%", "灵活申赎", "0.15%", "100元", "蓝筹股+债券", al("易方达蓝筹", "005827")),
            p("002340", "华夏行业景气混合", "华夏行业景气混合", "基金", "全部", "R3", "中风险",
                    "4.0%~6.0%", "灵活申赎", "0.15%", "100元", "景气行业股票", al("华夏行业景气", "002340")),
            p("161725", "招商中证白酒指数LOF", "招商中证白酒指数LOF", "基金", "消费", "R4", "高风险",
                    "5.0%~9.0%", "灵活申赎", "0.15%", "100元", "白酒板块指数成分股", al("招商白酒", "白酒指数", "161725")),
            p("004854", "广发中证白酒指数A", "广发中证白酒指数A", "基金", "消费", "R4", "高风险",
                    "5.0%~9.0%", "灵活申赎", "0.15%", "100元", "白酒板块指数成分股", al("广发白酒", "004854")),
            p("P00001", "高净值专享私募1号", "高净值专享私募1号", "基金", "全部", "R4", "高风险",
                    "6.0%~10.0%", "锁定1年", "1.5%", "100万", "多策略私募资产", al("私募1号", "P00001")),
            p("006327", "已停售债券基金A", "已停售债券基金A", "基金", "全部", "R2", "中低风险",
                    "3.0%~4.0%", "已停售", "0.12%", "100元", "债券", al("停售债券A", "006327")));

    /** 简短构造器糖果 —— 让上面的目录表保持可读 */
    private static Product p(String code, String name, String family, String type, String focus,
                             String riskLevel, String riskLabel, String yieldText, String term,
                             String fee, String minInvest, String assets, List<String> aliases) {
        String unitPrice = FAMILY_UNIT_PRICE.getOrDefault(family, DEFAULT_UNIT_PRICE);
        return new Product(code, name, family, type, focus, riskLevel, riskLabel,
                yieldText, term, fee, minInvest, assets, unitPrice, aliases);
    }

    /** 空别名列表的简写 */
    private static List<String> al(String... extra) {
        return extra.length == 0 ? List.of() : List.of(extra);
    }

    // ==================================================================
    // 索引
    // ==================================================================

    /** 代码 → 产品 */
    private static final Map<String, Product> BY_CODE = index(Product::code);

    /** 规范名 → 产品（规范名唯一，重复会被 {@link #assertNoDuplicateNames()} 拦下） */
    private static final Map<String, Product> BY_NAME = index(Product::name);

    /** 索引键按长度降序 —— 保证 "稳利宝稳健版" 先于 "稳利宝" 命中 */
    private static final List<Map.Entry<String, Product>> BY_ALIAS_DESC = buildAliasIndex();

    private static Map<String, Product> index(Function<Product, String> keyFn) {
        return PRODUCTS.stream().collect(Collectors.toUnmodifiableMap(
                p -> norm(keyFn.apply(p)),
                Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException(
                            "ProductCatalog 存在重复键: " + a.name() + " / " + b.name()
                                    + "。产品名必须唯一，否则 find() 结果不确定。");
                }));
    }

    private static List<Map.Entry<String, Product>> buildAliasIndex() {
        List<Map.Entry<String, Product>> entries = new ArrayList<>();
        for (Product prod : PRODUCTS) {
            for (String alias : prod.aliases()) {
                entries.add(Map.entry(norm(alias), prod));
            }
            // 规范名也参与"包含匹配"，但排在别名之后由长度决定
            entries.add(Map.entry(norm(prod.name()), prod));
        }
        entries.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));
        return List.copyOf(entries);
    }

    /** 归一化：去空白、去全角空格、小写（对中文无影响，对基金代码/英文有意义） */
    private static String norm(String raw) {
        if (raw == null) return "";
        return raw.replace("\u3000", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    // ==================================================================
    // 查询 API
    // ==================================================================

    /**
     * 按用户/上游给出的任意形态名称解析产品。
     *
     * <p>匹配优先级（先精确后模糊，模糊匹配按候选长度降序，避免短名抢先命中）：
     * <ol>
     *   <li>规范名精确匹配</li>
     *   <li>产品代码精确匹配</li>
     *   <li>别名精确匹配</li>
     *   <li>包含匹配：候选名出现在入参中（如 {@code "我想买稳利宝稳健版"}）</li>
     *   <li>包含匹配：入参出现在候选名中（如入参 {@code "汇添富"} 命中 {@code "汇添富稳健债券"}）</li>
     * </ol>
     *
     * @param raw 原始名称，可为 null
     * @return 命中的产品；无法识别时返回 {@link Optional#empty()}
     */
    public static Optional<Product> find(String raw) {
        String key = norm(raw);
        if (key.isEmpty()) return Optional.empty();

        Product exact = BY_NAME.get(key);
        if (exact != null) return Optional.of(exact);

        Product byCode = BY_CODE.get(key);
        if (byCode != null) return Optional.of(byCode);

        String englishCode = com.mobileagent.app.i18n.ProductEnglishCatalog.codeOfExactName(key);
        if (englishCode != null) {
            Product byEnglish = BY_CODE.get(englishCode);
            if (byEnglish != null) return Optional.of(byEnglish);
        }

        // 别名 / 包含匹配：索引已按长度降序，第一个命中即最优
        for (Map.Entry<String, Product> e : BY_ALIAS_DESC) {
            String candidate = e.getKey();
            if (candidate.isEmpty()) continue;
            if (key.contains(candidate) || candidate.contains(key)) {
                return Optional.of(e.getValue());
            }
        }
        return Optional.empty();
    }

    /**
     * 解析产品族 —— 解读模板与申购单价的兜底粒度。
     *
     * @return 命中的产品族名；未识别时原样返回入参（保持旧行为，不静默改写用户输入）
     */
    public static String familyOf(String raw) {
        return find(raw).map(Product::family).orElse(raw);
    }

    /** 申购单价（元/份）。未识别产品按 1.0000 兜底，与修复前行为一致。 */
    public static String unitPriceOf(String raw) {
        return find(raw).map(Product::unitPrice).orElse(DEFAULT_UNIT_PRICE);
    }

    /** 全部产品（只读） */
    public static Collection<Product> all() {
        return PRODUCTS;
    }

    /** 按产品类型筛选，用于测试与调试 */
    public static List<Product> byType(String type) {
        return PRODUCTS.stream().filter(p -> p.type().equals(type)).toList();
    }

    /** 供不变量测试断言使用：目录中是否存在某个精确规范名 */
    public static boolean hasName(String name) {
        return BY_NAME.containsKey(norm(name));
    }

    // ==================================================================
    // 启动期自检：目录本身的一致性
    // ==================================================================

    static {
        // 规范名重复会让 find() 结果随索引顺序漂移 —— 必须启动即失败。
        //（BY_NAME 的 build 阶段已用 merge 函数拦截，这里再显式断言一次以给出集合视角的报错。）
        long distinctNames = PRODUCTS.stream().map(p -> norm(p.name())).distinct().count();
        if (distinctNames != PRODUCTS.size()) {
            List<String> dupes = PRODUCTS.stream()
                    .collect(Collectors.groupingBy(p -> norm(p.name()), Collectors.counting()))
                    .entrySet().stream()
                    .filter(e -> e.getValue() > 1)
                    .map(Map.Entry::getKey)
                    .toList();
            throw new IllegalStateException("ProductCatalog 规范名重复: " + dupes
                    + "。find() 将无法确定返回哪一个产品。");
        }

        long distinctCodes = PRODUCTS.stream().map(p -> norm(p.code())).distinct().count();
        if (distinctCodes != PRODUCTS.size()) {
            throw new IllegalStateException("ProductCatalog 产品代码重复，无法唯一定位产品。");
        }

        // 单价必须是可解析的十进制，否则 wealthPurchase() 会在运行时抛 NumberFormatException
        for (Product p : PRODUCTS) {
            try {
                new java.math.BigDecimal(p.unitPrice());
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "产品 [" + p.name() + "] 的 unitPrice 不是合法数字: " + p.unitPrice(), e);
            }
        }
    }
}
