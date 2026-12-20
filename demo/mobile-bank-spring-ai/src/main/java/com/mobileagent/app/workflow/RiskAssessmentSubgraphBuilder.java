package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;

/**
 * 风险评估子图构建工具 — 可复用的风险评估 4 问 + 评分逻辑。
 *
 * <p>被以下场景复用（design doc §5.4）：
 * <ul>
 *   <li>{@link WealthPurchaseGraphConfig} — 基金购买流程内嵌（riskCheckNode 检测缺失后触发）</li>
 *   <li>{@link RiskAssessmentGraphConfig} — 独立风险评估意图（WEALTH_RISK_ASSESSMENT）</li>
 *   <li>未来保险购买等场景</li>
 * </ul>
 *
 * <p>调用方负责：
 * <ul>
 *   <li>使用 {@code askNode()} 注册 interruptBefore</li>
 *   <li>连接节点间的边（顺序流 Q1→Q2→Q3→Q4→Scoring）</li>
 *   <li>注册 risk.* state keys</li>
 * </ul>
 */
@Slf4j
public class RiskAssessmentSubgraphBuilder {

    // ==================== 问题文本常量 ====================

    public static final String Q1_AGE    = "请问您的年龄段是？（30以下 / 30-45 / 45-60 / 60以上）";
    public static final String Q2_INCOME = "请问您的收入稳定性如何？（稳定 / 一般 / 不稳定）";
    public static final String Q3_EXP    = "请问您的投资经验如何？（丰富 / 3年以上 / 1-3年 / 有限 / 无）";
    public static final String Q4_LOSS   = "请问您的亏损承受能力如何？（能接受大幅亏损 / 能接受moderate / 不能接受亏损）";

    /** 同序英文问卷文案（仅在 en-* locale 使用，中文常量保持不变）。 */
    public static final String Q1_AGE_EN    = "What is your age range? (under 30 / 30-45 / 45-60 / over 60)";
    public static final String Q2_INCOME_EN = "How stable is your income? (stable / average / unstable)";
    public static final String Q3_EXP_EN    = "What is your investment experience? (extensive / 3+ years / 1-3 years / limited / none)";
    public static final String Q4_LOSS_EN   = "How much loss can you tolerate? (large losses acceptable / moderate losses acceptable / no loss acceptable)";

    /** 中文问卷常量按 locale 投影；未知文本原样返回（不猜测内容）。 */
    public static String localizeQuestion(String zhQuestion, String locale) {
        if (!com.mobileagent.app.i18n.AppLocale.isEnglish(locale) || zhQuestion == null) {
            return zhQuestion;
        }
        return switch (zhQuestion) {
            case Q1_AGE -> Q1_AGE_EN;
            case Q2_INCOME -> Q2_INCOME_EN;
            case Q3_EXP -> Q3_EXP_EN;
            case Q4_LOSS -> Q4_LOSS_EN;
            default -> zhQuestion;
        };
    }

    /** risk.* state key 常量 */
    public static final String KEY_AGE_RANGE      = "risk.ageRange";
    public static final String KEY_INCOME         = "risk.incomeStability";
    public static final String KEY_EXP            = "risk.investmentExperience";
    public static final String KEY_LOSS           = "risk.lossTolerance";

    // ==================== 可复用节点逻辑 ====================

    /**
     * 风险问卷问题通用逻辑 — 将用户回答写入 risk.* 字段，并设置下一个问题的 _question。
     *
     * <p>调用方通过 {@code askNode("askRiskQ1", s -> askRiskQuestion(s, KEY_AGE_RANGE, Q2_INCOME))} 使用。
     *
     * @param state 当前 graph state
     * @param riskKey 要写入的 state key（如 "risk.ageRange"）
     * @param nextQuestion 下一个问题的文本（供下一个 askNode 的 interruptBefore 显示），最后一个问题传 null
     * @return state 更新
     */
    public static Map<String, Object> askRiskQuestion(OverAllState state, String riskKey, String nextQuestion) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_latestUserInput", "");
        if (userInput != null && !userInput.isEmpty()) {
            result.put(riskKey, userInput);
        }
        // 始终设置 _question：有下一问就按 locale 设为下一问文本，没有就清空
        result.put("_question", nextQuestion != null
                ? localizeQuestion(nextQuestion, localeOf(state)) : "");
        return result;
    }

    /**
     * 风险评估评分逻辑 — 调用 calculate_risk_score.py 写入 SQLite。
     *
     * @param state 当前 graph state
     * @param scriptExecutor 脚本执行器
     * @param scriptPath Python 脚本路径
     * @param customerId 客户 ID
     * @return state 更新（riskAssessmentStatus=valid + customerRiskLevel）
     */
    public static Map<String, Object> scoreRisk(OverAllState state, ScriptExecutor scriptExecutor,
                                                 String scriptPath, String customerId) {
        long start = System.currentTimeMillis();

        String age = getString(state, KEY_AGE_RANGE);
        String income = getString(state, KEY_INCOME);
        String exp = getString(state, KEY_EXP);
        String loss = getString(state, KEY_LOSS);

        ScriptExecutor.ScriptResult result = scriptExecutor.execute(scriptPath,
                "--action", "calculate_risk_score", "--customer-id", customerId,
                "--age-range", age,
                "--income-stability", income,
                "--investment-exp", exp,
                "--loss-tolerance", loss);

        Map<String, Object> updates = new HashMap<>();
        if (result.isSuccess()) {
            String riskLevel = result.getString("riskLevel");
            updates.put("fundPurchase.riskAssessmentStatus", "valid");
            updates.put("fundPurchase.customerRiskLevel", riskLevel);
            log.info("[Timing] riskScoring took {}ms (riskLevel={})", System.currentTimeMillis() - start, riskLevel);
        } else {
            updates.put("fundPurchase.riskAssessmentStatus", "missing");
            log.warn("[Timing] riskScoring took {}ms (FAILED)", System.currentTimeMillis() - start);
        }
        return updates;
    }

    /**
     * 用户同意风险评估后，设置 Q1 问题文本。
     * 用于 askRiskWillingness 节点的 logic。
     */
    public static Map<String, Object> onWillingnessAccepted(OverAllState state) {
        String userInput = getLatestInput(state);
        Map<String, Object> result = new HashMap<>();
        if (userInput != null && !userInput.isEmpty()) {
            result.put("_question", localizeQuestion(Q1_AGE, localeOf(state)));
        }
        return result;
    }

    // ==================== 辅助方法 ====================

    private static String localeOf(OverAllState state) {
        Object value = state.value("turn.locale").orElse(null);
        return value == null ? null : value.toString();
    }

    private static String getLatestInput(OverAllState state) {
        Object input = state.value("_latestUserInput").orElse(null);
        if (input != null && !input.toString().isEmpty()) {
            return input.toString();
        }
        Object messages = state.value("messages").orElse(null);
        if (messages instanceof java.util.List<?> list && !list.isEmpty()) {
            return String.valueOf(list.get(list.size() - 1));
        }
        return "";
    }

    private static String getString(OverAllState state, String key) {
        Object value = state.value(key).orElse(null);
        return value != null ? value.toString() : null;
    }
}
