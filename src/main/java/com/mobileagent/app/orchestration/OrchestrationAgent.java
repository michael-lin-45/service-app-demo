package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 编排Agent — 多意图编排的入口点。
 *
 * <p>实现 {@link DomainHandler}，作为L0域路由的目标之一。
 * 精简后的职责仅限于：读取编排状态 → 按状态路由到对应的处理组件。
 * <ul>
 *   <li>EXECUTING → 丢弃输入，提示等待</li>
 *   <li>WAITING_USER → 委派 {@link WaitingUserDecomposer} 拆解输入并恢复图</li>
 *   <li>无状态 → 委派 {@link GraphRunner} 启动新编排</li>
 * </ul>
 *
 * <p>ORCH_STATUS 直接从图状态 OverAllState 读取（单一真源），不再使用外部状态缓存。
 * graphThreadId 从 SessionStateStore 读取（D1-persist: 吸收原 OrchestrationStateService）。
 */
@Slf4j
@Component
public class OrchestrationAgent implements DomainHandler {

    private final WaitingUserDecomposer waitingUserDecomposer;
    private final GraphRunner graphRunner;
    private final CompiledGraph orchestrationGraph;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final ClarifyPeerDomainResolver clarifyPeerResolver;

    public OrchestrationAgent(WaitingUserDecomposer waitingUserDecomposer,
                               GraphRunner graphRunner,
                               CompiledGraph orchestrationGraph,
                               MemorySessionStateStoreAdapter globalSessionStore,
                               ClarifyPeerDomainResolver clarifyPeerResolver) {
        this.waitingUserDecomposer = waitingUserDecomposer;
        this.graphRunner = graphRunner;
        this.orchestrationGraph = orchestrationGraph;
        this.globalSessionStore = globalSessionStore;
        this.clarifyPeerResolver = clarifyPeerResolver;
    }

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        String graphThreadId = globalSessionStore.getGraphThreadId(sessionId);

        // Read ORCH_STATUS from graph state (single source of truth)
        String orchStatus = globalSessionStore.readOrchStatus(sessionId, orchestrationGraph);

        if (OrchestrationStatus.EXECUTING.name().equals(orchStatus)) {
            log.info("[OrchestrationAgent.handle] Session={} EXECUTING, input dropped", sessionId);
            return Flux.just(StreamChunk.chunk("ORCHESTRATION", "当前步骤执行中，请稍候..."));
        }

        if (OrchestrationStatus.WAITING_USER.name().equals(orchStatus)) {
            log.info("[OrchestrationAgent.handle] Session={} WAITING_USER, decomposing input", sessionId);
            // CLARIFY domain check — 绕过 decompose，直接 resume chatAgent
            // chatAgent 的 AskUserTool 触发 WAITING_USER 时，用户回答应直接回传给 chatAgent，
            // 不经 decompose LLM（decompose 可能将回答误判为新意图）
            String currentStepDomain = globalSessionStore.readCurrentStepDomain(sessionId, orchestrationGraph);
            if (clarifyPeerResolver.isClarifyPeer(currentStepDomain)) {
                log.info("[OrchestrationAgent.handle] WAITING_USER on CLARIFY step, bypassing decompose");
                Map<String, Object> resumeData = buildClarifyResumeData(graphThreadId, userInput);
                return graphRunner.resumeGraph(sessionId, graphThreadId, userInput, resumeData);
            }
            return waitingUserDecomposer.handle(sessionId, userInput, graphThreadId);
        }

        // No state or other status → start new orchestration
        return graphRunner.startOrchestration(sessionId, userInput);
    }

    @Override
    public String getDomainName() {
        return "编排";
    }

    /**
     * 构建 CLARIFY 步骤的 resume 数据 — 用户回答直接回传给 chatAgent，不经 decompose。
     *
     * <p>C3+ fix: 调用 step.applyAnswerInput(userInput) 将用户回答写入 step.rewrittenInput。
     * StepPreparator 在 resume 时读取 step.getRewrittenInput() 构建 messages，
     * 如果不调用 applyAnswerInput，StepPreparator 会用原始输入覆盖 messages，用户回答丢失。
     *
     * <p>与 WaitingUserDecomposer.applyDecomposeOperations 同模式：
     * 读 state → 找 step → 修改 step → 写回 STEPS。
     */
    private Map<String, Object> buildClarifyResumeData(String graphThreadId, String userInput) {
        Map<String, Object> data = new LinkedHashMap<>();

        // ★ C3+ fix: Apply user's answer to step.rewrittenInput before resume.
        // Without this, StepPreparator reads the original rewrittenInput (not the user's
        // answer) and overwrites messages, causing the user's answer to be lost.
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null && snapshot.state() != null) {
                OverAllState state = snapshot.state();
                int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
                @SuppressWarnings("unchecked")
                List<Object> steps = new ArrayList<>(
                    (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of()));
                OrchestrationStep step = StepFinder.findAtIndex(steps, currentIdx).orElse(null);
                if (step != null) {
                    String waitingQuestion = step.getWaitingQuestion();
                    step.applyAnswerInput(userInput);
                    data.put(OrchestrationStateKeys.STEPS, steps);
                    log.info("[buildClarifyResumeData] Applied answer to step: stepId={}, waitingQuestion='{}', newRewrittenInput='{}'",
                        step.getStepId(), waitingQuestion, step.getRewrittenInput());
                } else {
                    log.warn("[buildClarifyResumeData] Step not found at index {} — answer not applied to step", currentIdx);
                }
            }
        } catch (Exception e) {
            log.warn("[buildClarifyResumeData] Failed to apply answer to step: {}", e.getMessage());
        }

        data.put("messages", List.of(new UserMessage(userInput)));
        data.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        data.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        data.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        return data;
    }
}
