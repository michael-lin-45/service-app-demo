package com.mobileagent.app.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 账单回答按轮次语言投影：英文轮次不得残留中文，中文输出与历史原文逐字一致。
 *
 * <p>分类、收支类型继续用中文规范值作为内部数据，只有可见文案随 locale 变化，
 * 因此观测摘要与结构字段不受语言影响。
 */
@DisplayName("账单查询按轮次语言输出")
class MockBankingServiceBillLocaleTest {

    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private final MockBankingService service = new MockBankingService();

    @Test
    @DisplayName("英文轮次：标题、分类、金额与日期为英文，且不残留中文")
    void englishBillHasNoCjk() {
        var result = service.queryBill("last three months", "收支", "en-US");

        String firstDay = LocalDate.now().minusDays(1)
                .format(DateTimeFormatter.ofPattern("MMM d", Locale.US));
        assertThat(result.message())
                .startsWith("Bill details for last three months (income and expenses):")
                .contains("- Dining: CNY 356.50 (" + firstDay + ")")
                .contains("- Salary: CNY 15000.00 (")
                .endsWith("Total: CNY 16715.30");
        assertThat(CJK.matcher(result.message()).find())
                .as("英文账单不得残留中文: %s", result.message())
                .isFalse();
    }

    @Test
    @DisplayName("中文轮次：与历史输出逐字一致")
    void chineseBillMatchesLegacyText() {
        String firstDay = LocalDate.now().minusDays(1)
                .format(DateTimeFormatter.ofPattern("MM月dd日"));

        assertThat(service.queryBill("上个月", "支出", "zh-CN").message())
                .isEqualTo("上个月的账单明细(支出)：\n"
                        + "- 餐饮: 356.50元 (" + firstDay + ")\n"
                        + "- 交通: 128.00元 (" + LocalDate.now().minusDays(2)
                                .format(DateTimeFormatter.ofPattern("MM月dd日")) + ")\n"
                        + "- 购物: 899.00元 (" + LocalDate.now().minusDays(3)
                                .format(DateTimeFormatter.ofPattern("MM月dd日")) + ")\n"
                        + "- 水电费: 245.30元 (" + LocalDate.now().minusDays(5)
                                .format(DateTimeFormatter.ofPattern("MM月dd日")) + ")\n"
                        + "合计: 1628.80元");
    }

    @Test
    @DisplayName("缺省时间与缺省语言：中文沿用近一个月，英文用 the last month")
    void defaultPeriodFollowsLocale() {
        assertThat(service.queryBill(null, null).message()).startsWith("近一个月的账单明细(支出)：");
        assertThat(service.queryBill(null, null, "en-US").message())
                .startsWith("Bill details for the last month (expenses):");
    }

    @Test
    @DisplayName("结构化字段保持内部规范值，不随语言变化")
    void structuredFieldsKeepCanonicalValues() {
        var english = service.queryBill("last three months", "收支", "en-US");

        assertThat(english.expenseType()).isEqualTo("收支");
        assertThat(english.items()).extracting(MockBankingService.BillItem::type)
                .containsExactly("餐饮", "交通", "购物", "水电费", "工资收入", "理财收益");
        assertThat(english.total()).isEqualByComparingTo(new BigDecimal("16715.30"));
    }
}
