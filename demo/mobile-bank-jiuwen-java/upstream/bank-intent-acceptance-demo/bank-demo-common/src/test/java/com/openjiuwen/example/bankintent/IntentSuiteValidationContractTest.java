/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.exception.IntentInitializationException;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.AgentCardInput;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentChangeSignal;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.spi.IntentResultFunction;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * FEAT-020 配置校验 / 输入校验 / 失败传播契约补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-J1 / S-K1~S-K10。其中 S-J1 按需求 §2.2「稳定 Agent 目标引用」
 * 期望写断言，用于暴露当前实现缺口（运行会 FAIL）；其余验证防御正确（应 PASS），用于钉住契约。
 */
class IntentSuiteValidationContractTest {
    private static final IntentResultFunction RETURN_SELECTED = context -> new ReturnAction("ok");

    // ---------------------------------------------------------------------------------------------
    // S-J1：空 remoteAgentId 不校验（疑似缺陷，期望 FAIL）
    // ---------------------------------------------------------------------------------------------

    /**
     * S-J1：空 remoteAgentId 在 AgentCardInput 构造期被拒绝（防御正确，但异常类型不统一）。
     *
     * <p>remoteAgentId 的 null/blank 校验发生在 {@code AgentCardInput} compact constructor
     * （requireText），抛 {@link IllegalArgumentException}；agentCard 为 null 抛 NPE。这与其他目录
     * 校验（重复 ID、空 description、null resultFunction，走 IntentInitializationException）异常类型
     * 不一致——调用方组装目录时需同时处理 IllegalArgumentException 与 IntentInitializationException
     * 两种类型，无法统一按 initializer 契约 catch。属一致性观察，非功能缺陷。
     */
    @Test
    void blankRemoteAgentIdShouldBeRejectedAtAssembly() {
        AgentCard card = card(List.of(skill("balance", List.of("text/plain"))));

        assertAll(
                () -> assertThatThrownBy(() -> replaceCatalog(card, null))
                        .as("null remoteAgentId 应在 AgentCardInput 构造期被拒绝")
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> replaceCatalog(card, "  "))
                        .as("blank remoteAgentId 应在 AgentCardInput 构造期被拒绝")
                        .isInstanceOf(IllegalArgumentException.class));
    }

    // ---------------------------------------------------------------------------------------------
    // S-K1~S-K3：输入校验负向分支（防御正确，期望 PASS）
    // ---------------------------------------------------------------------------------------------

    @Test
    void missingSemanticKeyShouldFail() {
        IntentSuite suite = emptyMatcherSuite();
        assertThat(suite.resolve(Map.of(), Map.of()).status())
                .as("inputs 缺 semantic 键应在 create 阶段转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    @Test
    void nonStringSemanticShouldFail() {
        IntentSuite suite = emptyMatcherSuite();
        assertThat(suite.resolve(Map.of("semantic", List.of("x")), Map.of()).status())
                .as("semantic 非字符串应在 create 阶段转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    @Test
    void nullInputsShouldFail() {
        IntentSuite suite = emptyMatcherSuite();
        assertThat(suite.resolve(null, Map.of()).status())
                .as("inputs 为 null 应转 FAILED 而非泄漏 NPE")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-K4~S-K5：失败不触发 fallback（§2.8 MUST，期望 PASS）
    // ---------------------------------------------------------------------------------------------

    @Test
    void blankSemanticWithFallbackShouldFailNotFallback() {
        IntentSuite suite = emptyMatcherSuite();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("candidate", "candidate", RETURN_SELECTED)),
                new CustomIntentRegistration("fallback", "fallback", RETURN_SELECTED)));

        assertThat(suite.resolve(Map.of("semantic", "  "), Map.of()).status())
                .as("输入无效 + 已配 fallback 应为 FAILED，不得误判为未匹配而走 fallback")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    @Test
    void resultFunctionExceptionWithFallbackShouldFailNotFallback() {
        CustomIntentRegistration broken = new CustomIntentRegistration("broken", "broken", context -> {
            throw new IllegalStateException("result function defect");
        });
        CustomIntentRegistration fallback = new CustomIntentRegistration("fallback", "fallback", RETURN_SELECTED);
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List
                        .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0)))
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(), List.of(broken), fallback));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("结果函数异常 + 已配 fallback 应为 FAILED，不得触发 fallback")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-K6~S-K9：配置校验负向分支（防御正确，期望 PASS）
    // ---------------------------------------------------------------------------------------------

    @Test
    void blankDescriptionCustomIntentShouldBeRejected() {
        assertThatThrownBy(() -> emptyMatcherSuite().replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("id", "  ", RETURN_SELECTED)), null)))
                .as("可匹配 custom intent 的 description 为空应被拒绝")
                .isInstanceOf(IntentInitializationException.class);
    }

    @Test
    void nullResultFunctionCustomIntentShouldBeRejected() {
        assertThatThrownBy(() -> emptyMatcherSuite().replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("id", "desc", null)), null)))
                .as("custom intent 的 resultFunction 为 null 应被拒绝")
                .isInstanceOf(IntentInitializationException.class);
    }

    @Test
    void nullFallbackResultFunctionShouldBeRejected() {
        assertThatThrownBy(() -> emptyMatcherSuite().replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(), new CustomIntentRegistration("fallback", "", null))))
                .as("fallback 的 resultFunction 为 null 应被拒绝")
                .isInstanceOf(IntentInitializationException.class);
    }

    @Test
    void crossSourceDuplicateIntentIdShouldBeRejected() {
        AgentCard card = card(List.of(skill("balance", List.of("text/plain"))));
        CustomIntentRegistration conflicting = new CustomIntentRegistration(
                "a2a:bank-agent:balance", "conflicting custom intent", RETURN_SELECTED);

        assertThatThrownBy(() -> emptyMatcherSuite().replaceCatalog(new IntentCatalogInput(
                List.of(new AgentCardInput(card, "bank-agent")), List.of(conflicting), null)))
                .as("Agent Card 生成的意图 ID 与 custom intent ID 冲突应被拒绝")
                .isInstanceOf(IntentInitializationException.class);
    }

    // ---------------------------------------------------------------------------------------------
    // S-K10：IntentChangeSignal 工具类分支（防御正确，期望 PASS）
    // ---------------------------------------------------------------------------------------------

    @Test
    void intentChangeSignalUtilityBranches() {
        assertThatThrownBy(() -> IntentChangeSignal.of(null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IntentChangeSignal.of("  ", null))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> signal = IntentChangeSignal.of("new semantic", null);
        assertThat(signal.get(IntentChangeSignal.STATUS_KEY)).isEqualTo(IntentChangeSignal.STATUS);
        assertThat(signal).doesNotContainKey(IntentChangeSignal.MESSAGE_KEY);

        Map<String, Object> withMessage = IntentChangeSignal.of("s", "why");
        assertThat(withMessage.get(IntentChangeSignal.MESSAGE_KEY)).isEqualTo("why");

        assertThat(IntentChangeSignal.matches(signal)).isTrue();
        assertThat(IntentChangeSignal.matches(Map.of())).isFalse();
        assertThat(IntentChangeSignal.matches("not a map")).isFalse();

        assertThat(IntentChangeSignal.latestSemantic(signal)).contains("new semantic");
        assertThat(IntentChangeSignal.latestSemantic(Map.of("status", "INTENT_CHANGED"))).isEmpty();
        assertThat(IntentChangeSignal.latestSemantic(
                Map.of("status", "INTENT_CHANGED", "latestSemantic", 123))).isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // S-K11：Agent Card 全部 Skill 均为非 text 模态 → 候选为空（防御正确）
    // ---------------------------------------------------------------------------------------------

    @Test
    void allNonTextSkillsProduceEmptyCatalog() {
        AgentCard card = card(List.of(skill("voice", List.of("audio/wav")), skill("image", List.of("image/png"))));

        IntentSuite suite = emptyMatcherSuite();
        suite.replaceCatalog(new IntentCatalogInput(List.of(new AgentCardInput(card, "bank-agent")), List.of(), null));

        assertThat(suite.snapshot().initializedIntents().matchableIntents())
                .as("全部 skill 均为非 text 模态时应被过滤，候选为空")
                .isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private static IntentSuite emptyMatcherSuite() {
        return IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List.of())
                .build();
    }

    private static long replaceCatalog(AgentCard card, String remoteAgentId) {
        return emptyMatcherSuite().replaceCatalog(new IntentCatalogInput(
                List.of(new AgentCardInput(card, remoteAgentId)), List.of(), null));
    }

    private static AgentCard card(List<AgentSkill> skills) {
        return AgentCard.builder().name("Bank Agent").description("Banking operations").version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, null))
                .defaultInputModes(List.of("text/plain"))
                .defaultOutputModes(List.of("text/plain"))
                .skills(skills)
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://bank/a2a", null, "1.0")))
                .build();
    }

    private static AgentSkill skill(String id, List<String> inputModes) {
        return new AgentSkill(id, id + " skill", id + " request", List.of("banking"),
                List.of("balance".equals(id) ? "how much money" : "send money"), inputModes, null, null);
    }
}
