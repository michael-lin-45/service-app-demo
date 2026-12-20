package com.mobileagent.app.bank;

import com.mobileagent.app.mock.AccountTruthFixture;
import com.mobileagent.app.mock.AccountTruthProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@code GET /api/bank/accounts} 的 HTTP 契约：200 正常契约、400 身份缺失、503 数据源不可达。 */
class AccountListControllerTest {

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

    private static MockMvc mockMvc(String customerId) {
        return MockMvcBuilders.standaloneSetup(new AccountListController(new AccountListService(customerId))).build();
    }

    @Test
    void returnsContractFieldsForCurrentCustomer() throws Exception {
        AccountTruthFixture.configure(AccountTruthFixture.create(tempDir));

        MvcResult result = mockMvc(AccountTruthFixture.SHEN).perform(get("/api/bank/accounts"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.contractVersion").value("account-list/v1"))
                .andExpect(jsonPath("$.customerId").value(AccountTruthFixture.SHEN))
                .andExpect(jsonPath("$.scope").value("ALL_ACTIVE_ACCOUNTS"))
                .andExpect(jsonPath("$.currency").value("CNY"))
                .andExpect(jsonPath("$.asOf").isNotEmpty())
                .andExpect(jsonPath("$.accounts.length()").value(2))
                .andExpect(jsonPath("$.accounts[0].accountId").value("ACC_SHEN_01"))
                .andExpect(jsonPath("$.accounts[0].availableBalance").value("85300.50"))
                .andExpect(jsonPath("$.accounts[1].availableBalance").value("200000.00"))
                .andExpect(jsonPath("$.accounts[0].isDefault").value(true))
                .andExpect(jsonPath("$.summary.accountCount").value(2))
                .andExpect(jsonPath("$.summary.availableTotal").value("285300.50"))
                .andExpect(jsonPath("$.summary.computedBy").value("backend"))
                .andExpect(jsonPath("$.unsupported[0].field").value("holdings"))
                .andExpect(jsonPath("$.unsupported[0].status").value("NOT_CONNECTED"))
                .andReturn();

        System.out.println("[verified] /api/bank/accounts response: " + result.getResponse().getContentAsString());
    }

    @Test
    void unreachableDataSourceReturns503NotAnEmptyList() throws Exception {
        System.setProperty(AccountTruthProvider.DB_PROPERTY,
                tempDir.resolve("missing.db").toAbsolutePath().toString());

        mockMvc(AccountTruthFixture.SHEN).perform(get("/api/bank/accounts"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ACCOUNT_SOURCE_UNAVAILABLE"));
    }

    @Test
    void missingCustomerIdentityReturns400() throws Exception {
        mockMvc("").perform(get("/api/bank/accounts"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("CUSTOMER_IDENTITY_MISSING"));
    }
}
