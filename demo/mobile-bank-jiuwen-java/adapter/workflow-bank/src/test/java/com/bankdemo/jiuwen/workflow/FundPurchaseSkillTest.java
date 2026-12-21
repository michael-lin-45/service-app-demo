package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowExecutionState;
import io.opentelemetry.context.Context;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.sql.DriverManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class FundPurchaseSkillTest {
    private static final String CUSTOMER = "customer-test";
    private static final String CODE = "TEST-A";
    private static final String FUND = "测试稳健基金";
    private static final String SESSION = "private-session";
    private static final String ACCOUNT_LABEL = "尾号****1234 测试储蓄卡";

    @TempDir Path temporary;
    private Path root;
    private Path db;
    private FundPurchaseSkill skill;

    @BeforeEach
    void isolateDemoData() throws Exception {
        root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve(FundPurchaseSkill.SCRIPT))) {
            root = root.getParent();
        }
        assertNotNull(root, "shared source script");
        db = temporary.resolve("purchase-skill.db");
        executeSql("""
                CREATE TABLE customer (customer_id TEXT, kyc_passed INTEGER, aml_passed INTEGER,
                    agreements_signed INTEGER, customer_category TEXT);
                INSERT INTO customer VALUES ('customer-test', 1, 1, 1, 'NATURAL_RETAIL');
                CREATE TABLE customer_risk_assessment
                    (customer_id TEXT, assessment_status TEXT, risk_level TEXT, expires_at TEXT);
                INSERT INTO customer_risk_assessment VALUES ('customer-test', 'valid', 'C3', '2099-12-31');
                CREATE TABLE fund_product (fund_code TEXT, fund_name TEXT, fund_short_name TEXT, fund_type TEXT,
                    risk_level TEXT, is_on_sale INTEGER, sales_status TEXT, min_amount REAL, max_amount REAL,
                    fee_rate REAL, nav REAL);
                INSERT INTO fund_product VALUES ('TEST-A', '测试稳健基金', '测试基金', 'BOND',
                    'R2', 1, 'ON_SALE', 100.00, 50000.00, 0.005, 1.12);
                CREATE TABLE suitability_rule (customer_risk_level TEXT, fund_risk_level TEXT, result TEXT);
                INSERT INTO suitability_rule VALUES ('C3', 'R2', 'matched');
                CREATE TABLE customer_account (account_id TEXT, customer_id TEXT, account_type TEXT,
                    account_label TEXT, account_last4 TEXT, balance REAL, is_default INTEGER, status TEXT);
                INSERT INTO customer_account VALUES
                    ('ACC_TEST', 'customer-test', '储蓄卡', '尾号****1234 测试储蓄卡', '1234', 5000, 1, 'ACTIVE'),
                    ('ACC_OTHER', 'another-customer', '储蓄卡', '尾号****5678 其他客户卡', '5678', 200000, 0, 'ACTIVE'),
                    ('ACC_DISABLED', 'customer-test', '理财账户', '尾号****4321 停用账户', '4321', 5000, 0, 'CLOSED');
                """);
        skill = new FundPurchaseSkill(root, db, CUSTOMER, "python");
    }

    @Test
    void sameScriptIssuesReceiptThroughJiuwenWorkflowAfterFullRestatement() throws Exception {
        var initialDb = Files.readAllBytes(db);
        var offer = skill.prepare(SESSION, CODE, "alias display label", "100.00");
        assertEquals(FUND, offer.product());
        assertEquals(List.of(new FundPurchaseSkill.Account("ACC_TEST", ACCOUNT_LABEL, "1234", "储蓄卡")), offer.accounts());
        var account = offer.select(ACCOUNT_LABEL);
        var preview = skill.preview(offer, account);
        assertTrue(preview.ref.matches("PV-[0-9a-f]{8}"));

        var pending = new WorkflowBankChatController.PurchaseSession(offer.product(), offer.amount().toPlainString(), offer.code());
        pending.offer = offer;
        pending.preview = preview;
        pending.accountLabel = account.label();
        assertEquals("UNCLEAR", WorkflowBankChatController.deterministicConfirmation("确认", pending));
        assertEquals("MISMATCH_AMOUNT", WorkflowBankChatController.deterministicConfirmation(
                FUND + "，购买101元，尾号1234", pending));
        assertEquals("MISMATCH_ACCOUNT", WorkflowBankChatController.deterministicConfirmation(
                FUND + "，购买100元，尾号5678", pending));
        assertEquals("CONFIRM", WorkflowBankChatController.deterministicConfirmation(
                FUND + "，购买100元，尾号1234", pending));
        assertEquals("PURCHASE_PREVIEW_BINDING_INVALID", rejection(() -> skill.submit(preview, "other-session")));

        var inputs = Map.<String, Object>of("stage", "SUBMIT", "product", offer.product(),
                "amount", offer.amount().toPlainString(), "accountLabel", account.label(),
                "idempotencyKey", "key-for-bound-preview", "accountQuestion", "");
        var request = new WorkflowRequestContext("bank", "owner", SESSION, "confirm-turn", Context.root());
        try (var pipeline = new WorkflowBankPipeline(temporary.resolve("workflow.db"),
                new GraphPublisher((path, body) -> GraphReplies.reply(path, body, 200), "bank", "owner"),
                WorkflowBankSessions::newSession)) {
            var compiler = new WorkflowPlanCompiler(name ->
                    BankWorkflowPurchaseTool.shared(skill, preview, SESSION, "key-for-bound-preview"));
            var result = pipeline.handle(compiler, BankWorkflowPlans.require(BankWorkflowPlans.PURCHASE), inputs, request);
            assertEquals(WorkflowExecutionState.COMPLETED, result.output().getState());
            var response = WorkflowBankChatController.render(result);
            assertTrue(response.matches("(?s).*订单编号：ORD-[0-9a-f]{8}\\n订单状态：ACCEPTED.*"), response);
            assertTrue(response.contains(ACCOUNT_LABEL), response);
            assertEquals("PURCHASE_PREVIEW_BINDING_INVALID", rejection(() -> skill.submit(preview, SESSION)));
        }
        assertArrayEquals(initialDb, Files.readAllBytes(db));
    }

    @Test
    void demoPurchaseDoesNotReadOrCreateAssessmentEvenAtSubmit() throws Exception {
        executeSql("DROP TABLE customer_risk_assessment; DROP TABLE suitability_rule;");
        var offer = skill.prepare(SESSION, CODE, FUND, "100");
        var preview = skill.preview(offer, offer.select(ACCOUNT_LABEL));
        assertEquals("COMPLETED", skill.submit(preview, SESSION).get("status"));
        assertEquals("PURCHASE_PREVIEW_BINDING_INVALID", rejection(() -> skill.submit(preview, SESSION)));
    }

    @Test
    void demoStillEnforcesAmountSaleAndCustomerConstraints() throws Exception {
        assertEquals("PURCHASE_AMOUNT_INVALID", rejection(() -> skill.prepare(SESSION, CODE, FUND, "99")));
        executeSql("UPDATE suitability_rule SET result='mismatched'");
        assertEquals(FUND, skill.prepare(SESSION, CODE, FUND, "100").product());
        executeSql("UPDATE fund_product SET is_on_sale=0");
        assertEquals("PURCHASE_FUND_NOT_ON_SALE", rejection(() -> skill.prepare(SESSION, CODE, FUND, "100")));
        executeSql("UPDATE fund_product SET is_on_sale=1");
        executeSql("UPDATE customer SET kyc_passed=0");
        assertEquals("PURCHASE_CUSTOMER_INELIGIBLE", rejection(() -> skill.prepare(SESSION, CODE, FUND, "100")));
    }

    @Test
    void previewUsesOnlyOwnedActiveAccountsAndRealBalance() {
        var offer = skill.prepare(SESSION, CODE, FUND, "10000");
        assertNull(offer.select("ACC_OTHER"));
        assertNull(offer.select("4321"));
        var foreign = new FundPurchaseSkill.Account("ACC_OTHER", "尾号****5678 其他客户卡", "5678", "储蓄卡");
        assertEquals("PURCHASE_ACCOUNT_UNAVAILABLE", rejection(() -> skill.preview(offer, foreign)));
        assertEquals("PURCHASE_AMOUNT_OR_BALANCE_INVALID", rejection(() -> skill.preview(offer, offer.select(ACCOUNT_LABEL))));
    }

    @Test
    void AccountRevokedAfterPreviewCannotReachSubmission() throws Exception {
        var offer = skill.prepare(SESSION, CODE, FUND, "100");
        var preview = skill.preview(offer, offer.select("1234"));
        executeSql("UPDATE customer_account SET status='CLOSED' WHERE account_id='ACC_TEST'");
        assertEquals("PURCHASE_ACCOUNT_UNAVAILABLE", rejection(() -> skill.submit(preview, SESSION)));
        assertEquals("PURCHASE_PREVIEW_BINDING_INVALID", rejection(() -> skill.submit(preview, SESSION)));
    }

    @Test
    void configuredSkillUsesIsolatedBankScriptsAndSelectedInterpreter() throws Exception {
        var bank = temporary.resolve("bank");
        var settings = Map.of("app.project-root", bank.toString(),
                AccountTruthProvider.DB_PROPERTY, db.toString(),
                AccountTruthProvider.CUSTOMER_PROPERTY, CUSTOMER,
                "workflow.bank.purchase.python", bank.resolve("missing-python").toString());
        var saved = new java.util.HashMap<String, String>();
        settings.forEach((key, value) -> saved.put(key, System.setProperty(key, value)));
        try {
            assertEquals("PURCHASE_SKILL_SOURCE_UNAVAILABLE", rejection(FundPurchaseSkill::configured));
            for (var file : List.of(FundPurchaseSkill.SCRIPT, Path.of("scripts/wealth/db_helper.py"))) {
                Files.createDirectories(bank.resolve(file).getParent());
                Files.copy(root.resolve(file), bank.resolve(file));
            }
            assertEquals("PURCHASE_SKILL_PROCESS_FAILED",
                    rejection(() -> FundPurchaseSkill.configured().prepare(SESSION, CODE, FUND, "100")));
            System.setProperty("workflow.bank.purchase.python", "python");
            var offer = FundPurchaseSkill.configured().prepare(SESSION, CODE, FUND, "100");
            assertEquals(FUND, offer.product());
            assertEquals(ACCOUNT_LABEL, offer.accounts().get(0).label());
        } finally {
            saved.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    @Test
    void unavailableProcessAndUnboundToolFailWithoutReceipt() {
        var unavailable = new FundPurchaseSkill(root, db, CUSTOMER, temporary.resolve("missing-python").toString());
        assertEquals("PURCHASE_SKILL_PROCESS_FAILED", rejection(() -> unavailable.prepare(SESSION, CODE, FUND, "100")));
        assertThrows(Exception.class, () -> BankWorkflowPurchaseTool.explicitOnly().invoke(
                Map.of("product", FUND, "amount", new BigDecimal("100"), "account", ACCOUNT_LABEL,
                        "idempotencyKey", "untrusted")));
    }

    private static String rejection(org.junit.jupiter.api.function.Executable operation) {
        return assertThrows(FundPurchaseSkill.Rejected.class, operation).getMessage();
    }

    private void executeSql(String sql) throws Exception {
        // Fixture SQL only. The purchase actions still execute the real Python skill.
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            for (String query : sql.split(";")) {
                if (!query.isBlank()) statement.execute(query);
            }
        }
    }
}
