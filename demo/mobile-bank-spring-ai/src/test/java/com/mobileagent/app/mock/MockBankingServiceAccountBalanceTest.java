package com.mobileagent.app.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 余额查询的实际答复文本：「问总资产 / 问持仓」落到账户查询意图时，必须如实说「未接入」，
 * 既不能拿可用余额顶替，也不能降级成「无法理解」。
 */
class MockBankingServiceAccountBalanceTest {

    @TempDir
    Path tempDir;

    private String previousProperty;

    @BeforeEach
    void rememberProperty() {
        previousProperty = System.getProperty(AccountTruthProvider.DB_PROPERTY);
        System.clearProperty(AccountTruthProvider.DB_PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        if (previousProperty == null) {
            System.clearProperty(AccountTruthProvider.DB_PROPERTY);
        } else {
            System.setProperty(AccountTruthProvider.DB_PROPERTY, previousProperty);
        }
    }

    @Test
    void assetsAndHoldingsQuestionAnswersNotConnectedWithoutBalanceSubstitution() throws Exception {
        AccountTruthFixture.configure(AccountTruthFixture.create(tempDir));
        MockBankingService service = new MockBankingService();
        ReflectionTestUtils.setField(service, "demoCustomerId", AccountTruthFixture.SHEN);

        MockBankingService.AccountBalanceResult result = service.accountBalanceQuery();
        System.out.println("[verified] accountBalanceQuery message >>>\n" + result.message() + "\n<<<");

        assertThat(result.success()).isTrue();
        assertThat(result.accountId()).isEqualTo("ACC_SHEN_01");
        assertThat(result.message())
                .contains("可用余额：85300.50元")
                .contains("资产合计与持仓数据尚未接入")
                .as("不得用余额冒充总资产/持仓")
                .doesNotContain("总资产：")
                .doesNotContain("持仓明细：")
                .doesNotContain("无法理解");
    }

    @Test
    void unreachableSourceSaysNotConnectedInsteadOfFakeAmount() {
        System.setProperty(AccountTruthProvider.DB_PROPERTY,
                tempDir.resolve("missing.db").toAbsolutePath().toString());
        MockBankingService service = new MockBankingService();
        ReflectionTestUtils.setField(service, "demoCustomerId", AccountTruthFixture.SHEN);

        MockBankingService.AccountBalanceResult result = service.accountBalanceQuery();
        System.out.println("[verified] unreachable message >>>\n" + result.message() + "\n<<<");

        assertThat(result.success()).isFalse();
        assertThat(result.availableBalance()).isNull();
        assertThat(result.message())
                .contains("未接入账户真源")
                .doesNotContain("85300.50")
                .doesNotContain("328650.00");
    }
}
