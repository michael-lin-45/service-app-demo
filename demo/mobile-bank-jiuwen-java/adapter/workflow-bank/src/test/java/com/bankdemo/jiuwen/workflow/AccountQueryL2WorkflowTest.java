package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AccountQueryL2WorkflowTest {
    @TempDir Path temporary;

    @AfterEach void clear() { AccountTestDatabase.clear(); }

    @Test void nativeCoreQueryMatchesSpringChineseContractWithoutWritingTheAccountSource() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "85300.50");
        AccountTestDatabase.install(db);
        byte[] before = Files.readAllBytes(db);
        var output = new AccountQueryL2Workflow().execute("zh-CN", context());
        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<?, ?> result = (Map<?, ?>) output.getResult();
        assertThat(result.get("_outputContent")).isEqualTo("【账户余额】\n- 账户：尾号****1234 储蓄卡\n- 可用余额：85300.50元\n- 币种：CNY\n- 资产合计与持仓数据尚未接入。");
        assertThat(result.get("_outputType")).isEqualTo("TEXT");
        assertThat(result.get("_isFinal")).isEqualTo(true);
        assertThat(result.get("_summaryContent")).isEqualTo("ACCOUNT_BALANCE: source=customer_account");
        assertThat(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result)).hasSize(1)
                .isEqualTo(result.get("cards"));
        assertThat(Files.readAllBytes(db)).isEqualTo(before);
    }

    @Test void formattingAndCardsUseTheSingleToolReadEvenIfTheDatabaseChangesAfterIt() throws Exception {
        Path db = AccountTestDatabase.seed(temporary, "31.20");
        AccountTestDatabase.install(db);
        AtomicInteger calls = new AtomicInteger();
        var tool = new LocalFunction(BankWorkflowBalanceTool.dbBacked().getCard(), inputs -> {
            calls.incrementAndGet();
            Map<String, Object> value = BankWorkflowBalanceTool.execute(inputs);
            try { AccountTestDatabase.execute(db, "UPDATE customer_account SET balance=999.99"); }
            catch (Exception error) { throw new IllegalStateException(error); }
            return value;
        });
        var compiled = new WorkflowPlanCompiler(name -> tool).compile(AccountQueryL2Workflow.plan(), context());
        var output = compiled.execute(AccountQueryL2Workflow.inputs("zh"), compiled.planHash());
        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(calls).hasValue(1);
        assertThat(String.valueOf(output.getResult())).contains("31.20").doesNotContain("999.99");
        assertThat(AccountTestDatabase.balance(db)).isEqualTo("999.99");
    }

    @Test void nativeEnglishQueryUsesSpringMaskedLabelAndDoesNotInventAssets() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(temporary, "31.205"));
        Map<?, ?> result = (Map<?, ?>) new AccountQueryL2Workflow().execute("en-US", context()).getResult();
        assertThat(result.get("_outputContent")).isEqualTo("Account: Debit card ****1234\nAvailable balance: CNY 31.21\nTotal assets and holdings are unavailable.");
        assertThat(String.valueOf(result)).doesNotContain("totalBalance", "frozenAmount", "holdings=");
    }

    @Test void missingOrForeignCustomerAccountIsBusinessFailureWithNoBalanceCard() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seedRows(temporary,
                AccountTestDatabase.row("OTHER_ACCOUNT", "another-owner", "尾号****8888 储蓄卡", "8888", "999.99", "ACTIVE", true)));
        var output = new AccountQueryL2Workflow().execute("zh", context());
        assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<?, ?> result = (Map<?, ?>) output.getResult();
        assertThat(String.valueOf(result.get("result"))).contains("FAILED", AccountTruthProvider.CODE_NO_ACCOUNT).doesNotContain("999.99");
        assertThat(result.get("_summaryContent")).isEqualTo("ACCOUNT_BALANCE: source=UNAVAILABLE");
        assertThat(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result)).isEmpty();
    }

    @Test void missingSourceAndMalformedToolEnvelopeCannotBecomeSuccessfulBalance() {
        System.setProperty(AccountTruthProvider.DB_PROPERTY, temporary.resolve("absent.db").toString());
        Map<?, ?> result = (Map<?, ?>) new AccountQueryL2Workflow().execute("en", context()).getResult();
        assertThat(result.get("_outputContent")).isEqualTo("Account balance is unavailable from the account source.");
        assertThat(WorkflowReadonlyCards.from(BankWorkflowPlans.BALANCE, result)).isEmpty();
        var malformed = AccountQueryL2Workflow.format(Map.of("errCode", 17, "data", Map.of("status", "COMPLETED", "balance", "999.99")), "zh");
        assertThat(String.valueOf(malformed)).contains(BankWorkflowBalanceTool.CODE_INVALID_RESULT).doesNotContain("999.99");
    }

    @Test void existingObservedCompilerRunsTheSameL2PlanWithCallerOwnedIdentity() throws Exception {
        AccountTestDatabase.install(AccountTestDatabase.seed(temporary, "42.35"));
        var evidence = new java.util.ArrayList<ObservedWorkflowNode.NodeEvidence>();
        var claims = new java.util.ArrayList<EdgeTransferRegistry.Claim>();
        var registry = new EdgeTransferRegistry();
        var scope = new WorkflowRunScope("account-local-run", null, "mobile-bank-jiuwen-java",
                "mobile-bank-jiuwen-java-workflow", "account-local-session", "account-local-turn", null);
        try {
            var compiled = AccountQueryL2Workflow.compiler().compileObserved(AccountQueryL2Workflow.plan(),
                    scope, registry, evidence, claims, WorkflowBankSessions.newSession("account-local-session"));
            var output = compiled.execute(AccountQueryL2Workflow.inputs("zh"), compiled.planHash());
            assertThat(output.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
            assertThat(String.valueOf(output.getResult())).contains("42.35");
            assertThat(evidence.stream().map(ObservedWorkflowNode.NodeEvidence::nodeId))
                    .containsExactly("start", "query_balance", "format_balance", "end");
            assertThat(compiled.runContext().runId()).isEqualTo("account-local-run");
        } finally { registry.release("account-local-run"); }
    }

    private static WorkflowRunContext context() {
        return new WorkflowRunContext("account-l2-" + java.util.UUID.randomUUID(), null,
                WorkflowBankSessions.newSession("account-l2-local-test"));
    }
}
