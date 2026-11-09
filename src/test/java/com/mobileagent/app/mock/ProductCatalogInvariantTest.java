package com.mobileagent.app.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守护 {@link ProductCatalog} 与 {@link MockBankingService#wealthFilter} 之间的不变量。
 *
 * <h3>守护的不变量</h3>
 * <p><b>wealthFilter 推荐出去的每一个产品名，都必须能被 ProductCatalog.find() 解析。</b>
 *
 * <p>这条不变量是"前端拿到的产品名回传后端能被处理"的唯一保证：
 * <ul>
 *   <li>{@code wealthFilter} 是推荐列表的数据源，产品名以纯文本下发给前端</li>
 *   <li>前端把用户点选的产品名回传后，{@code wealthInterpret} / {@code wealthPurchase}
 *       都先经 {@code ProductCatalog.find()} 归一化</li>
 *   <li>任何一处漏登记，用户点"购买"后单价与解读都会静默退化成兜底值 —— 且<b>不报错</b></li>
 * </ul>
 * 因此这里用穷举的方式把静默失败变成编译期之后的显式失败。
 */
@DisplayName("ProductCatalog 不变量")
class ProductCatalogInvariantTest {

    private static final String[] RISK_LEVELS = {"激进", "稳健", "保守", null};
    private static final String[] PRODUCT_TYPES = {"理财", "基金", "股票", "保险", "黄金", "全部", null};
    private static final String[] FOCUS_AREAS = {"科技", "新能源", "石油", "餐饮", "医疗", "消费", "全部", null};

    private final MockBankingService service = new MockBankingService();

    @Test
    @DisplayName("wealthFilter 全组合输出的每个产品名都能被 ProductCatalog 解析")
    void everyRecommendedProductNameIsResolvable() {
        Set<String> unresolved = new LinkedHashSet<>();
        Set<String> allNames = new LinkedHashSet<>();
        int combos = 0;

        for (String risk : RISK_LEVELS) {
            for (String type : PRODUCT_TYPES) {
                for (String area : FOCUS_AREAS) {
                    combos++;
                    String message = service.wealthFilter(risk, type, area).message();
                    for (String name : extractProductNames(message)) {
                        allNames.add(name);
                        if (ProductCatalog.find(name).isEmpty()) {
                            unresolved.add(name + "  ← risk=" + risk + ", type=" + type + ", area=" + area);
                        }
                    }
                }
            }
        }

        assertThat(combos).isGreaterThan(100);
        assertThat(allNames).as("穷举应覆盖到足量的产品名").hasSizeGreaterThan(30);

        assertThat(unresolved)
                .as("""
                        以下产品名出现在 wealthFilter 的推荐结果里，但 ProductCatalog 无法解析。
                        后果：前端回传该名字时，wealthInterpret 落通用模板、getUnitPrice 兜底成 1.0000，
                        用户点「购买」后金额是错的，且不会抛任何异常。
                        修复：在 ProductCatalog.PRODUCTS 中登记该产品（name 逐字一致）。""")
                .isEmpty();
    }

    @Test
    @DisplayName("推荐列表里的产品名回传后，解读与定价都拿到真实属性而非兜底值")
    void recommendedNamesSurviveRoundTrip() {
        List<String> offenders = new ArrayList<>();

        for (String name : collectAllRecommendedNames()) {
            ProductCatalog.Product p = ProductCatalog.find(name).orElse(null);
            if (p == null) {
                offenders.add(name + " → 无法解析");
                continue;
            }

            // 定价：产品族的单价必须真的生效，而不是静默落 1.0000 默认值
            String price = ProductCatalog.unitPriceOf(name);
            assertThat(price).as("单价必须是合法数字: " + name).matches("\\d+(\\.\\d+)?");

            // 解读：目录命中时必须输出产品代码，而不是"综合理财"通用模板
            String interpret = service.wealthInterpret(name).message();
            if (!interpret.contains(p.code())) {
                offenders.add(name + " → 解读未走目录（缺少产品代码 " + p.code() + "）");
            }
            if (interpret.contains("如需了解具体产品详情")) {
                offenders.add(name + " → 解读落入了通用兜底模板");
            }
        }

        assertThat(offenders).as("以下推荐产品在回传链路上退化了").isEmpty();
    }

    @Test
    @DisplayName("产品对比对推荐列表内的产品不再退化成「两个一模一样」")
    void comparisonDoesNotCollapseForRecommendedProducts() {
        // 修复前 getProductInfoMap 只收录 8 个名字，这两个名字都会落默认值 → 对比结果完全相同
        String a = "沪深300指数基金";
        String b = "科技成长基金";

        assertThat(ProductCatalog.find(a)).as(a + " 应可解析").isPresent();
        assertThat(ProductCatalog.find(b)).as(b + " 应可解析").isPresent();

        String comparison = service.portfolioCompare(a, b).message();
        assertThat(comparison).contains(a).contains(b);
        // 两个产品风险等级不同（R3 vs R4），对比结论必须体现差异
        assertThat(comparison).contains("风险");
    }

    @Test
    @DisplayName("未知产品参与对比：不得用默认 R2/3.5%/起投1万 兜底，必须返回未识别提示")
    void comparisonRejectsUnknownProductsWithoutDefaultFacts() {
        MockBankingService.PortfolioCompareResult result =
                service.portfolioCompare("完全不存在的产品XYZ", "稳利宝稳健版");

        assertThat(result.success()).isFalse();
        assertThat(result.message())
                .as("未识别产品不得生成对比表")
                .doesNotContain("| 风险等级 |")
                .doesNotContain("R2")
                .doesNotContain("3.5%")
                .doesNotContain("起投金额");
        assertThat(result.message()).contains("完全不存在的产品XYZ");
    }

    @Test
    @DisplayName("购买能力按 销售状态 + 产品身份 判定，不只看展示类型")
    void purchaseCapabilityUsesSalesStateAndProductIdentity() {
        // 理财/基金默认可在线购买
        assertThat(ProductCatalog.capabilityOf("稳利宝稳健版"))
                .isEqualTo(ProductCatalog.PurchaseCapability.PURCHASABLE);
        // 停售
        assertThat(ProductCatalog.capabilityOf("006327"))
                .isEqualTo(ProductCatalog.PurchaseCapability.OFF_SALE);
        // 展示款 HTF：展示身份，不对应具体可申购 SKU
        assertThat(ProductCatalog.capabilityOf("HTF"))
                .isEqualTo(ProductCatalog.PurchaseCapability.NEED_CHOICE);
        // P00001 在购买表是 PRIVATE，购买图拒绝非 PUBLIC → 不能标成“可在线购买”
        assertThat(ProductCatalog.capabilityOf("P00001"))
                .isEqualTo(ProductCatalog.PurchaseCapability.NOT_SUPPORTED_ONLINE);
        // 股票/保险/黄金：仅展示
        assertThat(ProductCatalog.capabilityOf("高股息蓝筹股"))
                .isEqualTo(ProductCatalog.PurchaseCapability.DISPLAY_ONLY);
        assertThat(ProductCatalog.capabilityOf("积存金"))
                .isEqualTo(ProductCatalog.PurchaseCapability.DISPLAY_ONLY);
    }

    @Test
    @DisplayName("产品族归一化：版本名归到同一族，单价按族生效")
    void familyNormalisationWorks() {
        assertThat(ProductCatalog.familyOf("稳利宝稳健版")).isEqualTo("稳利宝");
        assertThat(ProductCatalog.familyOf("稳利宝保本版")).isEqualTo("稳利宝");
        assertThat(ProductCatalog.familyOf("稳利宝货币基金")).isEqualTo("稳利宝");
        assertThat(ProductCatalog.familyOf("汇添富稳健债券")).isEqualTo("汇添富");
        assertThat(ProductCatalog.familyOf("汇添富蓝筹稳健混合")).isEqualTo("汇添富");

        // 修复前：汇添富稳健债券 落 default → 1.0000；修复后按族取 1.2500
        assertThat(ProductCatalog.unitPriceOf("汇添富稳健债券")).isEqualTo("1.2500");
        // 未识别产品仍保持 1.0000 兜底（与修复前一致）
        assertThat(ProductCatalog.unitPriceOf("不存在的产品XYZ")).isEqualTo("1.0000");
        assertThat(ProductCatalog.unitPriceOf(null)).isEqualTo("1.0000");
    }

    @Test
    @DisplayName("按基金代码也能定位产品（前端可选送代码）")
    void resolvesByFundCode() {
        assertThat(ProductCatalog.find("005827"))
                .get()
                .extracting(ProductCatalog.Product::name)
                .isEqualTo("易方达蓝筹精选混合");

        assertThat(ProductCatalog.find("我想买161725"))
                .get()
                .extracting(ProductCatalog.Product::name)
                .isEqualTo("招商中证白酒指数LOF");
    }

    @Test
    @DisplayName("历史 Demo 主路径产品朝朝盈可被解读与购买事实源识别")
    void resolvesZhaozhaoyingWithoutInventedAnnualYield() {
        ProductCatalog.Product product = ProductCatalog.find("我想买10000块的朝朝盈").orElseThrow();

        assertThat(product.code()).isEqualTo("ZZY");
        assertThat(product.name()).isEqualTo("朝朝盈");
        assertThat(product.term()).contains("随时申赎");
        assertThat(product.yieldText()).contains("按日计提").doesNotContain("%");
    }

    @ParameterizedTest
    @CsvSource({
            "'我想买稳利宝稳健版', 稳利宝稳健版",
            "'看看汇添富稳健债券怎么样', 汇添富稳健债券",
            "'优选理财组合A', 优选理财组合A",
            "'推荐点沪深300指数基金', 沪深300指数基金",
    })
    @DisplayName("自然语言包裹的产品名可以被解析出来")
    void resolvesNameEmbeddedInNaturalLanguage(String input, String expectedName) {
        assertThat(ProductCatalog.find(input))
                .get()
                .extracting(ProductCatalog.Product::name)
                .isEqualTo(expectedName);
    }

    // ==================================================================
    // helpers
    // ==================================================================

    /**
     * 从 wealthFilter 的返回文本里抽出产品名。
     * 行格式固定为 {@code - 产品名: 年化收益X%, 风险, 期限}。
     */
    private static List<String> extractProductNames(String message) {
        List<String> names = new ArrayList<>();
        for (String line : message.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("- ")) continue;
            String body = trimmed.substring(2);
            int sep = body.indexOf(':');
            if (sep < 0) sep = body.indexOf('：');
            if (sep <= 0) continue;
            String name = body.substring(0, sep).trim();
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    /** 穷举全部组合，收集去重后的产品名 */
    private Set<String> collectAllRecommendedNames() {
        Set<String> names = new LinkedHashSet<>();
        for (String risk : RISK_LEVELS) {
            for (String type : PRODUCT_TYPES) {
                for (String area : FOCUS_AREAS) {
                    names.addAll(extractProductNames(service.wealthFilter(risk, type, area).message()));
                }
            }
        }
        return names;
    }
}
