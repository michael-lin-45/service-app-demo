package com.mobileagent.app.orchestration.node.condition;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.DomainOutputKeyResolver;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 执行级负控：unavailable-fields（总资产 / 持仓）在被注入同名数字、余额别名、
 * 以及 LLM 兜底可用时，仍必须判 NOT_EVALUABLE，且不得激活依赖该条件的后续步骤。
 *
 * <p>与 {@link ConditionFieldProviderResolverTest} 的分工：那边只验别名解析，
 * 这里验 {@link ConditionEvaluator} 的真实执行路径与动作计数。</p>
 */
class ConditionEvaluatorUnavailableFieldTest {

    private static final String OUTPUT_KEY = "bill_account_query";

    private static ConditionFieldProviderResolver resolver() {
        SubGraphProperties properties = new SubGraphProperties();
        SubGraphProperties.SubGraphConfigProps accountQuery = new SubGraphProperties.SubGraphConfigProps();
        accountQuery.setName("BILL_ACCOUNT_QUERY");
        accountQuery.setProvidesFields(List.of("余额", "可用余额", "剩余金额"));
        accountQuery.setUnavailableFields(List.of("总资产", "持仓"));
        properties.setIntents(List.of(accountQuery));
        return new ConditionFieldProviderResolver(properties);
    }

    private static ConditionEvaluator evaluator(ChatClient chatClient) {
        DomainOutputKeyResolver domains = mock(DomainOutputKeyResolver.class);
        when(domains.getOutputKey(anyString())).thenReturn(OUTPUT_KEY);
        return new ConditionEvaluator(domains, resolver(), chatClient);
    }

    /** 同名数字 + 余额别名都在结果里：不得拿来顶替，也不得进 LLM 兜底。 */
    private static Map<String, Object> contaminatedResults() {
        Map<String, Object> results = new LinkedHashMap<>();
        results.put(OUTPUT_KEY, "- 总资产：999999.00元\n- 可用余额：85300.50元\n- 余额：85300.50元");
        return results;
    }

    private static List<Object> steps(String condition, StepStatus status, boolean sameIntent) {
        OrchestrationStep source = new OrchestrationStep();
        source.setStepId("s-0");
        source.setDomain("BILL_ACCOUNT_QUERY");
        source.setIntent(sameIntent ? "BILL_ACCOUNT_QUERY" : "OTHER");
        source.setStatus(StepStatus.COMPLETED);

        OrchestrationStep conditional = new OrchestrationStep();
        conditional.setStepId("s-1");
        conditional.setDomain("BILL_ACCOUNT_QUERY");
        conditional.setIntent("BILL_ACCOUNT_QUERY");
        conditional.setCondition(condition);
        conditional.setDependsOnStepIds("s-0");
        conditional.setStatus(status);

        return new ArrayList<>(List.of(source, conditional));
    }

    @Test
    void unavailableFieldIsNotEvaluableDespiteSameNameNumberAndBalanceAliases() {
        ChatClient chatClient = mock(ChatClient.class);
        ConditionEvaluator evaluator = evaluator(chatClient);
        List<Object> steps = steps("总资产>10000", StepStatus.PENDING, false);

        ConditionResult result = evaluator.evaluateStepCondition(
                (OrchestrationStep) steps.get(1), steps, contaminatedResults());

        assertThat(result).isEqualTo(ConditionResult.NOT_EVALUABLE);
        verifyNoInteractions(chatClient);
        assertThat(((OrchestrationStep) steps.get(1)).getStatus())
                .as("条件不可评估时，依赖该条件的步骤不得被标记完成/跳过")
                .isEqualTo(StepStatus.PENDING);
    }

    @Test
    void holdingsConditionAlsoStaysUnevaluableAndDoesNotCollapseDownstreamStep() {
        ChatClient chatClient = mock(ChatClient.class);
        ConditionEvaluator evaluator = evaluator(chatClient);
        List<Object> steps = steps("持仓>0", StepStatus.PENDING, true);

        evaluator.collapseRedundantConditionSteps(steps, contaminatedResults());

        assertThat(((OrchestrationStep) steps.get(1)).getStatus())
                .as("NOT_EVALUABLE 不得折叠条件步骤")
                .isEqualTo(StepStatus.PENDING);
        verifyNoInteractions(chatClient);
    }
}
