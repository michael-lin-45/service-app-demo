package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.skill.SkillParamParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillQuestionLocaleTest {
    @TempDir Path folder;

    @Test void shippedEnglishOptionLabelsNormalizeToTheExistingInternalEnums() {
        var params = SkillParamParser.parse(Path.of("skills/wealth/domain/wealth-recommend/SKILL.md"));
        var router = mock(AbstractGraphConfig.class, CALLS_REAL_METHODS);
        for (var entry : Map.of("Aggressive", "激进", "Balanced", "稳健", "Conservative", "保守").entrySet()) {
            assertThat(router.normalizeWithHints(entry.getKey(), params.get(0))).isEqualTo(entry.getValue());
        }
        for (var entry : Map.of("Short-term", "短期", "Medium-term", "中期", "Long-term", "长期").entrySet()) {
            assertThat(router.normalizeWithHints(entry.getKey(), params.get(1))).isEqualTo(entry.getValue());
        }
        assertThat(router.normalizeWithHints("aggressive", params.get(0))).isEqualTo("激进");
        assertThat(router.normalizeWithHints("balanced", params.get(0))).isEqualTo("稳健");
        assertThat(router.normalizeWithHints("conservative", params.get(0))).isEqualTo("保守");
        assertThat(router.normalizeWithHints("激进", params.get(0))).isEqualTo("激进");
        assertThat(router.normalizeWithHints("稳健", params.get(0))).isEqualTo("稳健");
        assertThat(router.normalizeWithHints("保守", params.get(0))).isEqualTo("保守");
        assertThat(router.normalizeWithHints("short term", params.get(1))).isEqualTo("短期");
        assertThat(router.normalizeWithHints("medium term", params.get(1))).isEqualTo("中期");
        assertThat(router.normalizeWithHints("long term", params.get(1))).isEqualTo("长期");
        assertThat(router.normalizeWithHints("短期", params.get(1))).isEqualTo("短期");
        assertThat(router.normalizeWithHints("中期", params.get(1))).isEqualTo("中期");
        assertThat(router.normalizeWithHints("长期", params.get(1))).isEqualTo("长期");
        assertThat(router.normalizeWithHints("not-a-risk", params.get(0))).isNull();
        var asked = router.paramRouterFromParams(
                new OverAllState(Map.of("turn.locale", "en-US")), "wealthRecommend", params);
        assertThat(asked.get("_question")).isEqualTo(
                "What is your risk preference? (Aggressive/Balanced/Conservative)");
    }

    @Test void parsedEnglishQuestionIsUsedByTheActualMissingParameterRouter() throws Exception {
        check("en-US", "What is your risk preference? (Aggressive/Balanced/Conservative)", true);
    }
    @Test void chineseQuestionAndInternalEnumsStayUnchanged() throws Exception {
        check("zh-CN", "请问您的风险偏好是什么？(激进/稳健/保守)", true);
    }
    @Test void skillWithoutAnEnglishQuestionKeepsItsOriginalCustomQuestion() throws Exception {
        check("en-US", "请问您的风险偏好是什么？(激进/稳健/保守)", false);
    }
    private void check(String locale, String expected, boolean bilingual) throws Exception {
        Path skill = folder.resolve("SKILL.md");
        Files.writeString(skill, "---\nname: custom\nparameters:\n  - name: riskLevel\n    required: true\n    type: enum\n    enum: [激进, 稳健, 保守]\n    question: 请问您的风险偏好是什么？(激进/稳健/保守)\n"
                + (bilingual ? "    question_en: What is your risk preference? (Aggressive/Balanced/Conservative)\n" : "") + "---\n");
        var params = SkillParamParser.parse(skill);
        var router = mock(AbstractGraphConfig.class, CALLS_REAL_METHODS);
        var result = router.paramRouterFromParams(new OverAllState(Map.of("turn.locale", locale)), "wealthRecommend", params);
        assertThat(result.get("_question")).isEqualTo(expected);
        assertThat(result.get("_paramName")).isEqualTo("ASK_RISK_LEVEL");
        assertThat(params.get(0).getEnumValues()).containsExactly("激进", "稳健", "保守");
    }
    @Test void englishExtractionFrameworkKeepsOriginalMachineValuesAndUserMessage() {
        var params = SkillParamParser.parse(Path.of("skills/wealth/domain/wealth-recommend/SKILL.md"));
        var router = mock(AbstractGraphConfig.class, CALLS_REAL_METHODS);
        try {
            com.mobileagent.app.i18n.TurnContext.bindCurrent(new com.mobileagent.app.i18n.TurnContext.Frozen("extract", "en-US", null));
            var prompt = AbstractGraphConfig.toExtractPrompt(router.buildExtractPromptFromParams("原始中文事实", params), "原始中文事实");
            assertThat(prompt.getSystemMessage().getText()).startsWith("You extract parameters").contains("激进", "稳健", "保守");
            assertThat(prompt.getUserMessage().getText()).isEqualTo("原始中文事实");
            assertThat(prompt.getSystemMessage().getText()).doesNotContain("User input: 原始中文事实");
        } finally {com.mobileagent.app.i18n.TurnContext.bindCurrent(null);}
    }
}
