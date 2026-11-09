package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** F9：确认代理注入层的预览键与骨架按 locale 输出；中文分支逐字保留。 */
class WealthPurchaseInjectionLocaleTest {

    private static final String PREVIEW = "基金名称: 汇添富蓝筹稳健混合基金\n净值: 1.234\n预计份额: 8103.73\n"
            + "风险等级: 中风险\n购买金额: 10000元\n扣款账户: 尾号****1234";

    @Test
    void englishInjectionUsesEnglishPreviewKeysAndEnglishSkeleton() {
        String input = WealthPurchaseGraphConfig.confirmationInjectedInput(
                "PV-20261107-001", PREVIEW, "汇添富蓝筹稳健混合", "10000", "储蓄卡****1234", "en-US");

        assertThat(input).contains("previewContent: Fund: China Universal Blue-chip Steady Blend",
                "Risk:", "Amount: CNY 10000", "=== Customer must repeat the following three elements",
                "Fund name: China Universal Blue-chip Steady Blend", "Debit account: Debit card ****1234");
        assertThat(input).doesNotContain("客户必须复述", "基金名称: ", "购买金额: ", "扣款账户: ", "=== 三要素结束 ===");
    }

    @Test
    void englishInjectionHasNoChineseForAsciiBusinessValues() {
        String input = WealthPurchaseGraphConfig.confirmationInjectedInput(
                "PV-20261107-001", "Fund: Blue-chip Blend Fund\nAmount: CNY 10000",
                "Blue-chip Blend Fund", "10000", "Debit card ****1234", "en-US");

        assertThat(cjkCount(input)).isZero();
        assertThat(input).contains("Fund name: Blue-chip Blend Fund", "Amount: CNY 10000",
                "Debit account: Debit card ****1234");
    }

    @Test
    void chineseInjectionStaysByteIdentical() {
        String expected = "previewRef: PV-20261107-001\npreviewContent: " + PREVIEW
                + "\n\n=== 客户必须复述以下三要素（值必须完全匹配）===\n"
                + "基金名称: 汇添富蓝筹稳健混合\n购买金额: 10000 元\n扣款账户: 储蓄卡****1234\n=== 三要素结束 ===\n\n"
                + "请向客户展示预览并获取精准确认。\n"
                + "客户复述时，三个值必须与上面的完全匹配。金额数值不一致（如预览30000但客户说3000）则不匹配，必须要求重新复述。";

        assertThat(WealthPurchaseGraphConfig.confirmationInjectedInput(
                "PV-20261107-001", PREVIEW, "汇添富蓝筹稳健混合", "10000", "储蓄卡****1234", "zh-CN"))
                .isEqualTo(expected);
    }

    private static int cjkCount(String text) {
        return (int) text.codePoints().filter(cp -> cp >= 0x4E00 && cp <= 0x9FFF).count();
    }
}
