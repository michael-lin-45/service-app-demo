package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.mock.ProductCatalog;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RecommendationFocusFactTest {
    private final MockBankingService service = new MockBankingService();

    @Test void chineseRecommendationCarriesCatalogCodeSoIdentityCanBeCited() {
        String chinese = service.wealthFilter("稳健", "全部", "新能源", "zh-CN").message();
        assertThat(chinese).contains("产品代码 WL-XNY-WJ", "产品代码 JJ-XNY-WJ");
        assertThat(ProductReferences.references(chinese)).contains("WL-XNY-WJ", "JJ-XNY-WJ");
    }

    @Test void unspecifiedTypeUsesDedicatedThemeProducts() {
        String chinese = service.wealthFilter("稳健", "全部", "新能源", "zh-CN").message();
        String english = service.wealthFilter("稳健", "全部", "新能源", "en-US").message();
        assertThat(chinese).contains("新能源稳健理财", "新能源稳健债基");
        assertThat(chinese).doesNotContain("稳利宝稳健版", "汇添富稳健债券", "优选理财组合A");
        assertThat(english).contains("Code WL-XNY-WJ", "Code JJ-XNY-WJ", "Catalog focus New Energy");
        assertThat(english).doesNotContain("No dedicated products matching");
    }

    @Test void aggressiveNewEnergyWithoutTypeExcludesGeneralTrio() {
        String chinese = service.wealthFilter("激进", "全部", "新能源", "zh-CN").message();
        assertThat(chinese).contains("新能源主题理财", "新能源进取基金", "新能源龙头股");
        assertThat(chinese).doesNotContain("天天利进取版", "汇添富精选混合");
    }

    @Test void unspecifiedFocusKeepsGeneralAlternatives() {
        String chinese = service.wealthFilter("激进", "全部", "全部", "zh-CN").message();
        assertThat(chinese).contains("天天利进取版", "汇添富精选混合", "成长优选基金");
        assertThat(chinese).doesNotContain("新能源主题理财");
    }

    @Test void focusWithoutDedicatedProductsKeepsGeneralAlternatives() {
        String english = service.wealthFilter("稳健", "全部", "医疗", "en-US").message();
        assertThat(english).contains(
                "No dedicated products matching the requested focus (Healthcare) are present in this result.",
                "Code WLB-WJ", "Code HTF-WJ");
        // 稳健档只出 R2 默认两款：优选理财组合A 是 R3，不得出现在稳健推荐里。
        assertThat(english).doesNotContain("YX-A");
    }

    @Test void conservativeAndBalancedBandsNeverRecommendAboveTheirCeiling() {
        for (String risk : java.util.List.of("保守", "稳健")) {
            int ceiling = "保守".equals(risk) ? 1 : 2;
            for (String type : java.util.List.of("全部", "理财", "基金", "股票", "保险", "黄金")) {
                for (String area : java.util.List.of("全部", "科技", "新能源")) {
                    String message = service.wealthFilter(risk, type, area, "zh-CN").message();
                    for (String code : ProductReferences.references(message)) {
                        var p = ProductCatalog.find(code).orElseThrow();
                        int rank = p.riskLevel().charAt(1) - '0';
                        assertThat(rank)
                                .as("risk=%s, type=%s, area=%s 推出了超出上限的产品 %s(%s)",
                                        risk, type, area, p.name(), p.riskLevel())
                                .isLessThanOrEqualTo(ceiling);
                    }
                }
            }
        }
    }

    @Test void actualThemeProductDoesNotGetFalseNoMatchWarning() {
        var product = ProductCatalog.all().stream().filter(p -> "新能源".equals(p.focus())).findFirst().orElseThrow();
        String english = RecommendationProjector.project("- " + product.name() + ": data", "稳健", "全部", "新能源");
        assertThat(english).contains("Catalog focus New Energy", product.code()).doesNotContain("No dedicated products matching");
    }
}
