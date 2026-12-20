package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** F14/F15：续答标签与推荐提示词的英文规范值；中文分支逐字保留。 */
class WealthLocalePatchTest {

    private static int cjkCount(String text) {
        return text == null ? 0 : (int) text.chars()
                .filter(c -> (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF))
                .count();
    }

    @Test
    void purchaseResumeBlockIsEnglishAndZeroChinese() {
        String english = WealthPurchaseGraphConfig.resumeBlock("What amount?", "10000", true);

        assertThat(english).contains("Latest answer:", "Question: What amount?", "Answer: 10000");
        assertThat(cjkCount(english)).isZero();
        assertThat(WealthPurchaseGraphConfig.resumeBlock("购买多少？", "10000", false))
                .isEqualTo("\n---\n最新回答：\n  问题：购买多少？\n  回答：10000");
    }

    @Test
    void purchaseResumeBlockFreeInputKeepsChineseWording() {
        assertThat(WealthPurchaseGraphConfig.resumeBlock(null, "10000", true))
                .contains("Customer input: 10000");
        assertThat(WealthPurchaseGraphConfig.resumeBlock("", "10000", false))
                .isEqualTo("\n---\n最新回答：\n  客户输入：10000");
    }

    @Test
    void recommendationPromptUsesEnglishCanonicalValues() {
        String english = WealthRecommendGraphConfig.recommendUserPrompt(
                "稳健", "短期", "Recommend new-energy wealth products", true);

        assertThat(english).contains("Risk preference: Balanced", "Investment horizon: Short-term",
                "Original request (verbatim; retain all constraints): Recommend new-energy wealth products");
        assertThat(cjkCount(english)).isZero();
    }

    @Test
    void recommendationPromptChineseBranchIsUnchanged() {
        String chinese = WealthRecommendGraphConfig.recommendUserPrompt(
                "稳健", "短期", "推荐新能源理财产品", false);

        assertThat(chinese).isEqualTo("""
                请为以下用户提供个性化理财推荐：
                风险偏好：稳健
                投资期限：短期
                用户原始需求（保留所有限定）：推荐新能源理财产品
                请根据风险偏好制定配置方案，调用query_products获取真实产品数据，然后给出推荐。""");
    }

    @Test
    void recommendationPromptFallsBackToCanonicalChineseDefaults() {
        assertThat(WealthRecommendGraphConfig.recommendUserPrompt(null, null, null, true))
                .contains("Risk preference: Balanced");
        assertThat(WealthRecommendGraphConfig.recommendUserPrompt(null, "", "", false))
                .contains("风险偏好：稳健");
    }
}
