package com.mobileagent.app.i18n;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** F17：英文意图/域目录只本地化描述文本，机器标识不变；中文文本逐字保留；缺英文条目回落原文。 */
class IntentCatalogTextTest {

    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uf900-\\ufaff]");

    private static SubGraphConfigProps purchase() {
        SubGraphConfigProps intent = new SubGraphConfigProps();
        intent.setName("WEALTH_PURCHASE");
        intent.setDomain("WEALTH");
        intent.setIntentType("OPERATION");
        intent.setDescription("购买理财产品");
        intent.setScope("理财产品的购买操作；关键词：买/购买/申购/买入");
        intent.setPrerequisites(List.of("BILL_ACCOUNT_QUERY"));
        return intent;
    }

    @Test
    void englishListKeepsIdentifiersAndHasNoChinese() {
        String english = IntentCatalogText.plannerIntentList(List.of(purchase()), true);

        assertThat(english)
            .contains("domain: WEALTH")
            .contains("intent: WEALTH_PURCHASE")
            .contains("type: OPERATION")
            .contains("description: Purchase a wealth product");
        assertThat(CJK.matcher(english).find()).isFalse();
    }

    @Test
    void chineseListStaysVerbatim() {
        String chinese = IntentCatalogText.plannerIntentList(List.of(purchase()), false);

        assertThat(chinese).isEqualTo(
            "- 域: WEALTH, 意图: WEALTH_PURCHASE, 类型: OPERATION, 说明: 购买理财产品, "
                + "适用场景: 理财产品的购买操作；关键词：买/购买/申购/买入\n");
    }

    @Test
    void prerequisitesOnlyRenderedForSkillAndWhenRequested() {
        SubGraphConfigProps skill = purchase();
        skill.setName("WEALTH_PLANNING_REPORT");
        skill.setIntentType("SKILL");
        skill.setDescription("理财规划报告");
        skill.setScope("综合前序分析生成理财规划报告");

        String withPrerequisites = IntentCatalogText.plannerIntentList(List.of(skill), true);
        assertThat(withPrerequisites).contains("prerequisites: BILL_ACCOUNT_QUERY");

        String without = IntentCatalogText.plannerIntentList(List.of(skill), true, false);
        assertThat(without).doesNotContain("prerequisites");
        assertThat(CJK.matcher(without).find()).isFalse();
    }

    @Test
    void missingEnglishEntryFallsBackToSourceText() {
        SubGraphConfigProps intent = purchase();
        intent.setName("UNREGISTERED_TEST_INTENT");

        String english = IntentCatalogText.plannerIntentList(List.of(intent), true);

        assertThat(english).contains("购买理财产品");
        assertThat(english).contains("intent: UNREGISTERED_TEST_INTENT");
    }

    @Test
    void domainListSkipsEmptyDescriptionsAndLocalizesText() {
        Map<String, SubGraphProperties.DomainProps> domains = new LinkedHashMap<>();
        SubGraphProperties.DomainProps wealth = new SubGraphProperties.DomainProps();
        wealth.setDescription("理财 — 产品咨询与购买、风险评估、组合推荐、理财规划报告");
        domains.put("WEALTH", wealth);
        SubGraphProperties.DomainProps unsupported = new SubGraphProperties.DomainProps();
        domains.put("UNSUPPORTED", unsupported);

        String english = IntentCatalogText.domainDescriptionList(domains, true);
        assertThat(english).isEqualTo(
            "- WEALTH: Wealth — product consultation and purchase, risk assessment, "
                + "portfolio recommendations, wealth planning reports\n");
        assertThat(CJK.matcher(english).find()).isFalse();

        String chinese = IntentCatalogText.domainDescriptionList(domains, false);
        assertThat(chinese).isEqualTo("- WEALTH: 理财 — 产品咨询与购买、风险评估、组合推荐、理财规划报告\n");
    }
}
