package com.mobileagent.app.mock;

import com.mobileagent.app.banking.BankingPort;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 模拟银行服务 - 提供转账和账单查询的模拟数据
 */
@Service
public class MockBankingService implements BankingPort {

    /**
     * 模拟执行转账
     */
    public TransferResult executeTransfer(String receiver, BigDecimal amount, String purpose) {
        // 模拟: 随机生成交易流水号
        String txnId = "TXN" + System.currentTimeMillis() % 1000000;
        return new TransferResult(true, receiver, amount, purpose, txnId,
                "转账成功！已向" + receiver + "转账" + amount + "元。"
                + (purpose != null ? "用途：" + purpose + "。" : "")
                + "交易流水号：" + txnId);
    }

    /**
     * 模拟查询账单
     */
    public BillQueryResult queryBill(String timePeriod, String expenseType) {
        List<BillItem> items = new ArrayList<>();

        // 根据时间范围和类型生成模拟账单
        LocalDate today = LocalDate.now();
        String period = timePeriod != null ? timePeriod : "近一个月";

        if (expenseType == null || expenseType.isEmpty()) {
            // 未指定类型 → 默认返回支出
            items.add(new BillItem("餐饮", new BigDecimal("356.50"), today.minusDays(1)));
            items.add(new BillItem("交通", new BigDecimal("128.00"), today.minusDays(2)));
            items.add(new BillItem("购物", new BigDecimal("899.00"), today.minusDays(3)));
            items.add(new BillItem("水电费", new BigDecimal("245.30"), today.minusDays(5)));
        } else {
            // 按收支类型筛选
            switch (expenseType) {
                case "支出":
                case "开销":
                    items.add(new BillItem("餐饮", new BigDecimal("356.50"), today.minusDays(1)));
                    items.add(new BillItem("交通", new BigDecimal("128.00"), today.minusDays(2)));
                    items.add(new BillItem("购物", new BigDecimal("899.00"), today.minusDays(3)));
                    items.add(new BillItem("水电费", new BigDecimal("245.30"), today.minusDays(5)));
                    break;
                case "收入":
                    items.add(new BillItem("工资收入", new BigDecimal("15000.00"), today.minusDays(10)));
                    items.add(new BillItem("理财收益", new BigDecimal("86.50"), today.minusDays(15)));
                    break;
                case "收支":
                    items.add(new BillItem("餐饮", new BigDecimal("356.50"), today.minusDays(1)));
                    items.add(new BillItem("交通", new BigDecimal("128.00"), today.minusDays(2)));
                    items.add(new BillItem("购物", new BigDecimal("899.00"), today.minusDays(3)));
                    items.add(new BillItem("水电费", new BigDecimal("245.30"), today.minusDays(5)));
                    items.add(new BillItem("工资收入", new BigDecimal("15000.00"), today.minusDays(10)));
                    items.add(new BillItem("理财收益", new BigDecimal("86.50"), today.minusDays(15)));
                    break;
                default:
                    items.add(new BillItem(expenseType, new BigDecimal("200.00"), today.minusDays(1)));
                    break;
            }
        }

        BigDecimal total = items.stream()
                .map(BillItem::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        StringBuilder sb = new StringBuilder();
        sb.append(period).append("的账单明细(").append(expenseType != null ? expenseType : "支出").append(")：\n");
        for (BillItem item : items) {
            sb.append("- ").append(item.type()).append(": ")
              .append(item.amount()).append("元 (")
              .append(item.date().format(DateTimeFormatter.ofPattern("MM月dd日")))
              .append(")\n");
        }
        sb.append("合计: ").append(total).append("元");

        return new BillQueryResult(true, period, expenseType, items, total, sb.toString());
    }

    // --- 内部数据类 ---

    /**
     * 模拟理财筛选
     */
    public WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea) {
        return wealthFilter(riskLevel, productType, focusArea, null, null);
    }

    @Override
    public WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea,
                                          java.util.function.Consumer<WealthFilterFacts> observation) {
        return wealthFilter(riskLevel, productType, focusArea, null, observation);
    }

    @Override
    public WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea, String locale) {
        return wealthFilter(riskLevel, productType, focusArea, locale, null);
    }

    @Override
    public WealthFilterResult wealthFilter(String riskLevel, String productType, String focusArea, String locale,
                                            java.util.function.Consumer<WealthFilterFacts> observation) {
        boolean localizedRequest = locale != null;
        String normalizedRisk = normalizeRiskLevel(riskLevel);
        String normalizedType = localizedRequest
                ? com.mobileagent.app.i18n.EnumNormalizer.productType(productType)
                : productType == null || productType.isEmpty() ? "全部" : productType;
        String normalizedArea = localizedRequest
                ? com.mobileagent.app.i18n.EnumNormalizer.focus(focusArea)
                : focusArea == null || focusArea.isEmpty() ? "全部" : focusArea;
        StringBuilder sb = new StringBuilder();
        sb.append("根据您的风险偏好（").append(normalizedRisk).append("）");
        if (!"全部".equals(normalizedType)) {
            sb.append("、产品类型（").append(normalizedType).append("）");
        }
        if (!"全部".equals(normalizedArea)) {
            sb.append("、投资方向（").append(normalizedArea).append("）");
        }
        sb.append("，为您推荐以下产品：\n");

        // 按产品类型×投资方向双层筛选
        switch (normalizedRisk) {
            case "激进" -> {
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技主题理财进取版: 年化收益5.5%, 高风险, 科技赛道, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源主题理财: 年化收益5.8%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 优选理财进取版: 年化收益5.5%, 高风险, 锁定6个月\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技成长基金: 年化收益6.8%, 高风险, 科技赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源进取基金: 年化收益6.2%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "石油")) sb.append("- 能源精选基金: 年化收益5.9%, 高风险, 石油石化, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技龙头组合: 年化收益8.5%, 高风险, 科技赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源龙头股: 年化收益7.8%, 高风险, 新能源赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 激进成长股组合: 年化收益8.0%, 高风险, 灵活交易\n");
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 投连险进取版: 年化收益5.0%, 高风险, 锁定3年\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 黄金ETF联接: 年化收益8.2%(浮动), 高风险, 灵活申赎\n");
            }
            case "保守" -> {
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技蓝筹稳健债: 年化收益3.0%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健理财: 年化收益2.9%, 低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健债基: 年化收益3.2%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 稳利宝货币基金: 年化收益2.3%, 极低风险, 灵活申赎\n");
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 高股息蓝筹股: 年化股息4.5%, 低风险, 长期持有\n");
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 年金险稳健版: 年化收益3.0%, 低风险, 锁定5年\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 积存金: 年化收益3.5%(浮动), 低风险, 灵活申赎\n");
            }
            default -> { // 稳健
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健混合理财: 年化收益4.2%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健理财: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健混合基金: 年化收益4.5%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健债基: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) {
                        sb.append(localizedRequest
                                ? "- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n"
                                : "- 沪深300指数基金: 年化收益4.5%, 中风险, 灵活申赎\n");
                    }
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "全部")) {
                        sb.append(localizedRequest
                                ? "- 高股息蓝筹股: 年化股息4.5%, 低风险, 长期持有\n"
                                : "- 红利低波组合: 年化收益5.0%, 中风险, 灵活交易\n");
                    }
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 增额终身寿险: 年化收益3.2%, 低风险, 长期持有\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 黄金积存计划: 年化收益4.0%(浮动), 中低风险, 定投\n");
            }
        }
        if ("全部".equals(normalizedType)
                && (!localizedRequest || "全部".equals(normalizedArea) || sb.indexOf("\n- ") < 0)) {
            appendGeneralAlternatives(sb, normalizedRisk);
        }
        // Localized customer workflows share the catalog risk ceiling in either language.
        // Direct tooling retains the original fixture result and product count.
        if (localizedRequest) {
            sb = new StringBuilder(enforceRiskCeiling(sb.toString(), normalizedRisk));
        }

        sb.append("\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。");

        String message = sb.toString();
        if (observation != null) {
            int productCount = Math.toIntExact(message.lines().filter(line -> line.startsWith("- ")).count());
            observation.accept(new WealthFilterFacts(normalizedRisk, productCount));
        }
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) {
            message = com.mobileagent.app.i18n.RecommendationProjector.project(
                    message, normalizedRisk, normalizedType, normalizedArea);
        } else if (localizedRequest) {
            // 中文同样输出目录产品代码：身份合同与摘要引用都要能拿到本轮真实 code。
            message = com.mobileagent.app.i18n.RecommendationProjector.withProductCodes(message);
        }
        return new WealthFilterResult(true, normalizedRisk, normalizedType, normalizedArea, message);
    }

    /** 指定主题时，未选产品类型也要进入理财、基金、股票里的主题分支。 */
    private boolean typeBranch(String userType, String branch, String focus, boolean localizedRequest) {
        if (!localizedRequest) {
            return matchesArea(userType, branch);
        }
        if (branch.equals(userType)) {
            return true;
        }
        return "全部".equals(userType)
                && focus != null
                && !"全部".equals(focus)
                && ("理财".equals(branch) || "基金".equals(branch) || "股票".equals(branch));
    }

    /** 风险偏好 → 推荐侧允许的最高风险等级（R1–R5）。 */
    private static int riskCeiling(String risk) {
        if ("保守".equals(risk)) return 1;
        if ("激进".equals(risk)) return 5;
        return 2; // 稳健
    }

    /** 目录里的风险等级（R1–R5）→ 可比较的序号；目录未登记的产品返回 0，不臆断风险。 */
    private static int riskRank(String riskLevel) {
        if (riskLevel == null || riskLevel.length() < 2) return 0;
        char c = riskLevel.charAt(1);
        return c >= '1' && c <= '5' ? c - '0' : 0;
    }

    /**
     * 按风险上限过滤推荐行。风险等级取自 {@link ProductCatalog}（单一事实源），
     * 而不是本类的展示文案，避免文案标签与目录数据不一致时把高风险产品放进低风险档。
     */
    private String enforceRiskCeiling(String text, String risk) {
        int ceiling = riskCeiling(risk);
        if (ceiling >= 5) return text;
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.startsWith("- ")) {
                String name = line.substring(2).split(":")[0].trim();
                int rank = ProductCatalog.find(name).map(p -> riskRank(p.riskLevel())).orElse(0);
                if (rank > ceiling) continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /** 没有指定主题，或该主题在目录里没有对应产品时，保留原来的通用款。 */
    private void appendGeneralAlternatives(StringBuilder sb, String risk) {
        switch (risk) {
            case "激进" -> {
                sb.append("- 天天利进取版: 年化收益4.2%, 中高风险, 灵活申赎\n");
                sb.append("- 汇添富精选混合: 年化收益5.8%, 高风险, 锁定6个月\n");
                sb.append("- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
            }
            case "保守" -> {
                sb.append("- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                sb.append("- 稳利宝保本版: 年化收益3.0%, 低风险, 灵活申赎\n");
                sb.append("- 国债逆回购: 年化收益2.5%, 极低风险, 隔夜\n");
            }
            default -> {
                sb.append("- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                sb.append("- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n");
                sb.append("- 优选理财组合A: 年化收益4.0%, 中风险, 锁定6个月\n");
            }
        }
    }

    private boolean matchesArea(String normalizedArea, String target) {
        // 用户选了"全部"→ 只匹配"全部"分支
        // 用户选了具体领域→ 匹配该领域 + "全部"分支中的通用推荐
        if ("全部".equals(normalizedArea)) {
            return "全部".equals(target);
        }
        return normalizedArea.equals(target);
    }

    /**
     * 模拟理财产品解读
     *
     * <p>解析顺序：
     * <ol>
     *   <li>走 {@link ProductCatalog#find(String)} 归一化 —— 于是 {@code 稳利宝稳健版}、
     *       {@code 汇添富稳健债券}、{@code 优选理财组合A} 等 {@link #wealthFilter} 推荐出去的名字
     *       也能拿到真实属性，而不再是一律落到通用模板。</li>
     *   <li>目录未命中时退回通用模板（不猜测、不编造）。</li>
     * </ol>
     *
     * <p>注：本方法只是 LLM 流式失败时的降级路径。正常路径由
     * {@code WealthInterpretGraphConfig.executeWealthInterpretNode} 走 LLM。
     */
    public WealthInterpretResult wealthInterpret(String productName) {
        return wealthInterpret(productName, com.mobileagent.app.i18n.AppLocale.ZH);
    }

    public WealthInterpretResult wealthInterpret(String productName, String locale) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) {
            return englishInterpret(productName);
        }
        return chineseInterpret(productName);
    }

    private WealthInterpretResult englishInterpret(String productName) {
        ProductCatalog.Product product = ProductCatalog.find(productName).orElse(null);
        if (product == null) {
            String message = "No catalog product matched the requested name. The original text is kept: \""
                    + (productName == null ? "" : productName) + "\".";
            return new WealthInterpretResult(false, productName, message);
        }
        com.mobileagent.app.i18n.ProductView view =
                com.mobileagent.app.i18n.ProductView.of(product, com.mobileagent.app.i18n.AppLocale.EN);
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(view.name()).append(" product details]\n");
        sb.append("- Code: ").append(view.code()).append('\n');
        sb.append("- Type: ").append(view.type()).append(" (").append(view.focus()).append(")\n");
        sb.append("- Risk: ").append(view.riskLevel()).append(" (").append(view.riskLabel()).append(")\n");
        sb.append("- Annualized Return: ").append(view.yieldText()).append('\n');
        sb.append("- Term: ").append(view.term()).append('\n');
        sb.append("- Fee: ").append(view.fee()).append('\n');
        sb.append("- Minimum Investment: ").append(view.minInvest())
                .append(" (demo symbol, not the order currency)\n");
        sb.append("- Assets: ").append(view.assets()).append('\n');
        sb.append("- NAV per Unit: ").append(com.mobileagent.app.i18n.DisplayPhrases.unitPrice(view.unitPrice(), com.mobileagent.app.i18n.AppLocale.EN));
        return new WealthInterpretResult(true, view.name(), sb.toString(),
                "WEALTH_INTERPRET: code=" + view.code());
    }

    private WealthInterpretResult chineseInterpret(String productName) {
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(productName).append(" 产品解读】\n");

        ProductCatalog.Product product = ProductCatalog.find(productName).orElse(null);
        if (product != null) {
            sb.append("- 产品代码: ").append(product.code()).append("\n");
            sb.append("- 产品类型: ").append(product.type()).append("（").append(product.focus()).append("方向）\n");
            sb.append("- 风险等级: ").append(product.riskLevel()).append("(").append(product.riskLabel()).append(")\n");
            sb.append("- 年化收益率: ").append(product.yieldText()).append("\n");
            sb.append("- 投资期限: ").append(product.term()).append("\n");
            sb.append("- 起购金额: ").append(product.minInvest()).append("\n");
            sb.append("- 申购费率: ").append(product.fee()).append("\n");
            sb.append("- 底层资产: ").append(product.assets()).append("\n");
            sb.append("- 适合人群: ").append(suitableInvestor(product));
        } else {
            sb.append("- 产品类型: 综合理财\n");
            sb.append("- 风险等级: R2(中低风险)\n");
            sb.append("- 年化收益率: 3.0%~4.5%\n");
            sb.append("- 投资期限: 灵活申赎\n");
            sb.append("- 起购金额: 1万元\n");
            sb.append("- 底层资产: 债券、货币市场工具\n");
            sb.append("- 如需了解具体产品详情,请提供准确的产品名称\n");
        }

        sb.append("\n温馨提示: 以上信息仅供参考,具体以产品说明书为准。");

        return new WealthInterpretResult(true, productName, sb.toString());
    }

    /** 按风险等级与期限生成"适合人群"描述，避免为每个产品手写一句。 */
    private String suitableInvestor(ProductCatalog.Product p) {
        String appetite = switch (p.riskLevel()) {
            case "R1" -> "追求本金安全、流动性好的保守型投资者";
            case "R2" -> "追求稳健收益、能承受极小波动的投资者";
            case "R3" -> "能承受一定净值波动、追求中等收益的投资者";
            case "R4" -> "风险承受能力较强、追求较高收益的投资者";
            default -> "风险承受能力强、追求高收益的进取型投资者";
        };
        if (p.term() != null && p.term().contains("灵活")) {
            return appetite + "，且对资金灵活性要求较高";
        }
        if (p.term() != null && p.term().contains("锁定")) {
            return appetite + "，可接受" + p.term().replace("锁定", "") + "的资金占用";
        }
        return appetite;
    }

    /**
     * 模拟理财产品购买
     */
    public WealthPurchaseResult wealthPurchase(String productName, BigDecimal shareCount) {
        String orderId = "WP" + System.currentTimeMillis() % 1000000;
        BigDecimal unitPrice = getUnitPrice(productName);
        BigDecimal totalAmount = unitPrice.multiply(shareCount);

        String message = "购买成功！已购买" + productName + " " + shareCount + "份，"
                + "单价" + unitPrice + "元/份，"
                + "总金额" + totalAmount + "元。"
                + "订单号：" + orderId;

        return new WealthPurchaseResult(true, productName, shareCount, unitPrice, totalAmount, orderId, message);
    }

    /**
     * 申购单价（元/份）。
     *
     * <p>修复前这里是对 4 个名字做 {@code switch} 精确匹配，导致 {@link #wealthFilter}
     * 推荐出去的 {@code 汇添富稳健债券} 这类名字全部落 {@code default}，单价被静默兜底成 1.0000。
     * 现在统一走 {@link ProductCatalog#unitPriceOf(String)}，未识别产品仍按 1.0000 兜底（行为不变）。
     */
    private BigDecimal getUnitPrice(String productName) {
        return new BigDecimal(ProductCatalog.unitPriceOf(productName));
    }

    private String normalizeRiskLevel(String riskLevel) {
        if (riskLevel == null) return "稳健";
        String lower = riskLevel.toLowerCase();
        if (lower.contains("激进") || lower.contains("高风险") || lower.contains("进取")
                || lower.contains("aggressive") || lower.contains("high risk") || lower.contains("high-risk")) {
            return "激进";
        }
        if (lower.contains("保守") || lower.contains("低风险")
                || lower.contains("conservative") || lower.contains("low risk") || lower.contains("low-risk")) {
            return "保守";
        }
        if (lower.contains("稳健") || lower.contains("balanced") || lower.contains("moderate") || lower.contains("steady")) {
            return "稳健";
        }
        return "稳健";
    }

    /**
     * 模拟账户余额查询 — 包含各品类持仓 + 近3个月应收情况
     */
    public AccountBalanceResult accountBalanceQuery() {
        return accountBalanceQuery(com.mobileagent.app.i18n.AppLocale.ZH);
    }

    public AccountBalanceResult accountBalanceQuery(String locale) {
        AccountBalanceResult zh = chineseAccountBalance();
        if (!com.mobileagent.app.i18n.AppLocale.isEnglish(locale)) {
            return zh;
        }
        String message = """
                Account overview:

                [Balances]
                - Total assets: CNY %s
                - Available balance: CNY %s
                - Frozen or invested amount: CNY %s

                [Holdings]
                - Stock value: CNY %s
                - Wealth products: CNY %s
                - Funds: CNY %s
                - Insurance: CNY %s

                The currency of these balances remains CNY. A product-card dollar sign is only a demo symbol.
                """.formatted(
                zh.totalBalance(), zh.availableBalance(), zh.frozenAmount(),
                zh.stockValue(), zh.wealthProductValue(), zh.fundValue(), zh.insuranceValue());
        return new AccountBalanceResult(true, zh.totalBalance(), zh.availableBalance(), zh.frozenAmount(),
                zh.stockValue(), zh.wealthProductValue(), zh.fundValue(), zh.insuranceValue(),
                zh.threeMonthIncome(), zh.threeMonthExpense(), message, zh.summary());
    }

    private AccountBalanceResult chineseAccountBalance() {
        BigDecimal totalBalance = new BigDecimal("328650.00");
        BigDecimal availableBalance = new BigDecimal("78650.00");
        BigDecimal frozenAmount = new BigDecimal("250000.00"); // in wealth products
        // 各品类持仓
        BigDecimal stockValue = new BigDecimal("85000.00");
        BigDecimal wealthProductValue = new BigDecimal("120000.00");
        BigDecimal fundValue = new BigDecimal("35000.00");
        BigDecimal insuranceValue = new BigDecimal("10000.00");
        // 近3个月应收（收入）
        BigDecimal month1Income = new BigDecimal("15000.00");
        BigDecimal month2Income = new BigDecimal("15000.00");
        BigDecimal month3Income = new BigDecimal("15200.00");
        BigDecimal month1Expense = new BigDecimal("8560.00");
        BigDecimal month2Expense = new BigDecimal("9230.00");
        BigDecimal month3Expense = new BigDecimal("7890.00");

        LocalDate today = LocalDate.now();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy年MM月");

        StringBuilder sb = new StringBuilder();
        sb.append("您的账户综合信息：\n\n");
        sb.append("【账户余额】\n");
        sb.append("- 总资产：").append(totalBalance).append("元\n");
        sb.append("- 可用余额：").append(availableBalance).append("元\n");
        sb.append("- 冻结/持仓金额：").append(frozenAmount).append("元\n\n");

        sb.append("【持仓明细】\n");
        sb.append("- 股票市值：").append(stockValue).append("元（持仓：科技成长500股、新能源300股）\n");
        sb.append("- 理财产品：").append(wealthProductValue).append("元（稳利宝5万、汇添富7万）\n");
        sb.append("- 基金：").append(fundValue).append("元（沪深300指数基金2万、消费主题基金1.5万）\n");
        sb.append("- 保险：").append(insuranceValue).append("元（年金险现金价值）\n\n");

        sb.append("【近3个月应收情况】\n");
        BigDecimal m3Net = month3Income.subtract(month3Expense);
        BigDecimal m2Net = month2Income.subtract(month2Expense);
        BigDecimal m1Net = month1Income.subtract(month1Expense);
        sb.append("- ").append(today.minusMonths(3).format(fmt)).append("：收入 ").append(month3Income).append("元（工资15,000+理财收益200），支出 ").append(month3Expense).append("元，净收入 ").append(m3Net).append("元\n");
        sb.append("- ").append(today.minusMonths(2).format(fmt)).append("：收入 ").append(month2Income).append("元（工资15,000），支出 ").append(month2Expense).append("元，净收入 ").append(m2Net).append("元\n");
        sb.append("- ").append(today.minusMonths(1).format(fmt)).append("：收入 ").append(month1Income).append("元（工资15,000+奖金200），支出 ").append(month1Expense).append("元，净收入 ").append(m1Net).append("元\n");
        BigDecimal totalIncome = month1Income.add(month2Income).add(month3Income);
        BigDecimal totalExpense = month1Expense.add(month2Expense).add(month3Expense);
        sb.append("- 3个月合计：收入 ").append(totalIncome).append("元，支出 ").append(totalExpense).append("元，净收入 ").append(totalIncome.subtract(totalExpense)).append("元\n");
        sb.append("- 月均收入：").append(totalIncome.divide(new BigDecimal("3"), 2, java.math.RoundingMode.HALF_UP)).append("元\n");
        sb.append("- 月均支出：").append(totalExpense.divide(new BigDecimal("3"), 2, java.math.RoundingMode.HALF_UP)).append("元\n");
        sb.append("- 储蓄率：").append(totalIncome.subtract(totalExpense).multiply(new BigDecimal("100")).divide(totalIncome, 1, java.math.RoundingMode.HALF_UP)).append("%");

        String summary = "ACCOUNT_BALANCE: total=" + totalBalance + ", available=" + availableBalance
            + ", frozen=" + frozenAmount + ", stock=" + stockValue + ", wealth=" + wealthProductValue
            + ", fund=" + fundValue + ", insurance=" + insuranceValue
            + ", 3mIncome=" + totalIncome + ", 3mExpense=" + totalExpense;

        return new AccountBalanceResult(true, totalBalance, availableBalance, frozenAmount,
            stockValue, wealthProductValue, fundValue, insuranceValue,
            totalIncome, totalExpense, sb.toString(), summary);
    }

    /**
     * 模拟风险评估问卷
     */
    public RiskAssessmentResult riskAssessment(String ageRange, String incomeStability,
                                                String investmentExperience, String lossTolerance) {
        // Simple scoring: calculate risk level based on answers
        int score = 0;
        // Age: younger = higher risk tolerance
        if (ageRange != null) {
            if (ageRange.contains("30") || ageRange.contains("<")) score += 3;
            else if (ageRange.contains("45")) score += 2;
            else score += 1;
        }
        // Income stability
        if (incomeStability != null) {
            if (incomeStability.contains("稳定") || incomeStability.contains("高")) score += 2;
            else score += 1;
        }
        // Investment experience
        if (investmentExperience != null) {
            if (investmentExperience.contains("3年") || investmentExperience.contains("丰富")) score += 3;
            else if (investmentExperience.contains("1年") || investmentExperience.contains("一般")) score += 2;
            else score += 1;
        }
        // Loss tolerance
        if (lossTolerance != null) {
            if (lossTolerance.contains("20") || lossTolerance.contains("高") || lossTolerance.contains("大")) score += 3;
            else if (lossTolerance.contains("10") || lossTolerance.contains("中")) score += 2;
            else score += 1;
        }

        String riskLevel;
        if (score >= 10) riskLevel = "激进";
        else if (score >= 7) riskLevel = "稳健";
        else riskLevel = "保守";

        String message = "根据您的风险评估问卷结果：\n" +
            "- 年龄段：" + (ageRange != null ? ageRange : "未提供") + "\n" +
            "- 收入稳定性：" + (incomeStability != null ? incomeStability : "未提供") + "\n" +
            "- 投资经验：" + (investmentExperience != null ? investmentExperience : "未提供") + "\n" +
            "- 亏损承受力：" + (lossTolerance != null ? lossTolerance : "未提供") + "\n\n" +
            "综合评分：" + score + "分\n" +
            "风险等级：" + riskLevel + "\n\n" +
            "建议：适合配置" + riskLevel + "型投资组合。";

        return new RiskAssessmentResult(true, riskLevel, score, ageRange, incomeStability,
                                         investmentExperience, lossTolerance, message);
    }

    /**
     * 模拟产品对比
     */
    public PortfolioCompareResult portfolioCompare(String product1, String product2) {
        String locale = com.mobileagent.app.i18n.TurnContext.locale();
        Optional<ProductInfo> p1 = productInfoOf(product1);
        Optional<ProductInfo> p2 = productInfoOf(product2);
        // 未识别产品不得参与对比：此前用默认 R2 / 3.5% / 起投 1 万兜底并返回成功，
        // 等于把虚构事实当成对比结论。现在改为“缺参澄清或未识别提示”，不生成任何对比表。
        if (p1.isEmpty() || p2.isEmpty()) {
            String unknown = p1.isEmpty() ? product1 : product2;
            String message = com.mobileagent.app.i18n.Messages.get(
                    "compare.productNotFound", locale,
                    unknown == null || unknown.isBlank() ? "—" : unknown);
            return new PortfolioCompareResult(false, product1, product2, message);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("产品对比：").append(product1).append(" vs ").append(product2).append("\n\n");
        sb.append("| 维度 | ").append(product1).append(" | ").append(product2).append(" |\n");
        sb.append("|------|------|------|\n");

        ProductInfo i1 = p1.get();
        ProductInfo i2 = p2.get();
        sb.append("| 风险等级 | ").append(i1.riskLevel()).append(" | ").append(i2.riskLevel()).append(" |\n");
        sb.append("| 年化收益 | ").append(i1.yield()).append(" | ").append(i2.yield()).append(" |\n");
        sb.append("| 投资期限 | ").append(i1.term()).append(" | ").append(i2.term()).append(" |\n");
        sb.append("| 手续费 | ").append(i1.fee()).append(" | ").append(i2.fee()).append(" |\n");
        sb.append("| 起投金额 | ").append(i1.minInvest()).append(" | ").append(i2.minInvest()).append(" |\n");
        sb.append("| 底层资产 | ").append(i1.assets()).append(" | ").append(i2.assets()).append(" |\n");

        // Add conclusion
        sb.append("\n对比结论：");
        if (!i1.riskLevel().equals(i2.riskLevel())) {
            sb.append(product1).append("风险").append(i1.riskLevel()).append("，").append(product2).append("风险").append(i2.riskLevel()).append("；");
        }
        sb.append("请根据您的风险偏好选择。");

        return new PortfolioCompareResult(true, product1, product2, sb.toString());
    }

    private record ProductInfo(String riskLevel, String yield, String term, String fee, String minInvest, String assets) {}

    /**
     * 取产品对比用的属性快照；目录未命中返回 {@link Optional#empty()} —— 不提供任何默认事实。
     *
     * <p>修复前用的是 8 条硬编码 map，而 {@link #wealthFilter} 推荐列表里的
     * {@code 沪深300指数基金}、{@code 科技稳健债基} 等都不在其中，对比结果会静默退化成
     * "两个产品一模一样"；后来改成目录兜底默认值，又会把未知产品伪装成 R2/3.5%。
     * 现在统一走 {@link ProductCatalog}：命中才有事实，未命中由调用方澄清。
     */
    private Optional<ProductInfo> productInfoOf(String raw) {
        return ProductCatalog.find(raw)
                .map(p -> new ProductInfo(p.riskLevel(), p.yieldText(), p.term(),
                        p.fee(), p.minInvest(), p.assets()));
    }

    public record TransferResult(boolean success, String receiver, BigDecimal amount,
                                  String purpose, String txnId, String message, String summary) {
        public TransferResult(boolean success, String receiver, BigDecimal amount,
                              String purpose, String txnId, String message) {
            this(success, receiver, amount, purpose, txnId, message,
                 "TRANSFER_OK: receiver=" + receiver + ", amount=" + amount
                 + (purpose != null ? ", purpose=" + purpose : "")
                 + ", txnId=" + txnId);
        }
    }

    public record BillQueryResult(boolean success, String timePeriod, String expenseType,
                                   List<BillItem> items, BigDecimal total, String message, String summary) {
        public BillQueryResult(boolean success, String timePeriod, String expenseType,
                               List<BillItem> items, BigDecimal total, String message) {
            this(success, timePeriod, expenseType, items, total, message,
                 "BILL_QUERY: period=" + timePeriod
                 + ", type=" + (expenseType != null ? expenseType : "支出")
                 + ", itemCount=" + items.size()
                 + ", total=" + total);
        }
    }

    public record BillItem(String type, BigDecimal amount, LocalDate date) {}

    public record WealthFilterResult(boolean success, String riskLevel, String productType, String focusArea, String message, String summary) {
        public WealthFilterResult(boolean success, String riskLevel, String productType, String focusArea, String message) {
            this(success, riskLevel, productType, focusArea, message,
                 "WEALTH_FILTER: riskLevel=" + riskLevel + ", productType=" + productType + ", focusArea=" + focusArea);
        }
    }

    public record WealthInterpretResult(boolean success, String productName, String message, String summary) {
        public WealthInterpretResult(boolean success, String productName, String message) {
            this(success, productName, message,
                 "WEALTH_INTERPRET: product=" + productName);
        }
    }

    public record WealthPurchaseResult(boolean success, String productName, BigDecimal shareCount,
                                        BigDecimal unitPrice, BigDecimal totalAmount,
                                        String orderId, String message, String summary) {
        public WealthPurchaseResult(boolean success, String productName, BigDecimal shareCount,
                                    BigDecimal unitPrice, BigDecimal totalAmount,
                                    String orderId, String message) {
            this(success, productName, shareCount, unitPrice, totalAmount, orderId, message,
                 "WEALTH_PURCHASE: product=" + productName
                 + ", shares=" + shareCount
                 + ", unitPrice=" + unitPrice
                 + ", totalAmount=" + totalAmount
                 + ", orderId=" + orderId);
        }
    }

    public record AccountBalanceResult(boolean success, BigDecimal totalBalance, BigDecimal availableBalance,
                                        BigDecimal frozenAmount,
                                        BigDecimal stockValue, BigDecimal wealthProductValue,
                                        BigDecimal fundValue, BigDecimal insuranceValue,
                                        BigDecimal threeMonthIncome, BigDecimal threeMonthExpense,
                                        String message, String summary) {
        public AccountBalanceResult(boolean success, BigDecimal totalBalance, BigDecimal availableBalance,
                                    BigDecimal frozenAmount, String message) {
            this(success, totalBalance, availableBalance, frozenAmount,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, message,
                "ACCOUNT_BALANCE: total=" + totalBalance + ", available=" + availableBalance + ", frozen=" + frozenAmount);
        }
    }

    public record RiskAssessmentResult(boolean success, String riskLevel, int score,
                                        String ageRange, String incomeStability,
                                        String investmentExperience, String lossTolerance,
                                        String message, String summary) {
        public RiskAssessmentResult(boolean success, String riskLevel, int score,
                                    String ageRange, String incomeStability,
                                    String investmentExperience, String lossTolerance, String message) {
            this(success, riskLevel, score, ageRange, incomeStability, investmentExperience, lossTolerance, message,
                 "RISK_ASSESSMENT: level=" + riskLevel + ", score=" + score
                 + ", ageRange=" + ageRange + ", incomeStability=" + incomeStability
                 + ", experience=" + investmentExperience + ", lossTolerance=" + lossTolerance);
        }
    }

    public record PortfolioCompareResult(boolean success, String product1, String product2,
                                          String message, String summary) {
        public PortfolioCompareResult(boolean success, String product1, String product2, String message) {
            this(success, product1, product2, message,
                 "PORTFOLIO_COMPARE: product1=" + product1 + ", product2=" + product2);
        }
    }
}
