package com.mobileagent.app.skill;

import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SkillRegistryLayoutTest {

    @Test
    void domainAndTransactionSkillsUseSeparateSpecCompliantRegistries() {
        FileSystemSkillRegistry bill = registry("skills/bill");
        FileSystemSkillRegistry wealth = registry("skills/wealth/domain");
        FileSystemSkillRegistry purchase = registry("skills/wealth/FUND_PURCHASE");

        assertThat(names(bill)).containsExactly("account-asset-analysis");
        assertThat(names(wealth)).containsExactlyInAnyOrder(
                "wealth-market-insight", "wealth-planning-report", "wealth-recommend");
        assertThat(names(purchase)).containsExactlyInAnyOrder(
                "assembly", "confirmation", "eligibility", "verification");

        assertThat(names(bill)).allMatch(SkillRegistryLayoutTest::isSpecCompliant);
        assertThat(names(wealth)).allMatch(SkillRegistryLayoutTest::isSpecCompliant);
        assertThat(names(purchase)).allMatch(SkillRegistryLayoutTest::isSpecCompliant);
    }

    private static FileSystemSkillRegistry registry(String directory) {
        return FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(directory)
                .build();
    }

    private static List<String> names(FileSystemSkillRegistry registry) {
        return registry.listAll().stream().map(SkillMetadata::getName).toList();
    }

    private static boolean isSpecCompliant(String name) {
        return name.matches("[a-z0-9]+(?:-[a-z0-9]+)*");
    }
}
