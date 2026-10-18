/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.fast.FastIntentCheckpoint;
import com.openjiuwen.agents.intent.fast.FastIntentConfig;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationKind;
import com.openjiuwen.agents.intent.fast.FastIntentInvocationState;
import com.openjiuwen.agents.intent.fast.FastIntentRail;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.Session;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Security / injection / boundary / projection probes for the fast-intent production code.
 * 单元测试，落在 bank-demo-common（跨包契约测试，只依赖 public 生产 API）。
 *
 * <p>Red tests assert the <em>expected</em> behaviour and fail while the defect exists;
 * the green test records the unsanitized pass-through fact.
 *
 * @since 0.1.2
 */
class FastIntentSecurityTest {
    private static final IntentMatcher FIRST = context -> List
            .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0));

    private static IntentSuite suite() {
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer()).matcher(FIRST).build();
        suite.replaceCatalog(new IntentCatalogInput(
                List.of(), List
                        .of(new CustomIntentRegistration("balance", "balance",
                                context -> new InvokeToolAction("a2a_delegate",
                                        Map.of("agentName", "balance", "remoteInput", context.routingSemantic())))),
                null));
        return suite;
    }

    private static AgentCallbackContext context(FastIntentInvocationState state, EventInputs inputs) {
        Map<String, Object> extra = new LinkedHashMap<>();
        if (state != null) {
            extra.put("run_context", Map.of(FastIntentInvocationState.KEY, state));
        }
        return AgentCallbackContext.builder().inputs(inputs).extra(extra).build();
    }

    private static ModelCallInputs messages() {
        return ModelCallInputs.builder().messages(new ArrayList<>(List.of(new UserMessage("余额"))))
                .tools(new ArrayList<>()).build();
    }

    @Test
    void nullSessionIdFromNonNullSessionShouldNotThrow() {
        // session 非 null 但 getSessionId() 返回 null：slow 路径 IntentRoutingRail 判空并退回 ""，
        // fast 路径 FastIntentRail 只判 session==null，null 进入 TaskCountContext 构造触发未捕获 NPE。
        Session session = mock(Session.class);
        when(session.getSessionId()).thenReturn(null);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        callback.setSession(session);
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> {
            observed.set(c);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);
        assertThatCode(() -> rail.beforeModelCall(callback)).as("sessionId 为 null 时应视同空串继续，不抛 NPE")
                .doesNotThrowAnyException();
        assertThat(observed.get().conversationId()).isEmpty();
    }

    @Test
    void directiveInjectionIntoUnmodifiableMessagesShouldNotThrow() {
        // NEW_REQUEST + SINGLE + a2a_delegate：apply() 对 inputs.getMessages() 原地 add directive，
        // 不可变 List 抛 UnsupportedOperationException（未捕获）。
        DeepAgent agent = new DeepAgent(null, DeepAgentConfig.builder().build(), null);
        Model selected = mock(Model.class);
        agent.getAgent().setLlm(selected);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"),
                ModelCallInputs.builder().messages(List.of(new UserMessage("余额"))) // 不可变
                        .tools(new ArrayList<>()).build());
        callback.setAgent(agent.getAgent());
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.SINGLE,
                FIRST);
        assertThatCode(() -> rail.beforeModelCall(callback)).as("不可变 messages 应被安全处理，不抛 UOE")
                .doesNotThrowAnyException();
    }

    @Test
    void queryRestoreIntoUnmodifiableMessagesShouldNotThrow() {
        // TRUSTED_RECLASSIFICATION restoreQueryOnce() 恢复 query 时原地 add，依赖 messages 可变。
        FastIntentInvocationState state = new FastIntentInvocationState(
                FastIntentInvocationKind.TRUSTED_RECLASSIFICATION, "余额", FastIntentCheckpoint.empty());
        AgentCallbackContext callback = context(state,
                ModelCallInputs.builder().messages(List.of(new UserMessage("上一轮"))) // 不可变
                        .tools(new ArrayList<>()).build());
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.MULTIPLE,
                FIRST);
        assertThatCode(() -> rail.beforeModelCall(callback)).as("恢复 query 时不可变 messages 应被安全处理，不抛 UOE")
                .doesNotThrowAnyException();
    }

    @Test
    void sessionIdPropagatesUnsanitizedToRecognizer() {
        // 现状记录（非 red-first）：sessionId 无任何校验/消毒，原样作为 conversationId 传给 recognizer（下游 LLM），
        // 同时进入 FastIntentRail / IntentResolutionKernel 多条 log.info —— log injection + 敏感信息出边界载体。
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> {
            observed.set(c);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);
        Session session = mock(Session.class);
        String malicious = "sid-1\n[INJECTED] 伪造日志行\t\r\u0000%c{xxx}";
        when(session.getSessionId()).thenReturn(malicious);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        callback.setSession(session);
        rail.beforeModelCall(callback);
        assertThat(observed.get().conversationId()).as("sessionId 应原样透传（暴露无消毒事实）").isEqualTo(malicious);
    }

    @Test
    void recognizerRuntimeExceptionShouldBeContainedNotPropagated() {
        // A1：recognizer 是快路径三个 SPI 里唯一未被兜底 unchecked 异常的。
        // IntentResolutionKernel 对 matcher.match / resultFunction.apply 都包了 FutureTask，
        // 把 RuntimeException 转 ExecutionException 兜底（注释明说 "keeps SPI defects mappable
        // without catching RuntimeException"）；FastIntentRail 对 recognizer.recognize 只 catch
        // 受检的 TaskCountRecognitionException，第三方实现抛 RuntimeException 会直接穿透
        // beforeModelCall、中断整条 Rail 链与当次请求。
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> {
            throw new IllegalStateException("third-party recognizer defect");
        }, FIRST);
        assertThatCode(() -> rail.beforeModelCall(callback))
                .as("第三方 TaskCountRecognizer 抛 RuntimeException 时应被兜底降级，不向上穿透 beforeModelCall")
                .doesNotThrowAnyException();
    }

    @Test
    void projectionDoesNotSplitSurrogatePair() {
        // #310：businessMessages 对长文本按 UTF-16 code unit truncate(substring(0, 4000))，
        // 截断点恰落在 emoji 代理对中间会劈出孤立 high surrogate，破坏序列化。
        String emoji = "😀"; // U+1F600，代理对 \uD83D\uDE00
        String text = "a".repeat(3999) + emoji; // 4001 code unit，emoji 跨 index 3999-4000
        List<Object> history = new ArrayList<>();
        history.add(new UserMessage(text));
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), ctx -> {
            observed.set(ctx);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);
        ModelCallInputs inputs = ModelCallInputs.builder().messages(history).tools(new ArrayList<>()).build();
        rail.beforeModelCall(context(FastIntentInvocationState.newRequest("余额"), inputs));

        String projected = observed.get().messages().get(0).content();
        assertThat(projected).as("有界 UTF-16 投影不能切开代理对").isEqualTo("a".repeat(3999));
        char last = projected.charAt(projected.length() - 1);
        assertThat(Character.isHighSurrogate(last))
                .as("投影截断不应在 emoji 代理对中间切断，产生孤立 high surrogate").isFalse();
    }

    @Test
    void projectionPreservesACompleteSurrogatePairThatFitsTheBudget() {
        String text = "a".repeat(3998) + "😀";
        assertThat(projectText(text)).isEqualTo(text).hasSize(4000);
    }

    @Test
    void projectionCapsLongBmpTextAtFourThousandUnits() {
        assertThat(projectText("b".repeat(4001))).isEqualTo("b".repeat(4000));
    }

    private static String projectText(String text) {
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), ctx -> {
            observed.set(ctx);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);
        ModelCallInputs inputs = ModelCallInputs.builder().messages(List.of(new UserMessage(text)))
                .tools(new ArrayList<>()).build();
        rail.beforeModelCall(context(FastIntentInvocationState.newRequest("余额"), inputs));
        assertThat(observed.get()).isNotNull();
        return observed.get().messages().get(0).content();
    }
}
