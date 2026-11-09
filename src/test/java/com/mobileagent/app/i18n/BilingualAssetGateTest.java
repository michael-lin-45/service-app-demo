package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双语资产门禁：把「测试守卫」提升为「构建期失败」。
 *
 * <p>覆盖四类资产：
 * <ol>
 *   <li>提示词模板：已登记身份必须有 {@code .st} 与同名 {@code .en.st}，且占位符集合一致；</li>
 *   <li>技能文档：每个 {@code SKILL.md} 必须有 {@code SKILL.en.md}（缺失即失败，不允许静默回落）；</li>
 *   <li>{@link DisplayPhrases}：目录全量取值必须都有英文条目；</li>
 *   <li>英文出口：全部产品的英文推荐行不得残留 CJK。</li>
 * </ol>
 *
 * <p>「仅英文模板」的中文对应写在 Java 文本块里，本门禁**不改中文行为**，只把它固化成显式清单，
 * 防止新增英文模板绕过清单。
 */
@DisplayName("双语资产门禁")
class BilingualAssetGateTest {

    private static final Path PROMPTS = Path.of("src/main/resources/prompts");
    private static final Path SKILLS = Path.of("skills");

    /** 仅英文模板：中文对应内联在 Java 文本块（不新增 .st，避免改中文行为）。 */
    private static final Map<String, String> ENGLISH_ONLY_TEMPLATES = Map.ofEntries(
            Map.entry("chat-service", "ChatService 内联 SYSTEM_PROMPT（中文）"),
            Map.entry("domain-transfer", "DomainRouter 内联中文域规则"),
            Map.entry("domain-bill", "DomainRouter 内联中文域规则"),
            Map.entry("domain-wealth", "DomainRouter 内联中文域规则"),
            Map.entry("extract-transfer", "TransferGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-bill", "BillQueryGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-filter", "WealthFilterGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-interpret", "WealthInterpretGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-purchase", "WealthPurchaseGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-risk", "RiskAssessmentGraphConfig#extractPrompt 中文文本块"),
            Map.entry("extract-compare", "PortfolioCompareGraphConfig#extractPrompt 中文文本块"));

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_]+)}");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    @Test
    @DisplayName("提示词门禁：已登记身份必须有中英成对模板且占位符一致")
    void registeredPromptsHaveBilingualPairs() {
        List<String> failures = new ArrayList<>();
        for (String id : new TreeSet<>(PromptTemplateResolver.ids())) {
            Path zh = PROMPTS.resolve(id + ".st");
            Path en = PROMPTS.resolve(id + ".en.st");
            if (!Files.isRegularFile(zh)) {
                if (!ENGLISH_ONLY_TEMPLATES.containsKey(id)) {
                    failures.add(id + ": 缺少 " + zh.getFileName() + "，且不在仅英文清单");
                }
                if (!Files.isRegularFile(en)) {
                    failures.add(id + ": 缺少 " + en.getFileName());
                }
                continue;
            }
            if (!Files.isRegularFile(en)) {
                failures.add(id + ": 缺少 " + en.getFileName());
                continue;
            }
            Set<String> zhPlaceholders = placeholders(zh);
            Set<String> enPlaceholders = placeholders(en);
            if (!zhPlaceholders.equals(enPlaceholders)) {
                failures.add(id + ": 占位符不一致 zh=" + zhPlaceholders + " en=" + enPlaceholders);
            }
        }
        assertThat(failures).as("提示词中英成对门禁").isEmpty();
    }

    @Test
    @DisplayName("仅英文模板清单固定为 11 个，且中文对应位置已登记")
    void englishOnlyTemplateInventoryIsExplicit() {
        Set<String> actual = new TreeSet<>();
        for (String id : PromptTemplateResolver.ids()) {
            if (!Files.isRegularFile(PROMPTS.resolve(id + ".st")) && Files.isRegularFile(PROMPTS.resolve(id + ".en.st"))) {
                actual.add(id);
            }
        }
        assertThat(actual).as("仅英文模板集合（需与 Java 内联中文对应核对）")
                .isEqualTo(new TreeSet<>(ENGLISH_ONLY_TEMPLATES.keySet()));
        assertThat(actual).hasSize(11);
        ENGLISH_ONLY_TEMPLATES.forEach((id, origin) ->
                assertThat(origin).as(id + " 中文出处必须登记").isNotBlank());
    }

    @Test
    @DisplayName("技能门禁：每个 SKILL.md 必须有 SKILL.en.md")
    void everySkillHasEnglishVariant() throws IOException {
        assertThat(Files.isDirectory(SKILLS)).as("skills 目录必须存在").isTrue();
        List<String> missing = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(SKILLS)) {
            walk.filter(path -> path.getFileName().toString().equals("SKILL.md"))
                    .forEach(path -> {
                        Path parent = path.getParent();
                        if (!Files.isRegularFile(parent.resolve("SKILL.en.md"))) {
                            missing.add(SKILLS.relativize(parent).toString().replace('\\', '/'));
                        }
                    });
        }
        assertThat(new TreeSet<>(missing))
                .as("缺 SKILL.en.md 的技能")
                .isEmpty();
    }

    @Test
    @DisplayName("DisplayPhrases 全量 walk：目录所有 type/focus/risk/term/assets 均有英文条目")
    void displayPhrasesCoverEveryCatalogValue() {
        System.setProperty("bank.i18n.display.strict", "true");
        try {
            List<String> allProducts = new ArrayList<>();
            for (ProductCatalog.Product product : ProductCatalog.all()) {
                ProductView view = ProductView.of(product, AppLocale.EN);
                // strict 模式下缺键直接抛 IllegalStateException
                assertThat(view.type()).as(product.code() + " type").isNotBlank();
                assertThat(view.focus()).as(product.code() + " focus").isNotBlank();
                assertThat(view.riskLabel()).as(product.code() + " riskLabel").isNotBlank();
                assertThat(view.term()).as(product.code() + " term").isNotBlank();
                assertThat(view.assets()).as(product.code() + " assets").isNotBlank();
                allProducts.add(product.code());
            }
            assertThat(allProducts).as("目录产品必须全量覆盖").hasSize(49);
        } finally {
            System.clearProperty("bank.i18n.display.strict");
        }
    }

    @Test
    @DisplayName("英文出口扫描：全部产品推荐行不残留 CJK")
    void englishRecommendationLinesContainNoCjk() {
        List<String> offenders = new ArrayList<>();
        for (ProductCatalog.Product product : ProductCatalog.all()) {
            String line = ProductView.of(product, AppLocale.EN).recommendationLine();
            Matcher matcher = CJK.matcher(line);
            if (matcher.find()) {
                offenders.add(product.code() + " -> " + line);
            }
        }
        assertThat(offenders).as("英文推荐行不得残留中文").isEmpty();
    }

    private static Set<String> placeholders(Path file) {
        try {
            Matcher matcher = PLACEHOLDER.matcher(Files.readString(file, StandardCharsets.UTF_8));
            Set<String> found = new LinkedHashSet<>();
            while (matcher.find()) {
                found.add(matcher.group(1));
            }
            return new TreeSet<>(found);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取提示词模板 " + file, e);
        }
    }
}
