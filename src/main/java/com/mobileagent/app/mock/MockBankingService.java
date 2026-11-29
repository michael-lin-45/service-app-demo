package com.mobileagent.app.mock;

import com.mobileagent.app.banking.BankingPort;
import org.springframework.beans.factory.annotation.Value;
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

    @Value("${banking.customer.customer-id:沈砚}")
    private String demoCustomerId = "沈砚";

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
        String normalizedRisk = normalizeRiskLevel(riskLevel);
        String normalizedType = (productType == null || productType.isEmpty()) ? "全部" : productType;
        String normalizedArea = (focusArea == null || focusArea.isEmpty()) ? "全部" : focusArea;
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
                if (matchesArea(normalizedType, "理财")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技主题理财进取版: 年化收益5.5%, 高风险, 科技赛道, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源主题理财: 年化收益5.8%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 优选理财进取版: 年化收益5.5%, 高风险, 锁定6个月\n");
                }
                if (matchesArea(normalizedType, "基金")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技成长基金: 年化收益6.8%, 高风险, 科技赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源进取基金: 年化收益6.2%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "石油")) sb.append("- 能源精选基金: 年化收益5.9%, 高风险, 石油石化, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
                }
                if (matchesArea(normalizedType, "股票")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技龙头组合: 年化收益8.5%, 高风险, 科技赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源龙头股: 年化收益7.8%, 高风险, 新能源赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 激进成长股组合: 年化收益8.0%, 高风险, 灵活交易\n");
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 投连险进取版: 年化收益5.0%, 高风险, 锁定3年\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 黄金ETF联接: 年化收益8.2%(浮动), 高风险, 灵活申赎\n");
                if (matchesArea(normalizedType, "全部")) {
                    sb.append("- 天天利进取版: 年化收益4.2%, 中高风险, 灵活申赎\n");
                    sb.append("- 汇添富精选混合: 年化收益5.8%, 高风险, 锁定6个月\n");
                    sb.append("- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
                }
            }
            case "保守" -> {
                if (matchesArea(normalizedType, "理财")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技蓝筹稳健债: 年化收益3.0%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健理财: 年化收益2.9%, 低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                }
                if (matchesArea(normalizedType, "基金")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健债基: 年化收益3.2%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 稳利宝货币基金: 年化收益2.3%, 极低风险, 灵活申赎\n");
                }
                if (matchesArea(normalizedType, "股票")) {
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 高股息蓝筹股: 年化股息4.5%, 低风险, 长期持有\n");
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 年金险稳健版: 年化收益3.0%, 低风险, 锁定5年\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 积存金: 年化收益3.5%(浮动), 低风险, 灵活申赎\n");
                if (matchesArea(normalizedType, "全部")) {
                    sb.append("- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                    sb.append("- 稳利宝保本版: 年化收益3.0%, 低风险, 灵活申赎\n");
                    sb.append("- 国债逆回购: 年化收益2.5%, 极低风险, 隔夜\n");
                }
            }
            default -> { // 稳健
                if (matchesArea(normalizedType, "理财")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健混合理财: 年化收益4.2%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健理财: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                }
                if (matchesArea(normalizedType, "基金")) {
                    if (matchesArea(normalizedArea, "科技")) sb.append("- 科技稳健混合基金: 年化收益4.5%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) sb.append("- 新能源稳健债基: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 沪深300指数基金: 年化收益4.5%, 中风险, 灵活申赎\n");
                }
                if (matchesArea(normalizedType, "股票")) {
                    if (matchesArea(normalizedArea, "全部")) sb.append("- 红利低波组合: 年化收益5.0%, 中风险, 灵活交易\n");
                }
                if (matchesArea(normalizedType, "保险")) sb.append("- 增额终身寿险: 年化收益3.2%, 低风险, 长期持有\n");
                if (matchesArea(normalizedType, "黄金")) sb.append("- 黄金积存计划: 年化收益4.0%(浮动), 中低风险, 定投\n");
                if (matchesArea(normalizedType, "全部")) {
                    sb.append("- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                    sb.append("- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n");
                    sb.append("- 优选理财组合A: 年化收益4.0%, 中风险, 锁定6个月\n");
                }
            }
        }

        sb.append("\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。");

        return new WealthFilterResult(true, normalizedRisk, normalizedType, normalizedArea, sb.toString());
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
        if (lower.contains("激进") || lower.contains("高风险") || lower.contains("进取")) return "激进";
        if (lower.contains("保守") || lower.contains("低风险")) return "保守";
        return "稳健";
    }

    /** 仅返回账户源实际记录的可用余额。 */
    public AccountBalanceResult accountBalanceQuery() {
        AccountTruthProvider.AccountFacts facts = AccountTruthProvider.current(demoCustomerId);
        if (facts == null) {
            return new AccountBalanceResult(false, null, null, null, null, null, null, null,
                    null, null, "暂无法查询账户余额，请稍后重试。", "ACCOUNT_BALANCE: SOURCE_UNAVAILABLE");
        }
        String unit = "CNY".equals(facts.currency()) ? "元" : " " + facts.currency();
        String amount = facts.availableBalance().toPlainString();
        String label = facts.label() == null || facts.label().isBlank() ? "当前账户" : facts.label();
        String message = label + "可用余额：" + amount + unit + "。总资产、冻结金额、持仓及流水暂无数据。";
        Map<String, Object> card = Map.of("kind", "account", "account", Map.of(
                "accountLabel", label, "currency", facts.currency(), "available", amount));
        return new AccountBalanceResult(true, null, facts.availableBalance(), null, null, null, null, null,
                null, null, message, "ACCOUNT_BALANCE: available=" + amount + " " + facts.currency(), List.of(card));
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
        // Mock comparison data for common products
        StringBuilder sb = new StringBuilder();
        sb.append("产品对比：").append(product1).append(" vs ").append(product2).append("\n\n");
        sb.append("| 维度 | ").append(product1).append(" | ").append(product2).append(" |\n");
        sb.append("|------|------|------|\n");
        // Use catalog-resolved data so any product recommended by wealthFilter can be compared
        ProductInfo p1 = productInfoOf(product1);
        ProductInfo p2 = productInfoOf(product2);

        sb.append("| 风险等级 | ").append(p1.riskLevel()).append(" | ").append(p2.riskLevel()).append(" |\n");
        sb.append("| 年化收益 | ").append(p1.yield()).append(" | ").append(p2.yield()).append(" |\n");
        sb.append("| 投资期限 | ").append(p1.term()).append(" | ").append(p2.term()).append(" |\n");
        sb.append("| 手续费 | ").append(p1.fee()).append(" | ").append(p2.fee()).append(" |\n");
        sb.append("| 起投金额 | ").append(p1.minInvest()).append(" | ").append(p2.minInvest()).append(" |\n");
        sb.append("| 底层资产 | ").append(p1.assets()).append(" | ").append(p2.assets()).append(" |\n");

        // Add conclusion
        sb.append("\n对比结论：");
        if (!p1.riskLevel().equals(p2.riskLevel())) {
            sb.append(product1).append("风险").append(p1.riskLevel()).append("，").append(product2).append("风险").append(p2.riskLevel()).append("；");
        }
        sb.append("请根据您的风险偏好选择。");

        return new PortfolioCompareResult(true, product1, product2, sb.toString());
    }

    private record ProductInfo(String riskLevel, String yield, String term, String fee, String minInvest, String assets) {}

    /** 未识别产品的对比兜底值 —— 保持修复前的默认值不变。 */
    private static final ProductInfo UNKNOWN_PRODUCT_INFO =
            new ProductInfo("R2", "3.5%", "灵活", "0", "1万", "债券、货币");

    /**
     * 取产品对比用的属性快照。
     *
     * <p>修复前用的是 8 条硬编码 map，而 {@link #wealthFilter} 推荐列表里的
     * {@code 沪深300指数基金}、{@code 科技稳健债基} 等都不在其中，对比结果会静默退化成
     * "两个产品一模一样"。现在统一走 {@link ProductCatalog}，推荐列表里的产品全部可对比。
     */
    private ProductInfo productInfoOf(String raw) {
        return ProductCatalog.find(raw)
                .map(p -> new ProductInfo(p.riskLevel(), p.yieldText(), p.term(),
                        p.fee(), p.minInvest(), p.assets()))
                .orElse(UNKNOWN_PRODUCT_INFO);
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
                                        String message, String summary, List<Map<String, Object>> cards) {
        public AccountBalanceResult(boolean success, BigDecimal totalBalance, BigDecimal availableBalance,
                                    BigDecimal frozenAmount, BigDecimal stockValue, BigDecimal wealthProductValue,
                                    BigDecimal fundValue, BigDecimal insuranceValue,
                                    BigDecimal threeMonthIncome, BigDecimal threeMonthExpense,
                                    String message, String summary) {
            this(success, totalBalance, availableBalance, frozenAmount, stockValue, wealthProductValue,
                    fundValue, insuranceValue, threeMonthIncome, threeMonthExpense, message, summary, List.of());
        }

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
