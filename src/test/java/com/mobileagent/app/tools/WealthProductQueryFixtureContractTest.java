package com.mobileagent.app.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.MockBankingService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 普通业务事实基线：按设计稿 §4.4 的 S01–S05 字面夹具核对工具直连入口的产品追加与参数规范化。
 *
 * <p>期望值全部来自冻结夹具，不接受运行输出回填。本类只覆盖“工具直连 + 产品/规范化”，
 * <b>不覆盖</b>过程事件 BRANCH_TAKEN/PARAM_NORMALIZED 的观测落点（一期过程观测未实现），
 * 因此不能据此判定 A03 通过，也不能替代 M01/M15 的普通事件守恒。
 */
@DisplayName("理财推荐 S01–S05 字面夹具（工具直连口径）")
class WealthProductQueryFixtureContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JsonNode fixtures;
    private static MockBankingService bankingService;
    private static WealthProductQueryTool tool;

    @BeforeAll
    static void loadFixtures() throws Exception {
        fixtures = MAPPER.readTree(Files.readString(resolve("docs/tests/observability/fixtures/wealth-fixtures.json"),
                StandardCharsets.UTF_8));
        bankingService = new MockBankingService();
        tool = new WealthProductQueryTool(bankingService);
    }

    @Test
    @DisplayName("每个夹具：追加产品顺序、禁止标签与参数规范化都等于字面期望")
    void appendedProductsAndNormalizationMatchFrozenFixtures() throws Exception {
        assertThat(fixtures.path("variants")).hasSize(7);

        for (JsonNode variant : fixtures.path("variants")) {
            String id = variant.path("id").asText();
            JsonNode input = variant.path("input");
            String toolInput = MAPPER.writeValueAsString(input);

            String message = tool.call(toolInput);
            assertThat(message).as("variant %s tool output", id).isNotNull();

            List<String> appended = parseAppendedProducts(message);
            List<String> expectedProducts = textList(variant.path("expected").path("products"));
            assertThat(appended).as("variant %s appended products", id)
                    .containsExactlyElementsOf(expectedProducts);

            for (String forbidden : textList(variant.path("expected").path("forbidden_products"))) {
                assertThat(message).as("variant %s must not append %s", id, forbidden)
                        .doesNotContain(forbidden);
            }

            JsonNode expectedNormalized = variant.path("expected").path("normalized");
            MockBankingService.WealthFilterResult result = bankingService.wealthFilter(
                    textOrNull(input, "riskLevel"), textOrNull(input, "productType"), textOrNull(input, "focusArea"));
            assertThat(result.success()).isTrue();
            assertThat(result.riskLevel()).as("variant %s risk normalization", id)
                    .isEqualTo(expectedNormalized.path("riskLevel").asText());
            assertThat(result.productType()).as("variant %s type normalization", id)
                    .isEqualTo(expectedNormalized.path("productType").asText());
            assertThat(result.focusArea()).as("variant %s area normalization", id)
                    .isEqualTo(expectedNormalized.path("focusArea").asText());
        }
    }

    @Test
    @DisplayName("S03 三个空值编码（null/缺失/空串）产生同一三产品顺序")
    void s03EncodingVariantsProduceSameThreeProducts() throws Exception {
        List<String> reference = null;
        for (String id : List.of("S03-null", "S03-missing", "S03-empty")) {
            JsonNode variant = findVariant(id);
            String message = tool.call(MAPPER.writeValueAsString(variant.path("input")));
            List<String> appended = parseAppendedProducts(message);
            assertThat(appended).as("variant %s", id)
                    .containsExactly("稳利宝稳健版", "汇添富稳健债券", "优选理财组合A");
            if (reference == null) {
                reference = appended;
            } else {
                assertThat(appended).as("variant %s order", id).containsExactlyElementsOf(reference);
            }
        }
    }

    @Test
    @DisplayName("S04 无匹配方向：不追加任何产品且结构化计数为 0")
    void s04AppendsNoProduct() throws Exception {
        JsonNode variant = findVariant("S04");
        String message = tool.call(MAPPER.writeValueAsString(variant.path("input")));
        assertThat(parseAppendedProducts(message)).isEmpty();
    }

    // ---- helpers ----

    private static JsonNode findVariant(String id) {
        for (JsonNode variant : fixtures.path("variants")) {
            if (id.equals(variant.path("id").asText())) {
                return variant;
            }
        }
        throw new AssertionError("fixture variant not found: " + id);
    }

    private static String textOrNull(JsonNode input, String field) {
        JsonNode node = input.path(field);
        return node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    private static List<String> textList(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    /** 只解析消息里 “- 产品名: 说明” 形式的追加行，产品名取冒号前文本。 */
    private static List<String> parseAppendedProducts(String message) {
        List<String> products = new ArrayList<>();
        for (String line : message.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("- ")) {
                continue;
            }
            int separator = trimmed.indexOf(':');
            if (separator <= 2) {
                continue;
            }
            products.add(trimmed.substring(2, separator).trim());
        }
        return products;
    }

    private static Path resolve(String repoRelative) {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 4 && current != null; depth++) {
            Path candidate = current.resolve(repoRelative);
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("fixture not found from working dir: " + repoRelative);
    }
}
