
package com.mobileagent.app.orchestration.node.condition;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.mock.AccountTruthFixture;
import com.mobileagent.app.mock.AccountTruthProvider;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.orchestration.DomainOutputKeyResolver;
import com.mobileagent.app.orchestration.listener.StepLifecycleManager;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class B746PrivateCandidateTest {
    @TempDir
    Path dataDir;

    private final AtomicInteger modelCalls = new AtomicInteger();

    @Test
    void replaysCloseoutCasesAndChecksExplicitThresholdCurrency() throws Exception {
        var evaluator = evaluator();
        var calls = modelCalls;
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "total-zh", "总资产>=500", "可用余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "holdings-zh", "持仓>=500", "可用余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "remaining-with-total", "剩余金额>=500", "总资产：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "frozen-as-balance", "余额>=500", "冻结余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "missing-before-next-field", "余额>=500", "可用余额：未知\n总资产：1000元");
        check(evaluator, calls, ConditionResult.MET, "balance-control", "剩余金额>=500", "可用余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "total-en", "Total assets>=500", "Available balance: CNY 1000.10");
        check(evaluator, calls, ConditionResult.MET, "balance-en", "remaining amount>=500", "- Available balance: CNY 1000.10");
        check(evaluator, calls, ConditionResult.MET, "valid-exact-cny", "账户可用余额>=500", "- **可用余额**：1,000.10元");
        check(evaluator, calls, ConditionResult.MET, "legacy-bill", "收入>=500", "本月收入：1000元");
        check(evaluator, calls, ConditionResult.MET, "account-balance-common-label", "账户余额>=500", "- 可用余额：1000.00元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "malformed-thousands", "余额>=500", "- 可用余额：1,00,0元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "unrecognized-suffix", "余额>=500", "- 可用余额：1000INVALID");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "contradicting-balance-labels", "余额>=500", "- 余额：10元\n- 可用余额：1000元");

        check(evaluator, calls, ConditionResult.MET, "fixture-total-vs-available", "账户余额>=500",
                "【账户余额】\n- 可用余额：1000元\n- 币种：CNY\n- 账户余额：10元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "fixture-only-total", "账户余额>=500", "- 账户余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "malformed-before-valid", "余额>=500", "- 余额：1,00,0元\n- 可用余额：1000元");
        check(evaluator, calls, ConditionResult.MET, "same-value-repeated", "余额>=500", "- 余额：1,000.00元\n- 可用余额：1000.0元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "currency-is-usd", "余额>=500", "- 可用余额：1000元\n- 币种：USD");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "qualified-frozen-condition", "冻结余额>=500", "- 冻结余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "unknown-prefix", "全账户余额>=500", "- 可用余额：1000元");
        check(evaluator, calls, ConditionResult.MET, "zero-balance", "余额==0", "- 可用余额：0.00元");
        check(evaluator, calls, ConditionResult.MET, "english-account-label", "account balance>=500", "Available balance: CNY 1000.10");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "fractional-partial", "余额>=500", "- 可用余额：1000.10.0元");

        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "foreign-threshold-suffix", "余额>=500 USD", "可用余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "foreign-threshold-prefix", "available balance>=USD 500", "Available balance: CNY 1000");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "malformed-threshold", "余额>=5,00元", "可用余额：1000元");
        check(evaluator, calls, ConditionResult.NOT_EVALUABLE, "inline-bold-currency", "余额>=500", "可用余额：1000元；**币种**：USD");
        check(evaluator, calls, ConditionResult.MET, "explicit-cny-threshold", "available balance>=CNY 1,000.00", "Available balance: CNY 1000.00");
    }

    @Test
    void evaluatesActualIsolatedAccountReadWithoutCrossCustomerFallback() throws Exception {
        Path db = AccountTruthFixture.create(dataDir);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE customer_account SET balance=0 WHERE account_id='ACC_SHEN_01'");
            statement.executeUpdate("UPDATE customer_account SET currency='USD' WHERE account_id='ACC_HUANG_01'");
        }
        byte[] original = Files.readAllBytes(db);
        AccountTruthProvider.configure(db.toString(), AccountTruthProvider.ORIGIN_COMMAND_LINE);
        try {
            var evaluator = evaluator();
            var owned = readBalance(AccountTruthFixture.SHEN, "zh-CN");
            assertThat(owned.accountId()).isEqualTo("ACC_SHEN_01");
            assertThat(owned.availableBalance()).isZero();
            check(evaluator, modelCalls, ConditionResult.MET, "owned-db-zero", "账户余额==0", owned.message());
            check(evaluator, modelCalls, ConditionResult.NOT_MET, "owned-db-nonzero-sentinel", "余额>0", owned.message());
            var english = readBalance(AccountTruthFixture.SHEN, "en-US");
            check(evaluator, modelCalls, ConditionResult.MET, "owned-db-zero-en", "account balance==0", english.message());
            var other = readBalance(AccountTruthFixture.HUANG, "zh-CN");
            assertThat(other.accountId()).isEqualTo("ACC_HUANG_01");
            assertThat(other.availableBalance()).isPositive();
            check(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "owned-db-explicit-usd", "余额>0", other.message());
            var unknown = readBalance("B746-NO-ACCOUNT", "zh-CN");
            assertThat(unknown.success()).isFalse();
            assertThat(unknown.accountId()).isNull();
            check(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "foreign-only-db-does-not-look-like-zero", "余额==0", unknown.message());
            assertThat(Files.readAllBytes(db)).isEqualTo(original);
        } finally {
            AccountTruthProvider.configure(null, AccountTruthProvider.ORIGIN_NONE);
        }
    }

    private MockBankingService.AccountBalanceResult readBalance(String customer, String locale) {
        var service = new MockBankingService();
        ReflectionTestUtils.setField(service, "demoCustomerId", customer);
        return service.accountBalanceQuery(locale);
    }

    private ConditionEvaluator evaluator() throws Exception {
        var yaml = new YamlPropertySourceLoader().load("b746-candidate", new FileSystemResource("config/bank-routing-registry.yml"));
        var props = new Binder(ConfigurationPropertySources.from(yaml))
                .bind("routing", Bindable.of(SubGraphProperties.class)).get();
        var client = (ChatClient) Proxy.newProxyInstance(ChatClient.class.getClassLoader(),
                new Class<?>[]{ChatClient.class}, (object, method, params) -> {
                    modelCalls.incrementAndGet();
                    throw new AssertionError("Unexpected model invocation");
                });
        return new ConditionEvaluator(domains(), new ConditionFieldProviderResolver(props), client);
    }

    private static void check(ConditionEvaluator evaluator, AtomicInteger calls, ConditionResult expected,
                              String name, String condition, String value) {
        var owner = completed("s-account", "BILL_ACCOUNT_QUERY");
        checkScoped(evaluator, calls, expected, name, condition, "s-account", List.of(owner),
                Map.of("s-account", value, "bill_result", value));
    }

    @Test
    void accountConditionUsesOnlyTheSelectedCompletedStep() throws Exception {
        var evaluator = evaluator();
        var a = completed("s-a", "BILL_ACCOUNT_QUERY");
        var b = completed("s-b", "BILL_ACCOUNT_QUERY");
        var bill = completed("s-bill", "BILL_QUERY");
        String low = "可用余额：100元";
        String high = "可用余额：1000元";
        String condition = "可用余额>=500";
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_MET, "owned-step", condition, "s-a",
                List.of(a, b), Map.of("s-a_display", low, "bill_result_display", low));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "missing-target-with-foreign-domain", condition,
                "s-a", List.of(a, b), Map.of("bill_result", high, "bill_result_display", high, "s-b_display", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_MET, "owned-step-ignores-overwritten-domain", condition,
                "s-a", List.of(a, b), Map.of("s-a_display", low, "bill_result", high, "bill_result_display", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "wrong-intent-dependency", condition,
                "s-bill", List.of(a, bill), Map.of("s-bill_display", high, "s-a_display", high, "bill_result", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "ambiguous-account-dependencies", condition,
                "s-a,s-b", List.of(a, b), Map.of("s-a_display", high, "s-b_display", high, "bill_result", high));
        checkScoped(evaluator, modelCalls, ConditionResult.MET, "unambiguous-legacy-domain-cache", condition,
                null, List.of(a), Map.of("bill_result", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "ambiguous-legacy-domain-cache", condition,
                null, List.of(a, bill), Map.of("bill_result", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "unbound-legacy-domain-cache", condition,
                null, List.of(), Map.of("bill_result", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "unbound-step-result-expression",
                "steps[0].result.availableBalance > 1000", "s-a", List.of(a), Map.of("s-a_display", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "unbound-step-number-expression",
                "step1.result.balance > 1000", "s-a", List.of(a), Map.of("s-a_display", high));
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "unbound-step-field-expression",
                "step1.balance > 1000", "s-a", List.of(a), Map.of("s-a_display", high));
        a.setStatus(StepStatus.CANCELLED);
        checkScoped(evaluator, modelCalls, ConditionResult.NOT_EVALUABLE, "cancelled-target", condition,
                "s-a", List.of(a), Map.of("s-a_display", high, "bill_result", high));
    }

    @Test
    void lifecycleDoesNotPromoteDomainFallbackToAnAccountToolResult() throws Exception {
        var account = completed("s-a", "BILL_ACCOUNT_QUERY");
        account.setStepType(StepType.L2);
        String foreign = "可用余额：1000元";
        Map<String, Object> state = Map.of("bill_result", foreign,
                OrchestrationStateKeys.STEP_DISPLAY_CONTENT, foreign,
                OrchestrationStateKeys.STEP_RESULTS, Map.of("s-a_display", foreign, "bill_result", foreign));
        Map<String, Object> updates = new LinkedHashMap<>();
        var manager = new StepLifecycleManager(domains(), null, null);
        String display = ReflectionTestUtils.invokeMethod(manager, "writeStepResults", new OverAllState(state), account, updates);
        assertThat(display).isEqualTo(foreign);
        @SuppressWarnings("unchecked")
        var results = (Map<String, Object>) updates.get(OrchestrationStateKeys.STEP_RESULTS);
        assertThat(results).containsEntry("s-a", "").doesNotContainKey("s-a_display");
        checkScoped(evaluator(), modelCalls, ConditionResult.NOT_EVALUABLE, "lifecycle-fallback-not-a-tool-result",
                "可用余额>=500", null, List.of(account), results);
    }

    private static OrchestrationStep completed(String id, String intent) {
        var step = new OrchestrationStep();
        step.setStepId(id);
        step.setIntent(intent);
        step.setDomain("BILL");
        step.setStatus(StepStatus.COMPLETED);
        return step;
    }

    private static void checkScoped(ConditionEvaluator evaluator, AtomicInteger calls, ConditionResult expected,
                                    String name, String condition, String dependency, List<Object> steps,
                                    Map<String, Object> results) {
        var step = new OrchestrationStep();
        step.setCondition(condition);
        step.setDependsOnStepIds(dependency);
        assertThat(evaluator.evaluateStepCondition(step, steps, results))
                .as(name).isEqualTo(expected);
        assertThat(calls.get()).as(name).isZero();
        System.out.println("B746 " + name + " " + expected);
    }

    private static DomainOutputKeyResolver domains() {
        var definition = new OrchestrationProperties.AgentDefinition();
        definition.setDomain("BILL");
        definition.setOutputKey("bill_result");
        var properties = new OrchestrationProperties();
        properties.setAgents(List.of(definition));
        return new DomainOutputKeyResolver(properties);
    }
}
