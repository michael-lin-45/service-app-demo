package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class BankRoutingConfigurationTest {
    @Test void bindsDomainAndIntentFromBankRegistry() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("bank-routing-test", Map.ofEntries(
                Map.entry("routing.domains.WEALTH.description", "理财"),
                Map.entry("routing.domains.WEALTH.keywords[0]", "基金"),
                Map.entry("routing.intents[0].name", "WEALTH_INTERPRET"),
                Map.entry("routing.intents[0].domain", "WEALTH"),
                Map.entry("routing.intents[0].graph-bean", "wealthInterpretGraph"),
                Map.entry("routing.intents[0].intent-type", "CONSULTATION"),
                Map.entry("routing.intents[0].description", "产品解读"),
                Map.entry("routing.intents[0].scope", "具体产品，类别知识不匹配"),
                Map.entry("routing.intents[0].provides-fields[0]", "风险等级"),
                Map.entry("routing.intents[0].unavailable-fields[0]", "收益承诺"))));
        var configuration = BankRoutingConfiguration.from(environment);
        assertEquals(Set.of("基金"), configuration.keywords.get("WEALTH"));
        assertEquals(Set.of("WEALTH_INTERPRET"), configuration.intents.get("WEALTH"));
        assertTrue(configuration.intentDescriptions.get("WEALTH_INTERPRET").contains("产品解读"));
        assertTrue(configuration.intentDescriptions.get("WEALTH_INTERPRET").contains("类别知识不匹配"));
        assertTrue(configuration.intentDescriptions.get("WEALTH_INTERPRET").contains("风险等级"));
        assertTrue(configuration.intentDescriptions.get("WEALTH_INTERPRET").contains("收益承诺"));
    }
    @Test void missingRegistryFailsInsteadOfInventingRoutingConfiguration() {
        assertThrows(IllegalStateException.class, () -> BankRoutingConfiguration.from(new StandardEnvironment()));
    }

    @Test void actualBankRegistryExcludesSkillOnlyAnalysisFromBillL1Candidates() throws Exception {
        var environment = new StandardEnvironment();
        var loader = new org.springframework.boot.env.YamlPropertySourceLoader();
        var registry = java.nio.file.Path.of("config/bank-routing-registry.yml");
        if (!java.nio.file.Files.isRegularFile(registry)) {
            registry = java.nio.file.Path.of("../../../mobile-bank-spring-ai/config/bank-routing-registry.yml");
        }
        for (var source : loader.load("shared-bank", new org.springframework.core.io.FileSystemResource(registry)))
            environment.getPropertySources().addFirst(source);
        var configuration = BankRoutingConfiguration.from(environment);
        assertEquals(Set.of("BILL_QUERY", "BILL_ACCOUNT_QUERY"), configuration.intents.get("BILL"));
        assertFalse(configuration.intentDescriptions.containsKey("ACCOUNT_ASSET_ANALYSIS"));
        assertTrue(configuration.intentDescriptions.get("BILL_ACCOUNT_QUERY").contains("可用余额"));
        assertTrue(configuration.intentDescriptions.get("BILL_ACCOUNT_QUERY").contains("不查流水明细"));
        assertTrue(configuration.intentDescriptions.get("BILL_QUERY").contains("具体时间段"));
    }
}
