package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** F19：风险评估四问与完成语按 turn.locale 输出，中文分支逐字保持。 */
class RiskAssessmentQuestionLocaleTest {

    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private static int cjkCount(String text) {
        return text == null ? 0 : (int) CJK.matcher(text).results().count();
    }

    @Test
    void chineseQuestionsStayByteIdenticalToLegacyText() {
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_AGE", "zh-CN"))
                .isEqualTo("请问您的年龄段是？(如:<30岁、30-45岁、45-60岁、>60岁)");
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_INCOME_STABILITY", "zh-CN"))
                .isEqualTo("请问您的收入稳定性如何？(如:稳定、一般、不稳定)");
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_INVESTMENT_EXPERIENCE", "zh-CN"))
                .isEqualTo("请问您的投资经验如何？(如:无、1-3年、3年以上、丰富)");
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_LOSS_TOLERANCE", "zh-CN"))
                .isEqualTo("请问您的亏损承受能力如何？(如:10%以下、10%-20%、20%以上)");
    }

    @Test
    void englishQuestionsCarryNoChineseCharacters() {
        for (String param : new String[]{"ASK_AGE", "ASK_INCOME_STABILITY",
                "ASK_INVESTMENT_EXPERIENCE", "ASK_LOSS_TOLERANCE"}) {
            String question = RiskAssessmentGraphConfig.askQuestion(param, "en-US");
            assertThat(question).isNotBlank();
            assertThat(cjkCount(question)).as("en question %s", param).isZero();
        }
    }

    @Test
    void englishCompletionProjectsCanonicalRiskLevel() {
        assertThat(RiskAssessmentGraphConfig.completionText("平衡", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: Balanced.");
        assertThat(cjkCount(RiskAssessmentGraphConfig.completionText("保守", "en-US"))).isZero();
        assertThat(RiskAssessmentGraphConfig.completionText("保守", "en-US")).contains("Conservative");
        assertThat(RiskAssessmentGraphConfig.completionText("进取", "en-US")).contains("Aggressive");
        assertThat(RiskAssessmentGraphConfig.completionText("稳健", "en-US")).contains("Balanced");
    }

    @Test
    void chineseCompletionStaysVerbatim() {
        assertThat(RiskAssessmentGraphConfig.completionText("平衡", "zh-CN"))
                .isEqualTo("您的风险评估已完成，风险等级：平衡。");
        assertThat(RiskAssessmentGraphConfig.completionText("未知", null))
                .isEqualTo("您的风险评估已完成，风险等级：未知。");
    }

    @Test
    void subgraphQuestionConstantsProjectToEnglishOnly() {
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion(RiskAssessmentSubgraphBuilder.Q1_AGE, "en-US"))
                .isEqualTo(RiskAssessmentSubgraphBuilder.Q1_AGE_EN);
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion(RiskAssessmentSubgraphBuilder.Q2_INCOME, "en-US"))
                .isEqualTo(RiskAssessmentSubgraphBuilder.Q2_INCOME_EN);
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion(RiskAssessmentSubgraphBuilder.Q3_EXP, "en-US"))
                .isEqualTo(RiskAssessmentSubgraphBuilder.Q3_EXP_EN);
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion(RiskAssessmentSubgraphBuilder.Q4_LOSS, "en-US"))
                .isEqualTo(RiskAssessmentSubgraphBuilder.Q4_LOSS_EN);
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion(RiskAssessmentSubgraphBuilder.Q1_AGE, "zh-CN"))
                .isEqualTo(RiskAssessmentSubgraphBuilder.Q1_AGE);
        assertThat(RiskAssessmentSubgraphBuilder.localizeQuestion("自定义问题", "en-US"))
                .isEqualTo("自定义问题");
        assertThat(cjkCount(RiskAssessmentSubgraphBuilder.Q1_AGE_EN)).isZero();
        assertThat(cjkCount(RiskAssessmentSubgraphBuilder.Q2_INCOME_EN)).isZero();
        assertThat(cjkCount(RiskAssessmentSubgraphBuilder.Q3_EXP_EN)).isZero();
        assertThat(cjkCount(RiskAssessmentSubgraphBuilder.Q4_LOSS_EN)).isZero();
    }

    @Test
    void askRiskQuestionUsesStateLocale() {
        var en = RiskAssessmentSubgraphBuilder.askRiskQuestion(
                new OverAllState(Map.of("turn.locale", "en-US", "_latestUserInput", "30-45")),
                RiskAssessmentSubgraphBuilder.KEY_AGE_RANGE, RiskAssessmentSubgraphBuilder.Q2_INCOME);
        assertThat(en.get("_question")).isEqualTo(RiskAssessmentSubgraphBuilder.Q2_INCOME_EN);
        assertThat(en.get(RiskAssessmentSubgraphBuilder.KEY_AGE_RANGE)).isEqualTo("30-45");

        var zh = RiskAssessmentSubgraphBuilder.askRiskQuestion(
                new OverAllState(Map.of("turn.locale", "zh-CN", "_latestUserInput", "30-45")),
                RiskAssessmentSubgraphBuilder.KEY_AGE_RANGE, RiskAssessmentSubgraphBuilder.Q2_INCOME);
        assertThat(zh.get("_question")).isEqualTo(RiskAssessmentSubgraphBuilder.Q2_INCOME);

        var last = RiskAssessmentSubgraphBuilder.askRiskQuestion(
                new OverAllState(Map.of("turn.locale", "en-US", "_latestUserInput", "none")),
                RiskAssessmentSubgraphBuilder.KEY_LOSS, null);
        assertThat(last.get("_question")).isEqualTo("");
    }

    @Test
    void willingnessAcceptedFirstQuestionUsesStateLocale() {
        var en = RiskAssessmentSubgraphBuilder.onWillingnessAccepted(
                new OverAllState(Map.of("turn.locale", "en-US", "_latestUserInput", "Yes")));
        assertThat(en.get("_question")).isEqualTo(RiskAssessmentSubgraphBuilder.Q1_AGE_EN);
        var zh = RiskAssessmentSubgraphBuilder.onWillingnessAccepted(
                new OverAllState(Map.of("turn.locale", "zh-CN", "_latestUserInput", "同意")));
        assertThat(zh.get("_question")).isEqualTo(RiskAssessmentSubgraphBuilder.Q1_AGE);
    }
}
