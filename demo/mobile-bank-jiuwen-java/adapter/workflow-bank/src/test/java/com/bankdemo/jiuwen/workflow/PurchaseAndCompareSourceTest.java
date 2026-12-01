/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 缺陷A（推荐出来的产品买不到）与缺陷B（“对比这几款”无效果）的定向回归。
 *
 * <p>两条缺陷都落在“推荐候选源”与“下游受理能力”不同源：购买链原先不解析产品，
 * 对比能力则完全没有注册。这里锁定修复后的口径：购买前按推荐同源解析（稳定代码优先），
 * 对比与推荐同源取值，中英对比入口都可用。</p>
 *
 * <p>夹具用例全部由仓库内的原始 P10 夹具
 * {@code test/observability/fixtures/jiuwen_dual_stack_fixture.json} 派生，不另造数值；
 * 组件自造数据只用于目录侧状态矩阵。</p>
 */
class PurchaseAndCompareSourceTest {

    /** 原始 P10 夹具（原截图回归的唯一数值来源）。 */
    private static final Path REAL_FIXTURE = realFixture();

    @TempDir
    Path temporary;

    @AfterEach
    void clearSeamProperties() {
        System.clearProperty(P10BusinessFixture.ENABLED_PROPERTY);
        System.clearProperty(P10BusinessFixture.DATASET_PROPERTY);
        System.clearProperty(P10BusinessFixture.ROOT_PROPERTY);
    }

    /** 从模块目录向上找到仓库根，再定位原始夹具；找不到直接失败，不回退到自造数据。 */
    private static Path realFixture() {
        Path directory = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (directory != null) {
            Path candidate = directory.resolve("test/observability/fixtures/jiuwen_dual_stack_fixture.json");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            directory = directory.getParent();
        }
        throw new IllegalStateException("P10_FIXTURE_NOT_FOUND");
    }

    /** 把原始夹具的展示字段转成 P10 接缝数据集；数值原样搬运，不改写。 */
    private static String seamDatasetFromRealFixture() throws Exception {
        var source = new com.fasterxml.jackson.databind.ObjectMapper().readTree(Files.readString(REAL_FIXTURE));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var records = mapper.createObjectNode();
        var account = records.putObject("account");
        var sourceAccount = source.path("account");
        account.put("balance", sourceAccount.path("balance").asText());
        account.put("availableBalance", sourceAccount.path("availableBalance").asText());
        account.put("currency", sourceAccount.path("currency").asText());
        var products = records.putArray("products");
        source.path("products").forEach(product -> {
            var item = products.addObject();
            item.put("id", product.path("id").asText());
            item.put("name", product.path("name").asText());
            item.put("currency", product.path("currency").asText());
            item.put("minAmount", product.path("minAmount").asText());
            item.put("annualRatePct", product.path("annualRatePct").asText());
            item.put("risk", product.path("risk").asText());
        });
        var root = mapper.createObjectNode();
        root.put("expectationSource", "fixture");
        root.put("demoOnly", true);
        root.set("records", records);
        return mapper.writeValueAsString(root);
    }

    private void enableRealFixture() throws Exception {
        Path root = temporary.resolve("tmp").resolve("test");
        Path directory = root.resolve("p10-seam-" + System.nanoTime());
        Files.createDirectories(directory);
        Path dataset = directory.resolve("dataset.json");
        Files.writeString(dataset, seamDatasetFromRealFixture(), StandardCharsets.UTF_8);
        System.setProperty(P10BusinessFixture.ENABLED_PROPERTY, "true");
        System.setProperty(P10BusinessFixture.ROOT_PROPERTY, root.toString());
        System.setProperty(P10BusinessFixture.DATASET_PROPERTY, dataset.toString());
    }

    // ---- 目录侧状态矩阵（组件自造输入，不冒充原截图回归） ----

    @Test
    void catalogProductResolvesBeforeAnyAccountQuestion() {
        var resolution = BankWorkflowComponents.resolvePurchase("稳利宝");
        assertEquals(BankProductCatalog.PurchaseStatus.PURCHASABLE, resolution.status(), resolution.toString());
        assertEquals("稳利宝", resolution.product());
        assertEquals("WLB", resolution.code());
        assertTrue(resolution.minAmount().compareTo(new BigDecimal("10000")) >= 0, resolution.toString());
    }

    @Test
    void absentProductReturnsTheSameReadableTerminalAsSpring() {
        var resolution = BankWorkflowComponents.resolvePurchase("稳健增利A");
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_FOUND, resolution.status(), resolution.toString());
        assertEquals("未找到匹配的基金「稳健增利A」，请确认基金名称或代码后重试。", resolution.message());
    }

    @Test
    void offSaleFundIsRejectedWithReadableOffSaleOutcome() {
        var resolution = BankWorkflowComponents.resolvePurchase("已停售债券基金A");
        assertEquals(BankProductCatalog.PurchaseStatus.OFF_SALE, resolution.status(), resolution.toString());
        assertTrue(resolution.message().contains("暂停申购"), resolution.message());
    }

    @Test
    void displayOnlyCategoriesAreSeparatedFromNotFound() {
        var resolution = BankWorkflowComponents.resolvePurchase("科技龙头组合");
        assertEquals(BankProductCatalog.PurchaseStatus.DISPLAY_ONLY, resolution.status(), resolution.toString());
        assertTrue(resolution.message().contains("仅展示"), resolution.message());
        assertFalse(resolution.message().contains("未找到匹配"), resolution.message());
    }

    @Test
    void privateProductIsNotSupportedOnline() {
        var resolution = BankWorkflowComponents.resolvePurchase("高净值专享私募1号");
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_SUPPORTED_ONLINE, resolution.status(),
                resolution.toString());
        assertTrue(resolution.message().contains("私募"), resolution.message());
        assertTrue(resolution.message().contains("线下核验"), resolution.message());
    }

    @Test
    void displayWrapperAsksForAConcreteProductInsteadOfPickingOne() {
        var resolution = BankWorkflowComponents.resolvePurchase("汇添富");
        assertEquals(BankProductCatalog.PurchaseStatus.NEED_CHOICE, resolution.status(), resolution.toString());
        assertEquals(3, resolution.choices().size(), resolution.toString());
        assertTrue(resolution.message().contains("请选择具体产品"), resolution.message());
    }

    @Test
    void ambiguousPartialNameAsksForChoiceInsteadOfPickingOne() {
        var resolution = BankWorkflowComponents.resolvePurchase("科技稳健");
        assertEquals(BankProductCatalog.PurchaseStatus.NEED_CHOICE, resolution.status(), resolution.toString());
        assertTrue(resolution.choices().size() > 1, resolution.toString());
        assertTrue(resolution.message().contains("匹配到多只产品"), resolution.message());
    }

    @Test
    void stableCodeWinsOverAConflictingDisplayName() {
        var resolution = BankWorkflowComponents.resolvePurchase("稳健增利A", "WLB-WJ");
        assertEquals(BankProductCatalog.PurchaseStatus.PURCHASABLE, resolution.status(), resolution.toString());
        assertEquals("稳利宝稳健版", resolution.product(), resolution.toString());
        assertEquals("WLB-WJ", resolution.code(), resolution.toString());
    }

    @Test
    void unknownStableCodeIsNotFoundAndDoesNotFallBackSilently() {
        var resolution = BankWorkflowComponents.resolvePurchase("稳利宝", "NOT-A-CODE");
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_FOUND, resolution.status(), resolution.toString());
        assertTrue(resolution.message().contains("产品代码"), resolution.message());
    }

    @Test
    void belowMinimumIsItsOwnStatusWithReadableMessage() {
        var purchasable = BankWorkflowComponents.resolvePurchase("稳利宝稳健版");
        var below = BankWorkflowComponents.applyAmount(purchasable, "3000");
        assertEquals(BankProductCatalog.PurchaseStatus.BELOW_MIN, below.status(), below.toString());
        assertTrue(below.message().contains("低于「稳利宝稳健版」的起购金额"), below.message());
        assertTrue(below.message().contains("10000"), below.message());
    }

    @Test
    void everyRecommendedCatalogNameHasAReadablePurchaseOutcome() {
        for (var product : BankProductCatalog.all()) {
            var resolution = BankWorkflowComponents.resolvePurchase(product.name());
            switch (resolution.status()) {
                case PURCHASABLE -> assertTrue(resolution.minAmount().signum() > 0,
                        product.name() + " 缺起购金额");
                case DISPLAY_ONLY, OFF_SALE, NOT_SUPPORTED_ONLINE, NEED_CHOICE ->
                        assertFalse(resolution.message().isBlank(), product.name() + " 缺少可读终态: " + resolution);
                default -> throw new AssertionError(product.name() + " 状态异常: " + resolution);
            }
        }
    }

    @Test
    void recommendedRowsCarryStableCodeAndCapability() {
        var output = (Map<?, ?>) new BankWorkflowComponents("filter_risk").invoke(Map.of("risk", "R3"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var rows = (List<?>) output.get("products");
        assertFalse(rows.isEmpty(), output.toString());
        for (Object item : rows) {
            var row = (Map<?, ?>) item;
            assertNotNull(row.get("code"), row.toString());
            assertNotNull(row.get("purchaseCapability"), row.toString());
            assertNotNull(row.get("purchaseCapabilityLabel"), row.toString());
            assertNotNull(row.get("buyEnabled"), row.toString());
        }
        var byName = new java.util.LinkedHashMap<String, Map<?, ?>>();
        rows.forEach(item -> byName.put(String.valueOf(((Map<?, ?>) item).get("product")), (Map<?, ?>) item));
        assertEquals("NEED_CHOICE", byName.get("汇添富").get("purchaseCapability"), byName.get("汇添富").toString());
        assertEquals(false, byName.get("汇添富").get("buyEnabled"), byName.get("汇添富").toString());
        assertEquals("DISPLAY_ONLY", byName.get("红利低波组合").get("purchaseCapability"),
                byName.get("红利低波组合").toString());
        assertEquals(false, byName.get("红利低波组合").get("buyEnabled"), byName.get("红利低波组合").toString());
        assertEquals("PURCHASABLE", byName.get("沪深300指数基金").get("purchaseCapability"),
                byName.get("沪深300指数基金").toString());
        assertEquals(true, byName.get("沪深300指数基金").get("buyEnabled"),
                byName.get("沪深300指数基金").toString());
    }

    // ---- 原截图回归：数值必须来自原始 P10 夹具 ----

    @Test
    void originalFixtureStillHasEnhancementCAtFiftyThousand() throws Exception {
        var source = new com.fasterxml.jackson.databind.ObjectMapper().readTree(Files.readString(REAL_FIXTURE));
        com.fasterxml.jackson.databind.JsonNode enhancement = null;
        for (var item : source.path("products")) {
            if ("增强收益C".equals(item.path("name").asText())) {
                enhancement = item;
            }
        }
        assertNotNull(enhancement, "原始夹具缺少增强收益C");
        assertEquals(0, new BigDecimal(enhancement.path("minAmount").asText()).compareTo(new BigDecimal("50000.00")),
                "原始夹具增强收益C起购应为50000.00，实际 " + enhancement.path("minAmount").asText());
    }

    @Test
    void fixtureUnknownCodeDoesNotFallBackToAnAvailableName() throws Exception {
        enableRealFixture();
        // 夹具里有“稳健增利A”，但给出的代码不属于夹具：代码已给出即按代码判定，不回退名称。
        var resolution = BankWorkflowComponents.resolvePurchase("稳健增利A", "WLB-WJ");
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_FOUND, resolution.status(), resolution.toString());
        assertTrue(resolution.message().contains("WLB-WJ"), resolution.message());
    }

    @Test
    void fixtureRoundSellsExactlyTheSameSourceAsRecommendation() throws Exception {
        enableRealFixture();
        var recommended = BankWorkflowComponents.resolvePurchase("稳健增利A");
        assertEquals(BankProductCatalog.PurchaseStatus.PURCHASABLE, recommended.status(), recommended.toString());
        assertEquals(0, recommended.minAmount().compareTo(new BigDecimal("10000.00")));
        assertEquals("P-001", recommended.code(), recommended.toString());

        var catalogOnly = BankWorkflowComponents.resolvePurchase("稳利宝");
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_FOUND, catalogOnly.status(),
                "夹具轮次以夹具为真源: " + catalogOnly);
    }

    @Test
    void originalScreenshotRegressionUsesRealFiftyThousandMinimum() throws Exception {
        enableRealFixture();
        var resolution = BankWorkflowComponents.resolvePurchase("增强收益C");
        assertEquals(BankProductCatalog.PurchaseStatus.PURCHASABLE, resolution.status(), resolution.toString());
        assertEquals(0, resolution.minAmount().compareTo(new BigDecimal("50000.00")), resolution.toString());

        var belowFiveThousand = BankWorkflowComponents.applyAmount(resolution, "5000");
        assertEquals(BankProductCatalog.PurchaseStatus.BELOW_MIN, belowFiveThousand.status(),
                belowFiveThousand.toString());
        assertTrue(belowFiveThousand.message().contains("50000"), belowFiveThousand.message());
    }

    // ---- 对比：中英入口 + 同源取值 + 代码优先 ----

    @Test
    void compareProducesTheSameSixDimensionShapeAsSpring() {
        var output = (Map<?, ?>) new BankWorkflowComponents("format_compare")
                .invoke(Map.of("product1", "稳利宝", "product2", "汇添富"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var data = (Map<?, ?>) output.get("data");
        assertEquals("COMPLETED", data.get("status"), data.toString());
        String message = String.valueOf(data.get("message"));
        for (String dimension : new String[] {"风险等级", "年化收益", "投资期限", "手续费", "起投金额", "底层资产"}) {
            assertTrue(message.contains("| " + dimension + " |"), dimension + " 缺失: " + message);
        }
        assertTrue(message.contains("对比结论"), message);
    }

    @Test
    void compareByStableCodeResolvesCanonicalNames() {
        var output = (Map<?, ?>) new BankWorkflowComponents("format_compare")
                .invoke(Map.of("product1", "WLB", "product2", "HTF"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var data = (Map<?, ?>) output.get("data");
        assertEquals("COMPLETED", data.get("status"), data.toString());
        assertEquals("稳利宝", data.get("product1"), data.toString());
        assertEquals("汇添富", data.get("product2"), data.toString());
    }

    @Test
    void compareUsesFixtureFactsWhenTheSeamIsOn() throws Exception {
        enableRealFixture();
        var output = (Map<?, ?>) new BankWorkflowComponents("format_compare")
                .invoke(Map.of("product1", "稳健增利A", "product2", "增强收益C"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var data = (Map<?, ?>) output.get("data");
        String message = String.valueOf(data.get("message"));
        assertTrue(message.contains("3.25%"), message);
        assertTrue(message.contains("4.10%"), message);
        assertTrue(message.contains("10000 元"), message);
        assertTrue(message.contains("50000 元"), message);
    }

    @Test
    void compareUnknownProductReturnsReadableGuidanceInsteadOfFabricatedFacts() {
        var output = (Map<?, ?>) new BankWorkflowComponents("format_compare")
                .invoke(Map.of("product1", "稳利宝", "product2", "不存在的产品"), (com.openjiuwen.core.session.NodeSessionApi) null, null);
        var data = (Map<?, ?>) output.get("data");
        assertEquals("NOT_FOUND", data.get("status"), data.toString());
        assertTrue(String.valueOf(data.get("message")).contains("未找到匹配的产品"), data.toString());
    }

    @Test
    void chineseCompareButtonTextIsRecognizedAndParsed() {
        assertTrue(WorkflowBankChatController.isCompareIntent("对比一下稳利宝和汇添富"));
        assertArrayEquals(new String[] {"稳利宝", "汇添富"},
                WorkflowBankChatController.parseCompareProducts("对比一下稳利宝和汇添富"));
        assertEquals(BankWorkflowPlans.COMPARE, WorkflowBankChatController.route("对比一下稳利宝和汇添富"));
        assertNull(WorkflowBankChatController.parseCompareProducts("对比一下这几款"),
                "只有“对比”字眼没有两个产品名时走可读引导");
    }

    @Test
    void englishCompareButtonTextIsRecognizedAndParsed() {
        assertTrue(WorkflowBankChatController.isCompareIntent("compare 稳利宝 and 汇添富"));
        assertTrue(WorkflowBankChatController.isCompareIntent("Compare WLB vs HTF"));
        assertTrue(WorkflowBankChatController.isCompareIntent("稳利宝 versus 汇添富"));
        assertArrayEquals(new String[] {"稳利宝", "汇添富"},
                WorkflowBankChatController.parseCompareProducts("compare 稳利宝 and 汇添富"));
        assertArrayEquals(new String[] {"稳利宝", "汇添富"},
                WorkflowBankChatController.parseCompareProducts("Compare 稳利宝 vs 汇添富"));
        assertArrayEquals(new String[] {"稳利宝", "汇添富"},
                WorkflowBankChatController.parseCompareProducts("稳利宝 versus 汇添富"));
        assertEquals(BankWorkflowPlans.COMPARE, WorkflowBankChatController.route("compare 稳利宝 and 汇添富"));
        assertFalse(WorkflowBankChatController.isCompareIntent("请推荐一款稳健产品"));
    }

    /** 对比计划必须能真实编译并在工作流引擎里跑出结果，而不只是组件单测。 */
    @Test
    void comparePlanRunsThroughTheRealWorkflowPipeline() {
        var compiler = new WorkflowPlanCompiler(toolName -> null, BankWorkflowPlans::require);
        var handler = new WorkflowBankHandler(compiler, TestSessions::newSession);
        var result = handler.handle(BankWorkflowPlans.COMPARE, Map.of("product1", "WLB", "product2", "HTF"));
        String rendered = WorkflowBankChatController.render(result);
        assertTrue(rendered.contains("产品对比"), rendered);
        assertTrue(rendered.contains("风险等级"), rendered);
        assertTrue(rendered.contains("对比结论"), rendered);
    }

    // ---- 提交/确认阶段复核 ----

    @Test
    void confirmationRecheckFailsWhenTheProductIsNoLongerBuyable() throws Exception {
        // 会话在夹具轮次创建：产品可购买，复核通过。
        enableRealFixture();
        var session = new WorkflowBankChatController.PurchaseSession("稳健增利A", "10000", "P-001");
        assertNull(WorkflowBankChatController.recheckBeforeSubmit(session), "夹具轮次应可提交");

        // 夹具关闭后同一会话再复核：目录里没有“稳健增利A”，必须失败、不得生成回执。
        System.clearProperty(P10BusinessFixture.ENABLED_PROPERTY);
        System.clearProperty(P10BusinessFixture.DATASET_PROPERTY);
        System.clearProperty(P10BusinessFixture.ROOT_PROPERTY);
        String failure = WorkflowBankChatController.recheckBeforeSubmit(session);
        assertNotNull(failure, "产品已不可购买时必须复核失败");
        assertTrue(failure.contains("未提交"), failure);
        assertTrue(failure.contains("未生成回执"), failure);
    }

    @Test
    void recheckRejectsAmountThatSlippedBelowTheMinimum() {
        var session = new WorkflowBankChatController.PurchaseSession("稳利宝稳健版", "3000", "WLB-WJ");
        String failure = WorkflowBankChatController.recheckBeforeSubmit(session);
        assertNotNull(failure, "低于起购价必须复核失败");
        assertTrue(failure.contains("低于起购价") || failure.contains("起购金额"), failure);
    }

    @Test
    void productCodesAreReadFromTheStructuredPayload() {
        assertEquals(List.of("WLB", "HTF"),
                WorkflowBankChatController.productCodesOf(Map.of("message", "对比这几款",
                        "productCodes", List.of(" WLB ", "HTF", " ", 519066),
                        "productCode", "HTF-WJ", "code", "519066")));
        assertEquals(List.of("WLB"),
                WorkflowBankChatController.productCodesOf(Map.of("productCode", "WLB", "code", "519066")));
        assertTrue(WorkflowBankChatController.productCodesOf(Map.of("productCodes", List.of(),
                "productCode", "WLB", "code", "519066")).isEmpty());
        assertTrue(WorkflowBankChatController.productCodesOf(Map.of("code", 519066)).isEmpty());
        assertTrue(WorkflowBankChatController.productCodesOf(Map.of("code", " ")).isEmpty());
        assertTrue(WorkflowBankChatController.productCodesOf(null).isEmpty());
    }

    @Test
    void mobileBuyCodeSelectsTheCatalogProductWhenTheDisplayNameDiffers() {
        var payload = Map.<String, Object>of("message", "我要购买稳利宝，金额10000元",
                "productCode", " ", "code", " 519066 ");
        var purchase = WorkflowBankChatController.parsePurchase((String) payload.get("message"));
        var codes = WorkflowBankChatController.productCodesOf(payload);
        assertEquals(List.of("519066"), codes);

        var checked = BankWorkflowComponents.applyAmount(
                BankWorkflowComponents.resolvePurchase(purchase[0], codes.get(0)), purchase[1]);
        assertTrue(checked.purchasable(), checked.toString());
        assertEquals("519066", checked.code());
        assertEquals(BankProductCatalog.byCode("519066").orElseThrow().name(), checked.product());
    }

    @Test
    void unknownMobileBuyCodeCannotFallBackToAPurchasableDisplayName() {
        var codes = WorkflowBankChatController.productCodesOf(Map.of("code", "NOT-A-CODE"));
        assertEquals(List.of("NOT-A-CODE"), codes);

        var resolution = BankWorkflowComponents.resolvePurchase("稳利宝", codes.get(0));
        assertEquals(BankProductCatalog.PurchaseStatus.NOT_FOUND, resolution.status());
        assertFalse(resolution.purchasable());
    }
}
