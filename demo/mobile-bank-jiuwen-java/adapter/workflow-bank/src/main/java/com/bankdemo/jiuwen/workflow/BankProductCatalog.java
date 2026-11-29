package com.bankdemo.jiuwen.workflow;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 演示产品目录（Spring AI 版 {@code ProductCatalog} 的 adapter 侧移植副本）。
 *
 * <p>只读：不新增产品、不合并用户输入。产品名/代码/别名归一化后用于推荐过滤与产品解读，
 * 因此前端从推荐列表回传的任何规范名都能被解读链路命中。</p>
 */
final class BankProductCatalog {

    record Product(String code, String name, String type, String focus, String riskLevel,
            String riskLabel, String yieldText, String term, String fee, String minInvest, String assets) {
    }

    /**
     * 购买状态词表（与 bank-i18n 侧对齐的唯一一组词，命名待对方同步）。
     *
     * <p>推荐侧只用其中的能力子集（{@link #PURCHASABLE} / {@link #DISPLAY_ONLY} /
     * {@link #OFF_SALE} / {@link #NEED_CHOICE} / {@link #NOT_SUPPORTED_ONLINE}），
     * 购买侧另加 {@link #NOT_FOUND} 与 {@link #BELOW_MIN} 两个受理结果。</p>
     */
    enum PurchaseStatus {
        /** 可在线购买 */
        PURCHASABLE("可在线购买"),
        /** 未找到匹配 */
        NOT_FOUND("未找到匹配"),
        /** 不支持在线购买（私募等需线下核验的产品） */
        NOT_SUPPORTED_ONLINE("不支持在线购买"),
        /** 仅展示（股票/保险/黄金等不在在线购买范围内） */
        DISPLAY_ONLY("仅展示"),
        /** 停售/暂停申购 */
        OFF_SALE("停售"),
        /** 需进一步选择（展示款对应多只可申购 SKU，或名称命中多只候选） */
        NEED_CHOICE("需进一步选择"),
        /** 低于起购价 */
        BELOW_MIN("低于起购价");

        private final String label;

        PurchaseStatus(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    private static final String ALL = "全部";

    private static final List<Product> PRODUCTS = List.of(
            // 理财 · 进取型
            p("WL-KJ-JJ", "科技主题理财进取版", "理财", "科技", "R5", "高风险", "5.5%", "锁定6个月", "0", "1万", "科技股、可转债"),
            p("WL-XNY-JJ", "新能源主题理财", "理财", "新能源", "R5", "高风险", "5.8%", "锁定1年", "0", "1万", "新能源产业链股票、可转债"),
            p("WL-YX-JJ", "优选理财进取版", "理财", ALL, "R5", "高风险", "5.5%", "锁定6个月", "0", "1万", "权益类资产、混合策略"),
            p("WL-GK-JJ", "激进成长股组合", "股票", ALL, "R5", "高风险", "8.0%", "灵活交易", "0.025%", "1万", "成长型股票"),
            // 基金 · 进取型
            p("JJ-KJ-CZ", "科技成长基金", "基金", "科技", "R4", "高风险", "6.8%", "锁定1年", "1.2%", "1000元", "科技股、成长股"),
            p("JJ-XNY-JQ", "新能源进取基金", "基金", "新能源", "R4", "高风险", "6.2%", "锁定1年", "1.0%", "1000元", "新能源股票"),
            p("JJ-NY-JX", "能源精选基金", "基金", "石油", "R5", "高风险", "5.9%", "锁定1年", "1.0%", "1000元", "石油石化板块股票"),
            p("JJ-CZ-YX", "成长优选基金", "基金", ALL, "R5", "高风险", "6.5%", "锁定1年", "1.2%", "1000元", "成长型股票、混合策略"),
            // 股票 · 进取型
            p("GP-KJ-LT", "科技龙头组合", "股票", "科技", "R5", "高风险", "8.5%", "灵活交易", "0.025%", "1万", "科技板块龙头股"),
            p("GP-XNY-LT", "新能源龙头股", "股票", "新能源", "R5", "高风险", "7.8%", "灵活交易", "0.025%", "1万", "新能源板块龙头股"),
            // 保险 / 黄金 · 进取型
            p("BX-TL-JJ", "投连险进取版", "保险", ALL, "R5", "高风险", "5.0%", "锁定3年", "0", "1万", "权益类投资账户"),
            p("HJ-ETF-LJ", "黄金ETF联接", "黄金", ALL, "R5", "高风险", "8.2%(浮动)", "灵活申赎", "0.5%", "1元", "上海金交所黄金现货合约"),
            // 跨类型兜底 · 激进
            p("TLL-JJ", "天天利进取版", "理财", ALL, "R4", "中高风险", "4.2%", "灵活申赎", "0", "1元", "同业存单、短债"),
            p("HTF-JX", "汇添富精选混合", "基金", ALL, "R5", "高风险", "5.8%", "锁定6个月", "1.5%", "1000元", "股票60%+债券40%"),
            // 理财 · 稳健型
            p("WL-KJ-WJ", "科技蓝筹稳健债", "理财", "科技", "R1", "低风险", "3.0%", "灵活申赎", "0", "1万", "科技板块蓝筹债、金融债"),
            p("WL-XNY-WJ-BS", "新能源稳健理财（保守型）", "理财", "新能源", "R1", "低风险", "2.9%", "锁定3个月", "0", "1万", "新能源板块信用债、金融债"),
            p("AXB-DQ", "安心宝定期", "理财", ALL, "R1", "低风险", "2.8%", "锁定3个月", "0", "5万", "银行存款、国债"),
            p("WLB-BB", "稳利宝保本版", "理财", ALL, "R1", "低风险", "3.0%", "灵活申赎", "0", "1万", "国债、政策性金融债"),
            p("GZ-NHG", "国债逆回购", "理财", ALL, "R1", "极低风险", "2.5%", "隔夜", "0", "1000元", "国债回购"),
            p("ZZY", "朝朝盈", "理财", ALL, "R1", "低风险", "收益按日计提（Demo 未提供年化数值）", "随时申赎", "0", "1元",
                    "现金管理类资产（类似货币基金）"),
            // 基金 · 稳健型
            p("JJ-KJ-WJ", "科技稳健债基", "基金", "科技", "R1", "低风险", "3.2%", "灵活申赎", "0.12%", "100元", "科技板块信用债"),
            p("WLB-HB", "稳利宝货币基金", "基金", ALL, "R1", "极低风险", "2.3%", "灵活申赎", "0", "1元", "国债、同业存单"),
            // 股票 / 保险 / 黄金 · 稳健型
            p("GP-GX-LC", "高股息蓝筹股", "股票", ALL, "R1", "低风险", "4.5%", "长期持有", "0.025%", "1万", "高股息蓝筹股"),
            p("BX-NJ-WJ", "年金险稳健版", "保险", ALL, "R1", "低风险", "3.0%", "锁定5年", "0", "1万", "固定收益类资产"),
            p("HJ-JCJ", "积存金", "黄金", ALL, "R1", "低风险", "3.5%(浮动)", "灵活申赎", "0.5%", "1元", "上海金交所实物黄金"),
            // 理财 · 稳健（默认）
            p("WL-KJ-HH", "科技稳健混合理财", "理财", "科技", "R2", "中低风险", "4.2%", "锁定6个月", "0", "1万", "科技板块债券+混合资产"),
            p("WL-XNY-WJ", "新能源稳健理财", "理财", "新能源", "R2", "中低风险", "3.9%", "锁定3个月", "0", "1万", "新能源板块债券+混合资产"),
            p("WLB-WJ", "稳利宝稳健版", "理财", ALL, "R2", "中低风险", "3.5%", "灵活申赎", "0", "1万", "国债、政策性金融债、银行存款"),
            // 基金 · 稳健（默认）
            p("JJ-KJ-HH", "科技稳健混合基金", "基金", "科技", "R2", "中低风险", "4.5%", "锁定6个月", "0.15%", "100元", "科技板块债券+股票"),
            p("JJ-XNY-WJ", "新能源稳健债基", "基金", "新能源", "R2", "中低风险", "3.9%", "锁定3个月", "0.12%", "100元", "新能源板块债券"),
            p("JJ-HS300", "沪深300指数基金", "基金", ALL, "R3", "中风险", "4.5%", "灵活申赎", "0.5%", "10元", "沪深300成分股"),
            // 股票 / 保险 / 黄金 · 稳健（默认）
            p("GP-HL-DB", "红利低波组合", "股票", ALL, "R3", "中风险", "5.0%", "灵活交易", "0.025%", "1万", "高股息低波动股票"),
            p("BX-ZE-SS", "增额终身寿险", "保险", ALL, "R1", "低风险", "3.2%", "长期持有", "0", "1万", "固定收益类资产"),
            p("HJ-JCJH", "黄金积存计划", "黄金", ALL, "R2", "中低风险", "4.0%(浮动)", "定投", "0.5%", "1元", "上海金交所实物黄金"),
            // 理财/基金 · 稳健（类型=全部）
            p("HTF-WJ", "汇添富稳健债券", "基金", ALL, "R2", "中低风险", "3.8%", "锁定3个月", "0.12%", "100元", "债券80%+股票20%"),
            p("YX-A", "优选理财组合A", "理财", ALL, "R3", "中风险", "4.0%", "锁定6个月", "0.3%", "1万", "债券+混合基金"),
            // 四款基础理财
            p("WLB", "稳利宝", "理财", ALL, "R2", "中低风险", "3.0%~3.8%", "灵活申赎", "0", "1万", "国债、政策性金融债、银行存款"),
            p("HTF", "汇添富", "基金", ALL, "R3", "中风险", "3.8%~5.8%", "锁定3~6个月", "0.5%", "1000元", "债券80%+股票20%"),
            p("TTL", "天天利", "理财", ALL, "R1", "低风险", "2.8%~4.2%", "灵活申赎", "0", "1元", "同业存单、央行票据"),
            p("AXB", "安心宝", "理财", ALL, "R1", "低风险", "2.8%~3.0%", "锁定3个月", "0", "5万", "银行存款、国债"),
            // 公募基金种子数据
            p("001051", "华夏现金宝货币基金", "基金", ALL, "R1", "低风险", "1.8%~2.2%", "灵活申赎", "0.12%", "100元", "货币市场工具、同业存单"),
            p("003171", "鹏华安盈增新货币A", "基金", ALL, "R1", "低风险", "1.8%~2.2%", "灵活申赎", "0.12%", "100元", "货币市场工具、同业存单"),
            p("519066", "汇添富蓝筹稳健混合", "基金", ALL, "R2", "中低风险", "3.5%~4.5%", "灵活申赎", "0.12%", "100元", "蓝筹股+债券"),
            p("005827", "易方达蓝筹精选混合", "基金", ALL, "R3", "中风险", "4.0%~6.0%", "灵活申赎", "0.15%", "100元", "蓝筹股+债券"),
            p("002340", "华夏行业景气混合", "基金", ALL, "R3", "中风险", "4.0%~6.0%", "灵活申赎", "0.15%", "100元", "景气行业股票"),
            p("161725", "招商中证白酒指数LOF", "基金", "消费", "R4", "高风险", "5.0%~9.0%", "灵活申赎", "0.15%", "100元", "白酒板块指数成分股"),
            p("004854", "广发中证白酒指数A", "基金", "消费", "R4", "高风险", "5.0%~9.0%", "灵活申赎", "0.15%", "100元", "白酒板块指数成分股"),
            p("P00001", "高净值专享私募1号", "基金", ALL, "R4", "高风险", "6.0%~10.0%", "锁定1年", "1.5%", "100万", "多策略私募资产"),
            p("006327", "已停售债券基金A", "基金", ALL, "R2", "中低风险", "3.0%~4.0%", "已停售", "0.12%", "100元", "债券"));

    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("稳利宝", "WLB-WJ"),
            Map.entry("稳利宝基础版", "WLB"),
            Map.entry("稳利宝保本", "WLB-BB"),
            Map.entry("稳利宝货币", "WLB-HB"),
            Map.entry("进取版理财", "WL-YX-JJ"),
            Map.entry("科技成长", "JJ-KJ-CZ"),
            Map.entry("新能源进取", "JJ-XNY-JQ"),
            Map.entry("能源精选", "JJ-NY-JX"),
            Map.entry("成长优选", "JJ-CZ-YX"),
            Map.entry("投连险", "BX-TL-JJ"),
            Map.entry("黄金ETF", "HJ-ETF-LJ"),
            Map.entry("黄金积存", "HJ-JCJH"),
            Map.entry("天天利进取", "TLL-JJ"),
            Map.entry("天天利基础版", "TTL"),
            Map.entry("汇添富精选", "HTF-JX"),
            Map.entry("汇添富稳健", "HTF-WJ"),
            Map.entry("汇添富蓝筹", "519066"),
            Map.entry("汇添富基础版", "HTF"),
            Map.entry("安心宝定期版", "AXB-DQ"),
            Map.entry("安心宝基础版", "AXB"),
            Map.entry("逆回购", "GZ-NHG"),
            Map.entry("朝朝盈理财", "ZZY"),
            Map.entry("朝朝盈理财产品", "ZZY"),
            Map.entry("科技稳健混合", "JJ-KJ-HH"),
            Map.entry("新能源稳健债基", "JJ-XNY-WJ"),
            Map.entry("黄金积存计划", "HJ-JCJH"),
            Map.entry("沪深300", "JJ-HS300"),
            Map.entry("300指数基金", "JJ-HS300"),
            Map.entry("红利低波", "GP-HL-DB"),
            Map.entry("增额寿险", "BX-ZE-SS"),
            Map.entry("华夏现金宝", "001051"),
            Map.entry("鹏华安盈增", "003171"),
            Map.entry("易方达蓝筹", "005827"),
            Map.entry("华夏行业景气", "002340"),
            Map.entry("招商白酒", "161725"),
            Map.entry("白酒指数", "161725"),
            Map.entry("广发白酒", "004854"),
            Map.entry("私募1号", "P00001"),
            Map.entry("停售债券A", "006327"),
            Map.entry("新能源稳健理财保守", "WL-XNY-WJ-BS"));

    private BankProductCatalog() {
    }

    private static Product p(String code, String name, String type, String focus, String riskLevel,
            String riskLabel, String yieldText, String term, String fee, String minInvest, String assets) {
        return new Product(code, name, type, focus, riskLevel, riskLabel, yieldText, term, fee, minInvest, assets);
    }

    static List<Product> all() {
        return PRODUCTS;
    }

    /** 按风险等级过滤（R1–R5），返回顺序与目录一致。 */
    static List<Product> byRisk(String risk) {
        return PRODUCTS.stream().filter(product -> risk.equalsIgnoreCase(product.riskLevel())).toList();
    }

    /**
     * 展示款 → 具体可申购 SKU。
     *
     * <p>“汇添富”（HTF）在共享购买种子里没有同码行，实际可申购的是三只具体基金；
     * 购买必须先让用户选具体产品，不能静默挑一只。其余展示款（稳利宝/天天利/安心宝）
     * 在种子里有同码可申购行，仍按 {@link #PURCHASABLE} 处理。</p>
     */
    private static final Map<String, List<String>> DISPLAY_WRAPPER_CHOICES = Map.of(
            "HTF", List.of("519066", "HTF-WJ", "HTF-JX"));

    /**
     * 购买能力判定（单一真源见跟踪文档；共享 DB 收敛前先在 adapter 显式标注）。
     *
     * <ol>
     *   <li>term 为“已停售” → {@link PurchaseStatus#OFF_SALE};</li>
     *   <li>非理财/基金（股票、保险、黄金） → {@link PurchaseStatus#DISPLAY_ONLY};</li>
     *   <li>私募类 → {@link PurchaseStatus#NOT_SUPPORTED_ONLINE};</li>
     *   <li>展示款对应多只 SKU → {@link PurchaseStatus#NEED_CHOICE};</li>
     *   <li>其余 → {@link PurchaseStatus#PURCHASABLE}。</li>
     * </ol>
     */
    static PurchaseStatus capabilityOf(Product product) {
        if (product == null) {
            return PurchaseStatus.NOT_FOUND;
        }
        if ("已停售".equals(product.term())) {
            return PurchaseStatus.OFF_SALE;
        }
        if (!("理财".equals(product.type()) || "基金".equals(product.type()))) {
            return PurchaseStatus.DISPLAY_ONLY;
        }
        if (product.name().contains("私募")) {
            return PurchaseStatus.NOT_SUPPORTED_ONLINE;
        }
        if (DISPLAY_WRAPPER_CHOICES.containsKey(product.code())) {
            return PurchaseStatus.NEED_CHOICE;
        }
        return PurchaseStatus.PURCHASABLE;
    }

    /** 展示款对应的具体可申购产品；非展示款返回空列表。 */
    static List<Product> choicesFor(Product product) {
        if (product == null) {
            return List.of();
        }
        var codes = DISPLAY_WRAPPER_CHOICES.get(product.code());
        if (codes == null) {
            return List.of();
        }
        var choices = new ArrayList<Product>();
        for (String code : codes) {
            byCode(code).ifPresent(choices::add);
        }
        return List.copyOf(choices);
    }

    /** 起购金额（元）：把目录展示值（1万/100万/1000元/1元）归一为数值。 */
    static BigDecimal minAmountOf(Product product) {
        String raw = product.minInvest() == null ? "" : product.minInvest().replace("元", "").replace(" ", "").trim();
        if (raw.isEmpty()) {
            return BigDecimal.ZERO;
        }
        if (raw.endsWith("万")) {
            return new BigDecimal(raw.substring(0, raw.length() - 1)).multiply(BigDecimal.valueOf(10000));
        }
        return new BigDecimal(raw);
    }

    /** 稳定产品代码精确命中（大小写/空白归一）。 */
    static Optional<Product> byCode(String rawCode) {
        String key = norm(rawCode);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        for (Product product : PRODUCTS) {
            if (key.equals(norm(product.code()))) {
                return Optional.of(product);
            }
        }
        return Optional.empty();
    }

    /**
     * 名称归一候选枚举：规范名/代码精确 → 别名精确 → 包含匹配（可多候选）。
     *
     * <p>与原实现的区别：包含匹配返回全部候选而不是按长度挑一只，调用方据此给
     * {@link PurchaseStatus#NEED_CHOICE} 的选择，避免静默挑一。</p>
     */
    static List<Product> findCandidates(String raw) {
        String key = norm(raw);
        if (key.isEmpty()) {
            return List.of();
        }
        for (Product product : PRODUCTS) {
            if (key.equals(norm(product.name())) || key.equals(norm(product.code()))) {
                return List.of(product);
            }
        }
        String aliasCode = ALIASES.get(key);
        if (aliasCode != null) {
            return byCode(aliasCode).map(List::of).orElse(List.of());
        }
        var matches = new LinkedHashMap<String, Product>();
        for (Product product : PRODUCTS) {
            String name = norm(product.name());
            if (!name.isEmpty() && (key.contains(name) || name.contains(key))) {
                matches.putIfAbsent(product.code(), product);
            }
        }
        for (Map.Entry<String, String> alias : ALIASES.entrySet()) {
            String aliasKey = norm(alias.getKey());
            if (!aliasKey.isEmpty() && (key.contains(aliasKey) || aliasKey.contains(key))) {
                byCode(alias.getValue()).ifPresent(product -> matches.putIfAbsent(product.code(), product));
            }
        }
        return List.copyOf(matches.values());
    }

    /** 唯一命中才返回；多候选/零候选返回空，调用方不得静默挑一。 */
    static Optional<Product> find(String raw) {
        var candidates = findCandidates(raw);
        return candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }

    static String norm(String raw) {
        return raw == null ? "" : raw.replace("\u3000", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
