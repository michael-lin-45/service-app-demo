package com.mobileagent.app.skill;

import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.mobileagent.app.i18n.TurnContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** F16：read_skill 按请求级 locale 读取 SKILL.en.md；中文逐字不变；英文技能描述本地化。 */
class LocaleAwareSkillRegistryTest {

    @AfterEach
    void clearTurn() {
        TurnContext.bindCurrent(null);
    }

    @Test
    void englishTurnReadsEnglishVariantAndChineseTurnKeepsSource() throws Exception {
        var delegate = registry("skills/wealth/domain");
        var localeAware = new LocaleAwareSkillRegistry(delegate);

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        String english = localeAware.readSkillContent("wealth-recommend");
        assertThat(english).contains("Personalized Wealth Recommendation Skill");
        assertThat(cjkCount(english)).isZero();

        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));
        String chinese = localeAware.readSkillContent("wealth-recommend");
        assertThat(chinese).contains("个性化理财推荐技能");
        assertThat(chinese).isEqualTo(delegate.readSkillContent("wealth-recommend"));
    }

    @Test
    void englishTurnReadsMarketInsightVariantAndChineseTurnKeepsSource() throws Exception {
        var delegate = registry("skills/wealth/domain");
        var localeAware = new LocaleAwareSkillRegistry(delegate);

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        String english = localeAware.readSkillContent("wealth-market-insight");
        assertThat(english).contains("Market Insight Skill");
        assertThat(cjkCount(english)).isZero();

        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));
        String chinese = localeAware.readSkillContent("wealth-market-insight");
        assertThat(chinese).contains("市场行情洞察技能");
        assertThat(chinese).isEqualTo(delegate.readSkillContent("wealth-market-insight"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"eligibility", "assembly", "verification"})
    void purchaseVariantsKeepScriptActionsAndLocalizeContent(String name) throws Exception {
        var delegate = registry("skills/wealth/FUND_PURCHASE");
        var localeAware = new LocaleAwareSkillRegistry(delegate);

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        String english = localeAware.readSkillContent(name);
        String description = localeAware.listAll().stream()
                .filter(skill -> name.equals(skill.getName())).findFirst().orElseThrow().getDescription();
        assertThat(english.lines().toList()).contains("name: " + name, "description: " + description);
        assertThat(cjkCount(english)).isZero();

        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));
        String chinese = localeAware.readSkillContent(name);
        assertThat(chinese).isEqualTo(delegate.readSkillContent(name));

        Pattern machineValues = Pattern.compile("--action [a-z_]+|ASK_[A-Z_]+");
        var expected = machineValues.matcher(chinese).results().map(match -> match.group()).toList();
        assertThat(expected).isNotEmpty();
        assertThat(machineValues.matcher(english).results().map(match -> match.group()).toList())
                .containsExactlyElementsOf(expected);
    }

    @Test
    void englishTurnReadsPlanningReportVariant() throws Exception {
        var localeAware = new LocaleAwareSkillRegistry(registry("skills/wealth/domain"));

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        String english = localeAware.readSkillContent("wealth-planning-report");

        assertThat(english).contains("Wealth Planning Report Skill");
        assertThat(cjkCount(english)).isZero();
    }

    @Test
    void englishTurnLocalisesSkillDescriptionsAndKeepsChineseTurnVerbatim() {
        var delegate = registry("skills/bill");
        var localeAware = new LocaleAwareSkillRegistry(delegate);

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        List<SkillMetadata> english = localeAware.listAll();
        assertThat(english).hasSize(1);
        assertThat(english.get(0).getDescription()).contains("account asset allocation");
        assertThat(cjkCount(english.get(0).getDescription())).isZero();

        TurnContext.bindCurrent(new TurnContext.Frozen("t-zh", "zh-CN", null));
        List<SkillMetadata> chinese = localeAware.listAll();
        assertThat(chinese.get(0).getDescription())
                .isEqualTo(delegate.listAll().get(0).getDescription())
                .contains("综合分析用户账户资产配置");
    }

    @Test
    void unknownSkillKeepsSourceWhenEnglishVariantIsAbsent(@TempDir Path skills) throws Exception {
        Path skill = Files.createDirectory(skills.resolve("source-only"));
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: source-only\ndescription: 中文描述\n---\n# 中文正文\n");
        var localeAware = new LocaleAwareSkillRegistry(registry(skills.toString()));

        TurnContext.bindCurrent(new TurnContext.Frozen("t-en", "en-US", null));
        assertThat(localeAware.listAll()).extracting(SkillMetadata::getDescription).containsExactly("中文描述");
        assertThat(localeAware.readSkillContent("source-only")).contains("中文正文");
    }

    private static FileSystemSkillRegistry registry(String directory) {
        return FileSystemSkillRegistry.builder().projectSkillsDirectory(directory).build();
    }

    private static int cjkCount(String text) {
        return text == null ? 0 : (int) text.codePoints()
                .filter(cp -> (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0xF900 && cp <= 0xFAFF))
                .count();
    }
}
