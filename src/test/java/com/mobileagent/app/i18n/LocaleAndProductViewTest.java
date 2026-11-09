package com.mobileagent.app.i18n;

import com.mobileagent.app.mock.ProductCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LocaleAndProductViewTest {

    @Test
    void capturedExecutionKeepsItsLanguageAfterRegistryClosure() {
        var frozen = new TurnContext.Frozen("captured-en", "en-US", null);
        TurnContext.open("captured-session", frozen);
        TurnContext.close("captured-session", frozen.turnId());
        // A nested/cold subscription rebinds the captured immutable execution reference.
        TurnContext.bindCurrent(frozen);
        try {
            assertThat(TurnContext.current()).isNull();
            assertThat(TurnContext.boundExecution()).isSameAs(frozen);
            assertThat(TurnContext.locale()).isEqualTo("en-US");
        } finally { TurnContext.bindCurrent(null); }
    }

    @Test
    void resolverPrefersExplicitBodyThenSessionThenAcceptLanguage() {
        assertThat(LocaleResolver.resolve("en-GB", "zh-CN", "zh-CN"))
                .isEqualTo(AppLocale.EN);
        assertThat(LocaleResolver.resolve(null, "en-US", "zh-CN"))
                .isEqualTo(AppLocale.EN);
        assertThat(LocaleResolver.resolve("fr-FR", null, "en;q=0.2, zh-HK;q=0.9"))
                .isEqualTo(AppLocale.ZH);
        assertThat(LocaleResolver.resolve("", "", "fr-FR,en-GB;q=0.8"))
                .isEqualTo(AppLocale.EN);
        assertThat(LocaleResolver.resolve("nope", null, "fr-FR"))
                .isEqualTo(AppLocale.ZH);
    }

    @Test
    void chinesePromptDoesNotReceiveTheEnglishResponseBlock() {
        Prompt prompt = new Prompt(java.util.List.of(
                new SystemMessage("保持 JSON"),
                new UserMessage("你好")));
        Prompt decorated = PromptAssembler.decorate(prompt, PromptRole.USER_VISIBLE, AppLocale.ZH);
        assertThat(decorated.getInstructions().get(0).getText()).isEqualTo("保持 JSON");
        assertThat(decorated.getInstructions().get(0).getText())
                .doesNotContain("Response Language");
    }

    @Test
    void englishUserVisibleRoleGetsResponseBlockAndRouterDoesNot() {
        String visible = PromptAssembler.apply("Answer the customer.", PromptRole.USER_VISIBLE, "en-US");
        String machine = PromptAssembler.apply("Return JSON.", PromptRole.ofAgentName("DomainRouter"), "en-GB");
        String operation = PromptAssembler.apply("确认购买", PromptRole.ofAgentName("confirmationSkill"), AppLocale.EN);
        assertThat(visible).contains("Reply in English (en-US)");
        assertThat(visible).contains("English display labels", "structured outputs and tool arguments");
        assertThat(machine).contains("Input Normalization").doesNotContain("Reply in English");
        assertThat(operation).isEqualTo("确认购买");
        assertThat(PromptRole.ofAgentName("extractParams")).isEqualTo(PromptRole.MACHINE);
        assertThat(PromptRole.ofAgentName("executeWealthInterpret")).isEqualTo(PromptRole.USER_VISIBLE);
    }

    @Test
    void everyCatalogProductKeepsNumbersAndHasAUniqueEnglishName() {
        Set<String> english = new HashSet<>();
        for (ProductCatalog.Product product : ProductCatalog.all()) {
            ProductView zh = ProductView.of(product, AppLocale.ZH);
            ProductView en = ProductView.of(product, AppLocale.EN);
            assertThat(zh.code()).isEqualTo(product.code());
            assertThat(en.code()).isEqualTo(product.code());
            assertThat(en.riskLevel()).isEqualTo(product.riskLevel());
            assertThat(en.unitPrice()).isEqualTo(product.unitPrice());
            assertThat(en.yieldText()).doesNotContainPattern("\\p{IsHan}");
            assertThat(en.term()).doesNotContainPattern("\\p{IsHan}");
            assertThat(en.riskLabel()).doesNotContainPattern("\\p{IsHan}");
            assertThat(en.assets()).doesNotContainPattern("\\p{IsHan}");
            if (product.yieldText().matches("\\d.*%.*") && !product.yieldText().contains("浮动") && !product.yieldText().contains("~")) {
                assertThat(en.yieldText()).isEqualTo(product.yieldText());
            }
            assertThat(zh.name()).isEqualTo(product.name());
            assertThat(en.name()).doesNotContainPattern("\\p{IsHan}");
            assertThat(english.add(en.name())).isTrue();
            BigDecimal min = DisplayPhrases.parseCnyText(product.minInvest());
            assertThat(min).isNotNull();
            if ("1万".equals(product.minInvest())) {
                assertThat(en.minInvest()).isEqualTo("$10,000");
            }
        }
        ProductCatalog.Product htf = ProductCatalog.find("519066").orElseThrow();
        assertThat(ProductView.of(htf, AppLocale.EN).name())
                .isEqualTo("China Universal Blue-chip Steady Blend");
        assertThat(ProductCatalog.find("China Universal Blue-chip Steady Blend"))
                .contains(htf);
    }

    @Test
    void inFlightTurnLocaleIsNotReplacedByALaterSessionPreference() {
        TurnContext.Frozen first = new TurnContext.Frozen("t1", AppLocale.EN, "519066");
        TurnContext.Frozen second = new TurnContext.Frozen("t2", AppLocale.ZH, null);
        TurnContext.open("s", first);
        TurnContext.open("s", second);
        assertThat(TurnContext.get("t1").locale()).isEqualTo(AppLocale.EN);
        assertThat(TurnContext.get("t1").productCode()).isEqualTo("519066");
        assertThat(TurnContext.soleForSession("s")).isNull();
        TurnContext.close("s", "t2");
        TurnContext.close("s", "t1");
    }
}
