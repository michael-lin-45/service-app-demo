package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F19：风险问卷与评分完成语的请求级 locale 本地化。
 * 中文分支必须与历史原文逐字一致；英文分支必须 0 汉字。
 */
class RiskAssessmentLocaleTextTest {

    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uf900-\\ufaff]");

    private static int cjkCount(String text) {
        if (text == null) return 0;
        int count = 0;
        var matcher = CJK.matcher(text);
        while (matcher.find()) count++;
        return count;
    }

    @Test
    void englishQuestionsHaveNoChinese() {
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_AGE", "en-US"))
                .contains("age range").matches(t -> cjkCount(t) == 0);
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_INCOME_STABILITY", "en-US"))
                .contains("income").matches(t -> cjkCount(t) == 0);
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_INVESTMENT_EXPERIENCE", "en-US"))
                .contains("investment experience").matches(t -> cjkCount(t) == 0);
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_LOSS_TOLERANCE", "en-US"))
                .contains("loss").matches(t -> cjkCount(t) == 0);
    }

    @Test
    void chineseQuestionsStayVerbatim() {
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
    void defaultLocaleKeepsChineseQuestions() {
        assertThat(RiskAssessmentGraphConfig.askQuestion("ASK_AGE", null))
                .isEqualTo("请问您的年龄段是？(如:<30岁、30-45岁、45-60岁、>60岁)");
    }

    @Test
    void englishCompletionProjectsCanonicalRiskLevelsWithoutChinese() {
        assertThat(RiskAssessmentGraphConfig.completionText("平衡", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: Balanced.")
                .matches(t -> cjkCount(t) == 0);
        assertThat(RiskAssessmentGraphConfig.completionText("稳健", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: Balanced.");
        assertThat(RiskAssessmentGraphConfig.completionText("保守", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: Conservative.");
        assertThat(RiskAssessmentGraphConfig.completionText("进取", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: Aggressive.");
    }

    @Test
    void englishCompletionHandlesMissingRiskLevelWithoutChinese() {
        assertThat(RiskAssessmentGraphConfig.completionText("未知", "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: unknown.");
        assertThat(RiskAssessmentGraphConfig.completionText(null, "en-US"))
                .isEqualTo("Your risk assessment is complete. Risk level: unknown.");
    }

    @Test
    void chineseCompletionStaysVerbatim() {
        assertThat(RiskAssessmentGraphConfig.completionText("平衡", "zh-CN"))
                .isEqualTo("您的风险评估已完成，风险等级：平衡。");
        assertThat(RiskAssessmentGraphConfig.completionText("未知", "zh-CN"))
                .isEqualTo("您的风险评估已完成，风险等级：未知。");
    }
}
