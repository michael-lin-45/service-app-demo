package com.mobileagent.app.router.domain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 能力声明契约：真实 {@code application.yml} 里账户查询意图只能声明真实可提供的字段；
 * 总资产/持仓保留为「可识别但不可提供」，仍能命中意图并如实回答未接入。
 */
class AccountCapabilityDeclarationTest {

    private static Map<String, Object> intent(String name) throws Exception {
        Path yml = Path.of("config/bank-routing-registry.yml");
        try (InputStream in = Files.newInputStream(yml)) {
            Map<String, Object> root = new Yaml().load(in);
            @SuppressWarnings("unchecked")
            Map<String, Object> routing = (Map<String, Object>) root.get("routing");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> intents = (List<Map<String, Object>>) routing.get("intents");
            return intents.stream()
                    .filter(item -> name.equals(item.get("name")))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("intent not found: " + name));
        }
    }

    @Test
    void accountQueryDeclaresOnlyAvailableFieldsAndKeepsUnavailableRecognizable() throws Exception {
        Map<String, Object> accountQuery = intent("BILL_ACCOUNT_QUERY");

        assertThat((List<String>) accountQuery.get("provides-fields"))
                .containsExactly("余额", "可用余额", "剩余金额", "账户余额", "账户可用余额",
                        "account balance", "available balance", "remaining amount");
        assertThat((List<String>) accountQuery.get("unavailable-fields"))
                .containsExactly("总资产", "持仓", "冻结余额", "冻结金额",
                        "total assets", "holdings", "frozen balance", "frozen amount");
        assertThat((String) accountQuery.get("scope"))
                .as("仍需识别持仓/总资产意图，命中时如实回答未接入")
                .contains("持仓")
                .contains("总资产")
                .contains("不得用余额顶替");
        System.out.println("[verified] BILL_ACCOUNT_QUERY provides-fields=" + accountQuery.get("provides-fields")
                + " unavailable-fields=" + accountQuery.get("unavailable-fields"));
    }

    @Test
    void assetAnalysisNoLongerClaimsPrerequisiteSupplyOfAssetsAndHoldings() throws Exception {
        String scope = (String) intent("ACCOUNT_ASSET_ANALYSIS").get("scope");

        assertThat(scope)
                .contains("只提供可用余额")
                .contains("未接入")
                .doesNotContain("已提供近3个月收支概况和资产持仓数据");
        System.out.println("[verified] ACCOUNT_ASSET_ANALYSIS scope=" + scope);
    }
}
