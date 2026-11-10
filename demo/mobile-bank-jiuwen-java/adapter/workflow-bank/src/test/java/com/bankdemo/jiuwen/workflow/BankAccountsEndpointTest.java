/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /api/bank/accounts}（account-list/v1）的 adapter 侧契约。
 *
 * <p>覆盖：正常两账户、金额十进制字符串形态、空列表、数据源不可达、身份缺失、
 * 客户隔离（不得出现其它客户的账户）。取数必须与余额工具同源（{@link AccountTruthProvider}）。</p>
 */
class BankAccountsEndpointTest {

    @TempDir
    Path directory;

    private ConfigurableApplicationContext app;

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.close();
            app = null;
        }
        AccountTestDatabase.clear();
    }

    @Test
    void listsBothCustomerAccountsWithDecimalStringAmounts() throws Exception {
        Path db = AccountTestDatabase.seedRows(directory,
                "('ACC_SHEN_01','沈砚','DEBIT_CARD','尾号****1234 储蓄卡','1234',85300.50,'CNY','ACTIVE',1)",
                "('ACC_SHEN_02','沈砚','WEALTH_ACCOUNT','尾号****5678 理财户','5678',200000,'CNY','ACTIVE',0)",
                "('ACC_HUANG_01','黄志强','DEBIT_CARD','尾号****8888 储蓄卡','8888',350000,'CNY','ACTIVE',1)");
        AccountTestDatabase.install(db);

        ResponseEntity<Object> response = new BankAccountsController().accounts();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = body(response);
        assertThat(body.get("contractVersion")).isEqualTo("account-list/v1");
        assertThat(body.get("customerId")).isEqualTo(AccountTruthProvider.DEMO_CUSTOMER_ID);
        assertThat(body.get("scope")).isEqualTo("ALL_ACTIVE_ACCOUNTS");
        assertThat(body.get("currency")).isEqualTo("CNY");
        assertThat((String) body.get("asOf")).isNotBlank();

        List<Map<String, Object>> accounts = accounts(body);
        assertThat(accounts).hasSize(2);
        // 默认账户排在最前；金额是字符串且补齐两位。
        assertThat(accounts.get(0)).containsEntry("accountId", "ACC_SHEN_01")
                .containsEntry("availableBalance", "85300.50")
                .containsEntry("isDefault", true)
                .containsEntry("last4", "1234")
                .containsEntry("type", "DEBIT_CARD");
        assertThat(accounts.get(1)).containsEntry("accountId", "ACC_SHEN_02")
                .containsEntry("availableBalance", "200000.00")
                .containsEntry("isDefault", false)
                .containsEntry("type", "WEALTH_ACCOUNT");

        Map<String, Object> summary = cast(body.get("summary"));
        assertThat(summary).containsEntry("accountCount", 2)
                .containsEntry("availableTotal", "285300.50")
                .containsEntry("computedBy", "backend");

        List<Map<String, Object>> unsupported = unsupported(body);
        assertThat(unsupported).extracting(entry -> entry.get("field"))
                .containsExactly("holdings", "frozenAmount", "totalAssets");
        assertThat(unsupported).allSatisfy(entry -> assertThat(entry).containsEntry("status", "NOT_CONNECTED"));

        // 客户隔离：其它客户的账户与其金额不得出现在响应里。
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);
        assertThat(json).doesNotContain("ACC_HUANG_01", "黄志强", "350000");
        assertThat(json).contains("\"availableBalance\":\"85300.50\"", "\"availableTotal\":\"285300.50\"");
    }

    @Test
    void padsIntegerBalancesToTwoDecimals() throws Exception {
        Path db = AccountTestDatabase.seedRows(directory,
                AccountTestDatabase.row("ACC_SHEN_01", AccountTruthProvider.DEMO_CUSTOMER_ID,
                        "尾号****1234 储蓄卡", "1234", "15200", "ACTIVE", true));
        AccountTestDatabase.install(db);

        Map<String, Object> body = body(new BankAccountsController().accounts());
        assertThat(accounts(body).get(0)).containsEntry("availableBalance", "15200.00");
        assertThat(cast(body.get("summary"))).containsEntry("availableTotal", "15200.00");
    }

    @Test
    void emptyCustomerAccountListIsOkWithZeroTotal() throws Exception {
        Path db = AccountTestDatabase.seedRows(directory,
                "('ACC_HUANG_01','黄志强','DEBIT_CARD','尾号****8888 储蓄卡','8888',350000,'CNY','ACTIVE',1)");
        AccountTestDatabase.install(db);

        ResponseEntity<Object> response = new BankAccountsController().accounts();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = body(response);
        assertThat(accounts(body)).isEmpty();
        assertThat(cast(body.get("summary"))).containsEntry("accountCount", 0)
                .containsEntry("availableTotal", "0.00");
    }

    @Test
    void unreachableSourceIsServiceUnavailableNotAnEmptyList() {
        AccountTestDatabase.install(directory.resolve("absent.db"));

        ResponseEntity<Object> response = new BankAccountsController().accounts();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        Map<String, Object> error = cast(body(response).get("error"));
        assertThat(error).containsEntry("code", "ACCOUNT_SOURCE_UNAVAILABLE");
    }

    @Test
    void missingIdentityIsRejectedInsteadOfQueryingWithoutCustomer() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(directory, "85300.50"));
        System.setProperty(AccountTruthProvider.DEMO_IDENTITY_PROPERTY, "false");

        ResponseEntity<Object> response = new BankAccountsController().accounts();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(cast(body(response).get("error"))).containsEntry("code", "CUSTOMER_IDENTITY_MISSING");
        // 余额工具同样不得在无身份时查库。
        assertThat(AccountTruthProvider.lookup(null).status()).isEqualTo(AccountTruthProvider.Status.SOURCE_UNAVAILABLE);
    }

    @Test
    void endpointIsRoutedAndServesDecimalStringsOverHttp() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(directory, "85300.50"));
        app = new SpringApplicationBuilder(WorkflowBankApplication.class).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--logging.level.root=WARN", "--workflow.bank.data-dir=" + directory.toAbsolutePath());
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/bank/accounts")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"contractVersion\":\"account-list/v1\"")
                .contains("\"availableBalance\":\"85300.50\"")
                .contains("\"availableTotal\":\"85300.50\"")
                .contains("\"computedBy\":\"backend\"");

        // 别名退役：新 JAR 只注册规范路径，旧推导路径必须 404（原聊天路径正常仍由真窗验）。
        HttpResponse<String> retiredAlias = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/jiuwen/workflow-bank/accounts")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(retiredAlias.statusCode()).as("旧别名路由必须随新 JAR 退役").isEqualTo(404);
    }

    private static Map<String, Object> body(ResponseEntity<Object> response) {
        return cast(response.getBody());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> accounts(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("accounts");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> unsupported(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("unsupported");
    }

    @Test
    void mixedCurrencyListKeepsAllAccountsButTotalOnlySumsResponseCurrency() throws Exception {
        Path db = AccountTestDatabase.seedRows(directory,
                "('ACC_SHEN_01','沈砚','DEBIT_CARD','尾号****1234 储蓄卡','1234',85300.50,'CNY','ACTIVE',1)",
                "('ACC_SHEN_02','沈砚','WEALTH_ACCOUNT','尾号****5678 理财户','5678',200000,'CNY','ACTIVE',0)",
                "('ACC_SHEN_03','沈砚','WALLET','尾号****0001 外币户','0001',999.99,'USD','ACTIVE',0)");
        AccountTestDatabase.install(db);

        Map<String, Object> body = body(new BankAccountsController().accounts());

        assertThat(body.get("currency")).isEqualTo("CNY");
        assertThat(accounts(body)).hasSize(3);
        assertThat(cast(body.get("summary")))
                .containsEntry("accountCount", 3)
                .as("USD 账户不得计入 CNY 合计")
                .containsEntry("availableTotal", "285300.50");
        assertThat(accounts(body).get(2)).containsEntry("currency", "USD")
                .containsEntry("availableBalance", "999.99");
    }

}
