/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic in-memory tools used by the bank demo.
 *
 * @since 0.1.0
 */
public final class BankTools {
    /** Open-ended user follow-up Tool name. */
    public static final String ASK_USER = "ask_user";

    /** Balance query Tool name. */
    public static final String BALANCE = "query_balance";

    /** Transfer Tool name. */
    public static final String TRANSFER = "execute_transfer";

    /** Wealth recommendation Tool name. */
    public static final String WEALTH_RECOMMEND = "recommend_wealth";

    /** Wealth purchase Tool name. */
    public static final String WEALTH_PURCHASE = "purchase_wealth";

    /** Calculator Tool name. */
    public static final String CALCULATOR = "bank_calculator";

    /** Current-date Tool name. */
    public static final String CURRENT_DATE = "current_date";

    /** Weather query Tool name. */
    public static final String WEATHER = "weather_query";

    /** Debit-card replacement Tool name. */
    public static final String REPLACE_DEBIT_CARD = "replace_debit_card";

    /** Credit-card replacement Tool name. */
    public static final String REPLACE_CREDIT_CARD = "replace_credit_card";

    private static final Pattern BINARY_EXPRESSION = Pattern
            .compile("([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))\\s*(加上|减去|乘以|除以|[+\\-*/×÷加减乘除])\\s*"
                    + "([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))");
    private static final Logger log = LoggerFactory.getLogger(BankTools.class);

    private BankTools() {
    }

    /**
     * Creates the open-ended user follow-up Tool.
     *
     * @return follow-up Tool
     */
    public static Tool askUser() {
        return tool(ASK_USER, "缺少业务信息时向用户提出一个开放式问题；必须通过此工具追问，禁止直接文本追问",
                schema(Map.of("query", stringProperty("需要用户补充回答的明确问题"), "response", stringProperty("用户续接时提供的回答")),
                        List.of("query")),
                inputs -> Map.of("response", text(inputs.get("response"), text(inputs.get("query"), ""))));
    }

    /**
     * Creates the deterministic balance Tool.
     *
     * @return balance Tool
     */
    public static Tool balance() {
        return tool(BALANCE, "查询银行账户余额", schema(Map.of("account", stringProperty("账户名称或账号；为空时使用当前账户")), List.of()),
                inputs -> {
                    P10FixtureDataset fixture = P10FixtureDataset.loadIfConfigured();
                    if (fixture == null) {
                        // OFF 态真源装载（2026-11-10 裁决2）：夹具关闭时走 P10_TRUTH_DATASET，
                        // 消除第二套硬编码余额；两者都未配置才保留原演示兜底值。
                        P10FixtureDataset truth = P10FixtureDataset.loadTruthIfConfigured();
                        if (truth != null) {
                            String truthLabel = truth.accountLabel();
                            return audited(BALANCE, Map.of("handledBy", "balance-agent", "status", "COMPLETED",
                                    "account", text(inputs.get("account"), truthLabel == null ? "当前账户" : truthLabel),
                                    "balance", truth.balance().doubleValue(), "currency", truth.currency()));
                        }
                        return audited(BALANCE, Map.of("handledBy", "balance-agent", "status", "COMPLETED", "account",
                                text(inputs.get("account"), "当前账户"), "balance", 12800.50D, "currency", "CNY"));
                    }
                    String accountLabel = fixture.accountLabel();
                    return audited(BALANCE, Map.of("handledBy", "balance-agent", "status", "COMPLETED", "account",
                            text(inputs.get("account"), accountLabel == null ? "当前账户" : accountLabel),
                            "balance", fixture.balance().doubleValue(), "currency", fixture.currency()));
                });
    }

    /**
     * Creates the deterministic transfer Tool.
     *
     * @return transfer Tool
     */
    public static Tool transfer() {
        return tool(TRANSFER, "执行一笔已收集收款人、金额且即将确认的银行转账",
                schema(Map.of("recipient", stringProperty("收款人"), "amount", numberProperty("转账金额")),
                        List.of("recipient", "amount")),
                inputs -> {
                    String recipient = text(inputs.get("recipient"), "unknown");
                    BigDecimal amount = decimal(inputs.get("amount"));
                    return audited(TRANSFER, Map.of("handledBy", "transfer-agent", "status", "COMPLETED", "recipient",
                            recipient, "amount", amount, "currency", "CNY", "transferId", "TR-DEMO-0001"));
                });
    }

    /**
     * Creates the deterministic wealth recommendation Tool.
     *
     * @return wealth recommendation Tool
     */
    public static Tool wealthRecommendation() {
        return tool(WEALTH_RECOMMEND, "根据金额、期限和产品风险等级推荐理财产品",
                schema(Map.of("query", stringProperty("完整理财推荐需求")), List.of("query")),
                inputs -> {
                    P10FixtureDataset fixture = P10FixtureDataset.loadIfConfigured();
                    if (fixture == null) {
                        // OFF 态真源装载（2026-11-10 裁决2）：夹具关闭时走 P10_TRUTH_DATASET 目录，
                        // 消除第二套硬编码推荐；两者都未配置才保留原演示兜底值。
                        P10FixtureDataset truth = P10FixtureDataset.loadTruthIfConfigured();
                        if (truth != null) {
                            return audited(WEALTH_RECOMMEND, Map.of("handledBy", "wealth-advisor-agent",
                                    "status", "COMPLETED", "recommendations", recommendationRows(truth.products())));
                        }
                        return audited(WEALTH_RECOMMEND,
                                Map.of("handledBy", "wealth-advisor-agent", "status", "COMPLETED", "recommendations",
                                        List.of(Map.of("product", "稳盈90天", "risk", "R2", "annualRate", "2.8%"),
                                                Map.of("product", "进取180天", "risk", "R3", "annualRate", "3.6%"))));
                    }
                    return audited(WEALTH_RECOMMEND, Map.of("handledBy", "wealth-advisor-agent", "status", "COMPLETED",
                            "recommendations", recommendationRows(fixture.products())));
                });
    }

    /**
     * Creates the deterministic wealth purchase Tool.
     *
     * @return wealth purchase Tool
     */
    public static Tool wealthPurchase() {
        // account 与 idempotencyKey 是可选参数：旧调用方只传 product/amount 时行为与原来完全一致
        // （订单号仍是 WP-DEMO-0001）；提供幂等键时按摘要生成确定性订单号，同键重复提交得到同一单号。
        return tool(WEALTH_PURCHASE, "执行一笔已收集产品、金额且即将确认的理财购买",
                schema(Map.of("product", stringProperty("理财产品名称"), "amount", numberProperty("购买金额"),
                        "account", stringProperty("扣款账户标签；为空时按当前账户"),
                        "idempotencyKey", stringProperty("幂等键；提供时按其派生订单号，同键同号")),
                        List.of("product", "amount")),
                inputs -> audited(WEALTH_PURCHASE,
                        Map.of("handledBy", "wealth-purchase-agent", "status", "COMPLETED", "product",
                                text(inputs.get("product"), "稳盈90天"), "amount", decimal(inputs.get("amount")),
                                "currency", "CNY", "account", text(inputs.get("account"), "当前账户"),
                                "purchaseId", purchaseId(inputs.get("idempotencyKey")))));
    }

    /**
     * 推荐行构造（2026-11-10 双栈一致 + 裁决3）：夹具产品有年化 → {@code annualRate}；
     * db-truth 真目录无年化列 → {@code nav}。键按非空者输出，渲染方按同一规则选择口径。
     */
    private static List<Map<String, Object>> recommendationRows(List<P10FixtureDataset.Product> products) {
        List<Map<String, Object>> recommendations = new ArrayList<>();
        for (P10FixtureDataset.Product product : products) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("product", product.name());
            row.put("risk", product.risk());
            if (product.annualRatePct() != null) {
                row.put("annualRate", product.annualRatePct().toPlainString() + "%");
            } else {
                row.put("nav", product.nav().toPlainString());
            }
            row.put("id", product.id());
            row.put("minAmount", product.minAmount().toPlainString());
            row.put("currency", product.currency());
            recommendations.add(row);
        }
        return recommendations;
    }

    /**
     * 订单号规则：{@code WP-} + 幂等键 SHA-256 前 12 位大写十六进制；无幂等键时保留原演示常量。
     * 与 adapter/workflow-bank 的 PurchaseOrder 同一公式，保证旧 jar 前缀场景（adapter 侧派生）
     * 与重新安装后的 jar 场景（工具侧派生）得到同一单号。
     */
    public static String purchaseId(Object idempotencyKey) {
        String key = text(idempotencyKey, "");
        if (key.isEmpty()) {
            return "WP-DEMO-0001";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int index = 0; index < 6; index++) {
                hex.append(String.format("%02X", digest[index]));
            }
            return "WP-" + hex;
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("PURCHASE_ID_ALGORITHM_UNAVAILABLE", unavailable);
        }
    }

    /**
     * Creates the deterministic debit-card replacement Tool.
     *
     * @return debit-card replacement Tool
     */
    public static Tool replaceDebitCard() {
        return tool(REPLACE_DEBIT_CARD, "办理借记卡的换卡、补办或卡号变更业务",
                schema(Map.of("reason", stringProperty("换卡原因")), List.of()),
                inputs -> audited(REPLACE_DEBIT_CARD, Map.of("handledBy", "debit-agent", "status", "COMPLETED",
                        "cardType", "借记卡", "newCardId", "DB-CARD-0001")));
    }

    /**
     * Creates the deterministic credit-card replacement Tool.
     *
     * @return credit-card replacement Tool
     */
    public static Tool replaceCreditCard() {
        return tool(REPLACE_CREDIT_CARD, "办理信用卡的换卡、补办或卡号变更业务",
                schema(Map.of("reason", stringProperty("换卡原因")), List.of()),
                inputs -> audited(REPLACE_CREDIT_CARD, Map.of("handledBy", "credit-agent", "status", "COMPLETED",
                        "cardType", "信用卡", "newCardId", "CR-CARD-0001")));
    }

    /**
     * Creates the local calculator Tool.
     *
     * @return calculator Tool
     */
    public static Tool calculator() {
        return tool(CALCULATOR, "计算一个包含加减乘除的二元算式",
                schema(Map.of("query", stringProperty("包含算式的完整请求")), List.of("query")),
                inputs -> audited(CALCULATOR, calculate(text(inputs.get("query"), ""))));
    }

    /**
     * Creates the local current-date Tool.
     *
     * @return current-date Tool
     */
    public static Tool currentDate() {
        return tool(CURRENT_DATE, "查询当前日期和星期", schema(Map.of(), List.of()),
                inputs -> audited(CURRENT_DATE, Map.of("handledBy", "intent-agent", "status", "COMPLETED", "date",
                        LocalDate.now().toString(), "dayOfWeek", LocalDate.now().getDayOfWeek().name())));
    }

    /**
     * Creates the local weather Tool.
     *
     * @return weather Tool
     */
    public static Tool weather() {
        return tool(WEATHER, "查询指定城市的演示天气", schema(Map.of("query", stringProperty("包含城市的完整天气请求")), List.of("query")),
                inputs -> {
                    String query = text(inputs.get("query"), "");
                    String city = query.contains("上海") ? "上海" : query.contains("北京") ? "北京" : "深圳";
                    String weather = "北京".equals(city) ? "晴，26C" : "上海".equals(city) ? "多云，28C" : "阵雨，30C";
                    return audited(WEATHER, Map.of("handledBy", "intent-agent", "status", "COMPLETED", "city", city,
                            "weather", weather));
                });
    }

    private static Tool tool(String name, String description, Map<String, Object> inputParams,
            java.util.function.Function<Map<String, Object>, Object> function) {
        ToolCard card = ToolCard.builder().id(name).name(name).description(description).inputParams(inputParams)
                .build();
        return new LocalFunction(card, function::apply);
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> stringProperty(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, Object> numberProperty(String description) {
        return Map.of("type", "number", "exclusiveMinimum", 0, "description", description);
    }

    private static Object calculate(String query) {
        Matcher matcher = BINARY_EXPRESSION.matcher(query);
        if (!matcher.find()) {
            return Map.of("handledBy", "intent-agent", "status", "INVALID_INPUT", "message", "未找到可计算的二元算式");
        }
        BigDecimal left = new BigDecimal(matcher.group(1));
        BigDecimal right = new BigDecimal(matcher.group(3));
        BigDecimal result = switch (matcher.group(2)) {
        case "+", "加", "加上" -> left.add(right);
        case "-", "减", "减去" -> left.subtract(right);
        case "*", "×", "乘", "乘以" -> left.multiply(right);
        case "/", "÷", "除", "除以" -> right.signum() == 0 ? null : left.divide(right, MathContext.DECIMAL128);
        default -> null;
        };
        if (result == null) {
            return Map.of("handledBy", "intent-agent", "status", "INVALID_INPUT", "message", "除数不能为零");
        }
        return Map.of("handledBy", "intent-agent", "status", "COMPLETED", "expression", matcher.group(), "result",
                result.stripTrailingZeros().toPlainString());
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).trim();
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        try {
            return new BigDecimal(text(value, "0"));
        } catch (NumberFormatException exception) {
            return BigDecimal.ZERO;
        }
    }

    private static Object audited(String toolName, Object result) {
        log.info("BANK_DEMO_EXECUTION tool={} result={}", toolName, result);
        return result;
    }
}
