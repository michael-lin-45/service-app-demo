package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class WealthRecommendationSelectionTest {
    @Test
    void genericWealthPromptWaitsForAnExplicitFilterButAChosenCategoryDoesNot() {
        assertThat(WorkflowBankChatController.needsRecommendationClarification("看看有什么理财产品")).isTrue();
        assertThat(WorkflowBankChatController.needsRecommendationClarification("理财")).isFalse();
        assertThat(WorkflowBankChatController.needsRecommendationClarification("稳健理财推荐")).isFalse();
    }

    @Test
    void categoryReplyResumesOriginalQueryWithSpringRiskAndFocusDefaults() {
        assertThat(WorkflowBankChatController.recommendationWorkflowInputs("看看有什么理财产品", "理财"))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "query", "看看有什么理财产品",
                        "risk", "稳健",
                        "productType", "理财",
                        "focusArea", "全部"));
    }

    @Test
    void explicitRiskUsesAllCategoriesAndAreasByDefault() {
        assertThat(WorkflowBankChatController.recommendationWorkflowInputs("稳健理财推荐", null))
                .containsEntry("risk", "稳健")
                .containsEntry("productType", "全部")
                .containsEntry("focusArea", "全部");
    }
}
