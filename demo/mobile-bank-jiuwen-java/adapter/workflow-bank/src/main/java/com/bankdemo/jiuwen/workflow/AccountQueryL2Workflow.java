package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * L2 BILL_ACCOUNT_QUERY, matching Spring AccountBalanceGraphConfig and
 * MockBankingService.accountBalanceQuery. Routing, follow-up/cancellation and
 * input rewriting belong to L0/L1. This subflow makes one real query_balance
 * tool call for the configured customer's current account, without a model or
 * an account-selection question. The same immutable plan feeds Core execution
 * and observed compilation; callers retain ownership of session/run identity.
 */
public final class AccountQueryL2Workflow {
    public static final String INTENT = "BILL_ACCOUNT_QUERY";
    // Stable observed tool identity: Session business-result capture binds this node/tool pair.
    public static final String QUERY_NODE = BankWorkflowPlans.BALANCE_TOOL;
    public static final String FORMAT_NODE = "format_balance";
    static final String FORMAT_ACTION = "format_account_query_l2";
    private static final Pattern MASKED_TAIL = Pattern.compile("\\*{2,}\\s*(\\d{2,6})");
    private static final WorkflowPlan PLAN = WorkflowPlan.builder()
            .graphId(BankWorkflowPlans.BALANCE).version("2.0.0")
            .node(WorkflowPlan.node("start", WorkflowPlan.Kind.START)
                    .withInputs(Map.of("locale", "${locale}")))
            .node(WorkflowPlan.toolNode(QUERY_NODE, BankWorkflowPlans.BALANCE_TOOL)
                    .withInputs(Map.of("account", "当前账户")))
            .node(WorkflowPlan.actionNode(FORMAT_NODE, WorkflowPlan.Kind.TRANSFORM,
                    FORMAT_ACTION, Map.of("result", "${query_balance}", "locale", "${start.locale}")))
            .node(WorkflowPlan.endNode("end", Map.of(
                    "result", "${format_balance.result}",
                    "_outputContent", "${format_balance._outputContent}",
                    "_outputType", "${format_balance._outputType}",
                    "_isFinal", "${format_balance._isFinal}",
                    "_summaryContent", "${format_balance._summaryContent}",
                    "cards", "${format_balance.cards}")))
            .edge("start", QUERY_NODE)
            .edge(QUERY_NODE, FORMAT_NODE)
            .edge(FORMAT_NODE, "end")
            .build();

    public static WorkflowPlan plan() { return PLAN; }

    /** Bind this compiler/plan to the existing observed pipeline when L0/L1 integrates. */
    public static WorkflowPlanCompiler compiler() {
        return new WorkflowPlanCompiler(name -> {
            if (!BankWorkflowPlans.BALANCE_TOOL.equals(name)) {
                throw new IllegalArgumentException("ACCOUNT_QUERY_TOOL_NOT_REGISTERED");
            }
            return new com.openjiuwen.core.foundation.tool.function.LocalFunction(
                    BankWorkflowBalanceTool.dbBacked().getCard(), inputs -> {
                        // The receipt contract accepts real numbers, not display strings.
                        // Project the same tool read; do not query again or relax the shared validator.
                        Map<String, Object> body = BankWorkflowBalanceTool.execute(inputs);
                        if (!"COMPLETED".equals(body.get("status"))) {
                            if ("FAILED".equals(body.get("status")) && body.get("errorCode") instanceof String code
                                    && !code.isBlank()) {
                                var failed = new LinkedHashMap<String, Object>(body);
                                failed.put("ok", false);
                                failed.put("code", code);
                                return Map.copyOf(failed);
                            }
                            // NOT_EVALUABLE is not a fabricated success or failure sample.
                            return body;
                        }
                        var typed = new LinkedHashMap<String, Object>(body);
                        String amount = money(body.get("balance"));
                        if (amount == null) return Map.of("status", "FAILED", "errorCode",
                                BankWorkflowBalanceTool.CODE_INVALID_RESULT,
                                "sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL);
                        typed.put("balance", new BigDecimal(amount));
                        return Map.copyOf(typed);
                    });
        });
    }

    /** Standalone native Core execution, without HTTP, a model, or platform publication. */
    public WorkflowOutput execute(String locale, WorkflowRunContext context) {
        Objects.requireNonNull(context, "runContext");
        var compiled = compiler().compile(PLAN, context);
        return compiled.execute(inputs(locale), compiled.planHash());
    }

    public static Map<String, Object> inputs(String locale) {
        return Map.of("locale", locale != null && locale.toLowerCase(Locale.ROOT).startsWith("en")
                ? "en" : "zh");
    }

    /** Only formats the executed tool response; never opens or reads the database again. */
    static Map<String, Object> format(Object raw, Object locale) {
        boolean english = locale instanceof String text && text.toLowerCase(Locale.ROOT).startsWith("en");
        Map<?, ?> body = raw instanceof Map<?, ?> map ? map : Map.of();
        if (body.containsKey("errCode")) {
            if (!"0".equals(String.valueOf(body.get("errCode"))) || !(body.get("data") instanceof Map<?, ?> data)) {
                return failure(Map.of(), english, BankWorkflowBalanceTool.CODE_INVALID_RESULT);
            }
            body = (Map<?, ?>) body.get("data");
        }
        if (!"COMPLETED".equals(body.get("status"))) return failure(body, english, null);
        String label = text(body, "account");
        String currency = text(body, "currency");
        String balance = money(body.get("balance"));
        String total = body.containsKey("totalBalance") ? money(body.get("totalBalance")) : null;
        if (label == null || currency == null || balance == null
                || body.containsKey("totalBalance") && total == null) {
            return failure(body, english, BankWorkflowBalanceTool.CODE_INVALID_RESULT);
        }
        // The DB tool enforces currency evaluability. Do not convert or relabel foreign money.
        if (!"CNY".equals(currency)) {
            return failure(body, english, AccountTruthProvider.CODE_CURRENCY_NOT_EVALUABLE);
        }
        String displayLabel = english ? englishLabel(label) : label;
        String message = english
                ? "Account: %s\nAvailable balance: %s %s".formatted(displayLabel, currency, balance)
                : "【账户余额】\n- 账户：%s\n- 可用余额：%s元\n- 币种：%s".formatted(displayLabel, balance, currency);
        if (total == null) {
            message += english ? "\nTotal assets and holdings are unavailable." : "\n- 资产合计与持仓数据尚未接入。";
        } else {
            message += english ? "\nAccount balance: %s %s".formatted(currency, total)
                    : "\n- 账户余额：%s元".formatted(total);
        }
        var data = new LinkedHashMap<String, Object>();
        data.put("status", "COMPLETED");
        data.put("sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL);
        data.put("source", BankWorkflowBalanceTool.SOURCE);
        data.put("account", displayLabel);
        data.put("balance", balance);
        data.put("currency", currency);
        for (String field : List.of("accountId", "customerId")) {
            if (text(body, field) != null) data.put(field, text(body, field));
        }
        var card = new LinkedHashMap<String, Object>();
        card.put("accountLabel", displayLabel);
        card.put("available", balance);
        card.put("currency", currency);
        if (total != null) { data.put("totalBalance", total); card.put("total", total); }
        data.put("message", message);
        return output(data, message, "ACCOUNT_BALANCE: source=customer_account",
                List.of(Map.of("kind", "account", "title", displayLabel, "account", Map.copyOf(card))));
    }

    private static Map<String, Object> failure(Map<?, ?> body, boolean english, String forcedCode) {
        String sourceStatus = text(body, "status");
        String code = forcedCode != null ? forcedCode : text(body, "errorCode");
        if (code == null) code = BankWorkflowBalanceTool.CODE_INVALID_RESULT;
        boolean notEvaluable = "NOT_EVALUABLE".equals(sourceStatus)
                || AccountTruthProvider.CODE_CURRENCY_NOT_EVALUABLE.equals(code);
        String message = english ? "Account balance is unavailable from the account source."
                : "【账户余额】\n- 可用余额：未接入账户真源（customer_account 不可达或该客户无可用账户）";
        if (notEvaluable) message = english
                ? "This account currency cannot be evaluated by the current CNY balance flow."
                : "当前账户查询仅支持人民币（CNY），该账户币种无法在本流程中评估。";
        var data = new LinkedHashMap<String, Object>();
        data.put("status", notEvaluable ? "NOT_EVALUABLE" : "FAILED");
        data.put("sourceStatus", sourceStatus == null ? "UNKNOWN" : sourceStatus);
        data.put("errorCode", code);
        data.put("sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL);
        data.put("message", message);
        return output(data, message, "ACCOUNT_BALANCE: source=UNAVAILABLE", List.of());
    }

    private static Map<String, Object> output(Map<String, Object> data, String message,
            String summary, List<Map<String, Object>> cards) {
        return Map.of("result", Map.of("errCode", 0, "data", Map.copyOf(data)),
                "_outputContent", message, "_outputType", "TEXT", "_isFinal", true,
                "_summaryContent", summary, "cards", cards);
    }

    private static String money(Object value) {
        if (!(value instanceof BigDecimal) && !(value instanceof String)) return null;
        try {
            BigDecimal amount = value instanceof BigDecimal decimal ? decimal : new BigDecimal((String) value);
            return amount.signum() < 0 ? null : amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
        } catch (NumberFormatException invalid) { return null; }
    }

    private static String text(Map<?, ?> body, String key) {
        return body.get(key) instanceof String value && !value.isBlank() ? value : null;
    }

    /** Same masked-label projection as Spring AccountLabels; never expose a full card number. */
    private static String englishLabel(String label) {
        String type = label.contains("信用卡") ? "Credit card"
                : label.contains("储蓄") || label.contains("借记") ? "Debit card"
                : label.contains("理财") ? "Wealth account"
                : label.contains("定期") || label.contains("存款") ? "Savings account" : "Account";
        var tail = MASKED_TAIL.matcher(label);
        return tail.find() ? type + " ****" + tail.group(1) : type;
    }
}
