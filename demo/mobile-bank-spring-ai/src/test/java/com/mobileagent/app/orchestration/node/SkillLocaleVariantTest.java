package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.model.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** F11/F12：英文轮注入 SKILL.en.md 与英文骨架；中文轮保持原文方法论文本。 */
class SkillLocaleVariantTest {

    private StepInputEnricher enricher(SkillRegistry registry) {
        var config = mock(SubGraphProperties.SubGraphConfigProps.class);
        when(config.getName()).thenReturn("WEALTH_RECOMMEND");
        when(config.getSkillName()).thenReturn("wealth-recommend");
        var routing = mock(SubGraphProperties.class);
        when(routing.getIntents()).thenReturn(List.of(config));
        return new StepInputEnricher(null, null, new OrchestrationProperties(), routing, Map.of("WEALTH", registry));
    }

    private StepInputEnricher realEnricher() {
        return enricher(FileSystemSkillRegistry.builder()
                .projectSkillsDirectory("skills/wealth/domain")
                .build());
    }

    private OrchestrationStep step() {
        var step = new OrchestrationStep();
        step.setDomain("WEALTH");
        step.setIntent("WEALTH_RECOMMEND");
        step.setStepType(StepType.SKILL);
        return step;
    }

    @Test
    void englishSessionInjectsEnglishSkillVariantWithoutChineseSkeleton() {
        String prompt = realEnricher().buildSkillInstruction(
                new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "en-US")), step());

        assertThat(prompt).contains("Personalized Wealth Recommendation Skill",
                "[SKILL Execution Instruction]", "Skill Methodology START", "Skill Methodology END");
        assertThat(cjkCount(prompt)).isZero();
        assertThat(prompt).doesNotContain("SKILL执行指令", "技能方法论");
    }

    @Test
    void chineseSessionKeepsOriginalChineseSkillAndSkeleton() {
        String prompt = realEnricher().buildSkillInstruction(
                new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "zh-CN")), step());

        assertThat(prompt).contains("【SKILL执行指令】", "个性化理财推荐技能",
                "技能方法论 START", "禁止推荐超出用户风险等级的产品");
        assertThat(prompt).doesNotContain("[SKILL Execution Instruction]", "Personalized Wealth Recommendation Skill");
    }

    @Test
    void englishFallbackSkeletonHasNoChineseWhenMethodologyCannotBeLoaded() {
        var registry = mock(SkillRegistry.class);
        var metadata = mock(SkillMetadata.class);
        when(metadata.getSkillPath()).thenReturn(null);
        when(metadata.getFullContent()).thenReturn(null);
        when(registry.get("wealth-recommend")).thenReturn(Optional.of(metadata));
        String prompt = enricher(registry).buildSkillInstruction(
                new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "en-US")), step());

        assertThat(prompt).contains("[SKILL Execution Instruction]", "read_skill(\"wealth-recommend\")");
        assertThat(cjkCount(prompt)).isZero();
    }

    private static int cjkCount(String text) {
        return (int) text.codePoints().filter(cp -> cp >= 0x4E00 && cp <= 0x9FFF).count();
    }
}
