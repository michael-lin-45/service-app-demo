package com.mobileagent.app.i18n;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 账户展示名投影：英文轮次不得把库里的中文账户名原样带出去，中文轮次逐字不变。 */
@DisplayName("账户展示名按语言投影")
class AccountLabelsTest {

    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    @Test
    @DisplayName("英文：类型 + 尾号重建，不残留中文")
    void englishRebuildsFromTypeAndTail() {
        assertThat(AccountLabels.display("尾号****1234 储蓄卡", AppLocale.EN)).isEqualTo("Debit card ****1234");
        assertThat(AccountLabels.display("尾号****5678 理财户", AppLocale.EN)).isEqualTo("Wealth account ****5678");
        assertThat(AccountLabels.display("尾号****8888 信用卡", AppLocale.EN)).isEqualTo("Credit card ****8888");
        assertThat(CJK.matcher(AccountLabels.display("尾号****1234 储蓄卡", AppLocale.EN)).find()).isFalse();
    }

    @Test
    @DisplayName("中文：原样返回，不改既有口径")
    void chineseStaysVerbatim() {
        assertThat(AccountLabels.display("尾号****1234 储蓄卡", AppLocale.ZH)).isEqualTo("尾号****1234 储蓄卡");
    }

    @Test
    @DisplayName("缺尾号或空值：给通用名，不猜具体账户")
    void fallbacks() {
        assertThat(AccountLabels.display("我的账户", AppLocale.EN)).isEqualTo("Account");
        assertThat(AccountLabels.display(null, AppLocale.EN)).isNull();
        assertThat(AccountLabels.display("  ", AppLocale.EN)).isEqualTo("  ");
    }
}
