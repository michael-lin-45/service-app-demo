package com.mobileagent.app.skill;

import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** F11：请求级 locale 选择 SKILL.en.md；缺失回落 SKILL.md；中文源文本不动。 */
class SkillContentLoaderTest {

    @Test
    void englishLoadPrefersEnglishVariantAndChineseLoadKeepsSource() throws Exception {
        var wealth = registry("skills/wealth/domain");
        var recommend = wealth.get("wealth-recommend").orElseThrow();

        String english = SkillContentLoader.load(recommend, true);
        assertThat(english).contains("Personalized Wealth Recommendation Skill");
        assertThat(cjkCount(english)).isZero();

        String chinese = SkillContentLoader.load(recommend, false);
        assertThat(chinese).contains("个性化理财推荐技能", "工作流程", "禁止推荐超出用户风险等级的产品");
        assertThat(chinese).doesNotContain("Personalized Wealth Recommendation Skill");
    }

    @Test
    void purchaseConfirmationHasEnglishVariantWithoutChinese() throws Exception {
        var purchase = registry("skills/wealth/FUND_PURCHASE");
        String english = SkillContentLoader.load(purchase.get("confirmation").orElseThrow(), true);

        assertThat(english).contains("Exact Confirmation", "execute_script_stateful", "ASK_CONFIRM");
        assertThat(cjkCount(english)).isZero();
    }

    @Test
    void marketInsightHasEnglishVariantWithoutChinese() throws Exception {
        var wealth = registry("skills/wealth/domain");
        var market = wealth.get("wealth-market-insight").orElseThrow();

        String english = SkillContentLoader.load(market, true);
        assertThat(english).contains("Market Insight Skill", "python scripts/seed/market_insight.py");
        assertThat(cjkCount(english)).isZero();

        String chinese = SkillContentLoader.load(market, false);
        assertThat(chinese).contains("市场行情洞察技能", "工作流程", "禁止不调 execute_script 就编造行情数据");
        String source = java.nio.file.Files.readString(
                java.nio.file.Path.of("skills/wealth/domain/wealth-market-insight/SKILL.md"));
        assertThat(chinese.strip()).isEqualTo(bodyWithoutFrontMatter(source));
        String variant = java.nio.file.Files.readString(
                java.nio.file.Path.of("skills/wealth/domain/wealth-market-insight/SKILL.en.md"));
        // The sibling variant is returned verbatim (frontmatter included); the source body is frontmatter-free.
        assertThat(english.strip()).isEqualTo(variant.strip());
    }

    @Test
    void englishRequestWithoutVariantFallsBackToSourceSkill(@TempDir Path skills) throws Exception {
        Path skill = Files.createDirectory(skills.resolve("source-only"));
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: source-only\ndescription: 中文描述\n---\n# 中文正文\n");
        var metadata = registry(skills.toString()).get("source-only").orElseThrow();
        String english = SkillContentLoader.load(metadata, true);

        assertThat(english).isEqualTo(SkillContentLoader.load(metadata, false)).contains("中文正文");
    }

    @Test
    void nullMetadataLoadsNothing() throws Exception {
        assertThat(SkillContentLoader.load(null, true)).isNull();
        assertThat(SkillContentLoader.load(null, false)).isNull();
    }

    @Test
    void pathLoadPrefersSiblingEnglishVariant() throws Exception {
        var skillFile = java.nio.file.Path.of("skills/wealth/domain/wealth-recommend/SKILL.md");

        String english = SkillContentLoader.loadFromPath(skillFile, true);
        assertThat(english).contains("Personalized Wealth Recommendation Skill");
        assertThat(cjkCount(english)).isZero();

        assertThat(SkillContentLoader.loadFromPath(skillFile, false))
                .contains("个性化理财推荐技能");
    }

    private static FileSystemSkillRegistry registry(String directory) {
        return FileSystemSkillRegistry.builder().projectSkillsDirectory(directory).build();
    }

    private static int cjkCount(String text) {
        return (int) text.codePoints().filter(cp -> cp >= 0x4E00 && cp <= 0x9FFF).count();
    }

    /** Source file body without the YAML frontmatter block (the loader strips it). */
    private static String bodyWithoutFrontMatter(String text) {
        String body = text.strip();
        if (body.startsWith("---")) {
            int end = body.indexOf("\n---", 3);
            if (end > 0) {
                body = body.substring(end + 4).strip();
            }
        }
        return body;
    }
}
