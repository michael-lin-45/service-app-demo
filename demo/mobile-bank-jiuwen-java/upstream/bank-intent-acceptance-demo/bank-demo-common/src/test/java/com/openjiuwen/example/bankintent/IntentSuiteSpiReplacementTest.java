/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentRoutingRail;
import com.openjiuwen.agents.intent.exception.IntentInitializationException;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.NoIntentResultArguments;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.spi.IntentInitializer;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.agents.intent.spi.IntentResultFunction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FEAT-020 SPI 替换扩展场景（单元测试，落在 bank-demo-common，依赖 agent-core-ext-intent-suite）。
 *
 * <p>对应测试计划 §9.3 的 S-B1 / S-C1 / S-C2 / S-D1 / S-E1 / S-E2。其中 S-B1、S-D1 按需求/设计
 * 文档期望写断言，用于暴露当前实现缺口（运行会 FAIL）；其余验证框架防御是否生效（应 PASS）。
 */
class IntentSuiteSpiReplacementTest {
    private static final IntentResultFunction RETURN_SELECTED = context -> new ReturnAction(
            context.selectedIntent().orElseThrow().id());

    /**
     * S-D1：matchThreshold 越界不校验。
     *
     * <p>需求 §2.4 MUST「未配置有效阈值时应在初始化/装配阶段失败」。当前 IntentSuiteConfig 只校验
     * Double.isFinite，负阈值 / 大于 1 的阈值静默通过，改变命中的行为。期望：越界即抛 IllegalArgumentException。
     */
    @Test
    void thresholdOutsideUnitRangeShouldBeRejectedAtAssembly() {
        assertAll(
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().matchThreshold(-1.0).build())
                        .as("负阈值应被拒绝，否则候选 score >= -1 恒成立、永远命中首选")
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().matchThreshold(1.5).build())
                        .as("大于 1 的阈值应被拒绝")
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> IntentSuiteConfig.builder().matchThreshold(2.0).build())
                        .as("大于 1 的阈值应被拒绝，否则永不命中")
                        .isInstanceOf(IllegalArgumentException.class));
    }

    /**
     * S-B1：Suite 层递归守卫缺失。
     *
     * <p>L2 §5.2 / 测试计划 §2：InvokeToolAction.toolName 再次指向 intent_match 应被拒绝。当前递归守卫
     * 只在 IntentRoutingRail.routeInvokeAction，IntentSuite.isValidAction 只查 toolName 非空、不拦截
     * intent_match，故直接调用 suite.resolve 会得到 MATCHED 而非 FAILED。期望：Suite 层即 FAILED。
     */
    @Test
    void suiteShouldRejectRecursiveIntentMatchTarget() {
        IntentSuite suite = suite(context -> new InvokeToolAction(IntentRoutingRail.TOOL_NAME, Map.of()));

        IntentDecision decision = suite.resolve(Map.of("semantic", "x"), Map.of());

        assertThat(decision.status())
                .as("InvokeToolAction 目标再次指向 intent_match 应在 Suite 层即被拒绝")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    /**
     * S-C1：引用相等陷阱（防御正确，但日志不可诊断）。
     *
     * <p>isValidMatch 用 candidate == selected（引用相等，非 id 相等）。返回值相等但引用不同的
     * IntentDefinition 会被判 FAILED。这是框架防御正确；但日志只有一条笼统的
     * "Intent matcher returned an intent outside the catalog"，无法区分「外部对象」与「过期快照」。
     */
    @Test
    void foreignReferenceMatchIsRejected() {
        IntentDefinition foreign = new IntentDefinition("intent", "intent description", RETURN_SELECTED,
                NoIntentResultArguments.INSTANCE);
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List.of(foreign))
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", RETURN_SELECTED)), null));

        assertThat(suite.resolve(Map.of("semantic", "pay"), Map.of()).status())
                .as("返回值相等但引用不同的 IntentDefinition 应被拒绝")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    /**
     * S-C2：有状态 matcher 在 replaceCatalog 后返回过期快照实例（防御正确）。
     *
     * <p>matcher 首次调用缓存 matchableIntents() 快照，之后不刷新；replaceCatalog 后仍返回旧快照里的
     * 实例，因引用不等被 isValidMatch 拒绝。期望：FAILED，框架防御生效。
     */
    @Test
    void statefulMatcherReturningStaleSnapshotIsRejected() {
        AtomicReference<List<IntentDefinition>> cached = new AtomicReference<>();
        IntentMatcher stateful = context -> {
            List<IntentDefinition> snapshot = cached.get();
            if (snapshot == null) {
                snapshot = context.catalogSnapshot().initializedIntents().matchableIntents();
                cached.set(snapshot);
            }
            return snapshot.isEmpty() ? List.of() : List.of(snapshot.get(0));
        };
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(stateful)
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("old", "old description", RETURN_SELECTED)), null));
        // 预热：让 matcher 缓存 version=1 的 "old" 实例
        suite.resolve(Map.of("semantic", "warm"), Map.of());
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("new", "new description", RETURN_SELECTED)), null));

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("有状态 matcher 返回过期快照实例应被拒绝")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    /**
     * S-E1：硬编码 initializer 无视 empty 入参（防御正确）。
     *
     * <p>build() 用 IntentCatalogInput.empty() 调 initializer 并要求「初始目录必须为空」。硬编码目录
     * （无视入参）的 initializer 永远无法通过 build。期望：build 抛 IntentInitializationException。
     */
    @Test
    void hardcodedInitializerIgnoringEmptyInputFailsBuild() {
        IntentInitializer hardcoded = (config, catalog) -> new InitializedIntents(
                List.of(new IntentDefinition("fixed", "fixed description", RETURN_SELECTED,
                        NoIntentResultArguments.INSTANCE)),
                null);

        assertThatThrownBy(() -> IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(hardcoded).matcher(context -> List.of()).build())
                .as("无视 empty 入参、硬编码目录的 initializer 应在 build 阶段失败")
                .isInstanceOf(IntentInitializationException.class);
    }

    /**
     * S-E2：initializer 抛非受控异常（旧版本保留，但异常类型不统一）。
     *
     * <p>replaceCatalog 不包住 initializer.initialize()。自定义 initializer 抛 NPE 会原样泄漏（非
     * IntentInitializationException），调用方无法统一 catch；旧版本保留（current.set 未执行）。
     * 期望：旧版本保留成立；异常类型统一为 IntentInitializationException（当前是 NPE，见断言）。
     */
    @Test
    void initializerUncheckedExceptionLeaksRawAndKeepsOldVersion() {
        AtomicInteger calls = new AtomicInteger();
        IntentInitializer stateful = (config, catalog) -> {
            int n = calls.getAndIncrement();
            if (n == 0) {
                return new InitializedIntents(List.of(), null);
            }
            if (n == 1) {
                return new InitializedIntents(List.of(new IntentDefinition("one", "one description",
                        RETURN_SELECTED, NoIntentResultArguments.INSTANCE)), null);
            }
            throw new NullPointerException("initializer defect");
        };
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(stateful).matcher(context -> List.of()).build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("one", "one description", RETURN_SELECTED)), null));

        assertThatThrownBy(() -> suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("two", "two description", RETURN_SELECTED)), null)))
                .as("initializer 抛出的非 IntentInitializationException 会原样泄漏")
                .isInstanceOf(NullPointerException.class);
        assertThat(suite.snapshot().version())
                .as("初始化失败应保留旧版本")
                .isEqualTo(1L);
    }

    private static IntentSuite suite(IntentResultFunction resultFunction) {
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> List
                        .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0)))
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", resultFunction)), null));
        return suite;
    }
}
