package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.orchestration.bridge.OrchestrationStateBridge;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.*;

/**
 * 编排Agent — 多意图编排的入口点
 *
 * <p>实现 {@link DomainHandler}，作为L0域路由的目标之一。
 * 管理编排生命周期的三种状态转换：
 * <ul>
 *   <li>新编排：PLANNING → 调用 StateGraph 生成计划并执行</li>
 *   <li>恢复编排：WAITING_USER → 检查相关性后恢复 StateGraph</li>
 *   <li>挂起编排：SUSPENDED → 用户意图切换，启动新编排</li>
 * </ul>
 *
 * <h3>v4.2 API Alignment</h3>
 * <ul>
 *   <li>Use graphResponseStream() → Flux&lt;GraphResponse&lt;NodeOutput&gt;&gt; instead of stream() → Flux&lt;NodeOutput&gt;</li>
 *   <li>OverAllState.value(key, Class) for type-safe access</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationAgent implements DomainHandler {

    private final CompiledGraph orchestrationGraph;
    private final OrchestrationStateService stateService;
    private final OrchestrationRelevance relevance;
    private final OrchestrationStateBridge stateBridge;

    public OrchestrationAgent(CompiledGraph orchestrationGraph,
                               OrchestrationStateService stateService,
                               OrchestrationRelevance relevance,
                               OrchestrationStateBridge stateBridge) {
        this.orchestrationGraph = orchestrationGraph;
        this.stateService = stateService;
        this.relevance = relevance;
        this.stateBridge = stateBridge;
    }

    // ==================== DomainHandler 实现 ====================

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        OrchestrationStateService.OrchestrationState state = stateService.getOrCheckExpired(sessionId);

        // EXECUTING: 当前步骤正在执行，将用户输入入队等待
        if (state != null && state.getStatus() == OrchestrationStatus.EXECUTING) {
            stateService.enqueuePendingInput(sessionId, userInput);
            log.info("[OrchestrationAgent.handle] Session={} EXECUTING, enqueued pending input", sessionId);
            return Flux.just(StreamChunk.chunk("ORCHESTRATION",
                "收到您的消息，当前步骤完成后将处理。"));
        }

        // WAITING_USER: 恢复编排（用户回答了等待中的问题）
        if (state != null && state.getStatus() == OrchestrationStatus.WAITING_USER) {
            // 用同一个 graphThreadId resume 编排图（图暂停在 waitUserNode）
            log.info("[OrchestrationAgent.handle] Session={} WAITING_USER, resuming orchestration", sessionId);
            return resumeOrchestrationAfterInterrupt(sessionId, userInput, state);
        }

        // SUSPENDED: 挂起的编排，用户输入是新意图，启动新编排
        if (state != null && state.getStatus() == OrchestrationStatus.SUSPENDED) {
            log.info("[OrchestrationAgent.handle] Session={} SUSPENDED, starting new orchestration", sessionId);
            return startOrchestration(sessionId, userInput);
        }

        // 无状态或已过期：启动新编排
        return startOrchestration(sessionId, userInput);
    }

    @Override
    public String getDomainName() {
        return "编排";
    }

    // ==================== 编排生命周期 ====================

    /**
     * 恢复中断的编排 — 用同一个 graphThreadId resume，图从 waitUserNode 继续
     *
     * <p>流程：
     * <ol>
     *   <li>从 OrchestrationState 取回 graphThreadId</li>
     *   <li>用 graphThreadId + 用户回答调用 graphResponseStream → 图从 waitUserNode 恢复</li>
     *   <li>waitUserNode → executeStepNode → domain agent → L2GraphTool(检测pending L2 threadId → resume L2)</li>
     * </ol>
     */
    private Flux<StreamChunk> resumeOrchestrationAfterInterrupt(String sessionId, String userInput,
                                                                  OrchestrationStateService.OrchestrationState extState) {
        log.info("[OrchestrationAgent.resumeOrchestrationAfterInterrupt] Session={}, userInput={}", sessionId, userInput);

        String graphThreadId = extState.getGraphThreadId();
        if (graphThreadId == null || graphThreadId.isEmpty()) {
            log.warn("[OrchestrationAgent] No graphThreadId saved, falling back to startOrchestration");
            return startOrchestration(sessionId, userInput);
        }

        log.info("[OrchestrationAgent.resumeOrchestrationAfterInterrupt] Resuming with graphThreadId={}", graphThreadId);

        // 构建恢复数据 — 用户回答作为新 message 注入
        Map<String, Object> resumeData = new LinkedHashMap<>();
        resumeData.put("messages", List.of(new UserMessage(userInput)));
        resumeData.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        // 清除 WAITING_QUESTION（已处理）
        resumeData.put(OrchestrationStateKeys.WAITING_QUESTION, "");

        // 更新外部状态
        extState.setStatus(OrchestrationStatus.EXECUTING);
        extState.setLatestUserInput(userInput);
        stateService.saveState(sessionId, extState);

        // 用同一个 graphThreadId resume — 图从 waitUserNode 继续
        RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();

        return orchestrationGraph.graphResponseStream(resumeData, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, graphThreadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    /**
     * 启动新编排 — 创建状态、构建输入、调用 StateGraph
     *
     * <p>关键设计：graphResponseStream 返回每个节点的 GraphResponse，
     * 中间节点的 isDone()=true 不代表图结束。我们用 Flux 操作符：
     * <ul>
     *   <li>中间 response → 发送进度 chunk</li>
     *   <li>Flux 完成时(doOnComplete) → 从 getState() 提取最终结果</li>
     * </ul>
     */
    private Flux<StreamChunk> startOrchestration(String sessionId, String userInput) {
        log.info("[OrchestrationAgent.startOrchestration] Session={}, input={}", sessionId, userInput);

        // 创建外部状态视图
        OrchestrationStateService.OrchestrationState state = new OrchestrationStateService.OrchestrationState();
        state.setStatus(OrchestrationStatus.PLANNING);
        state.setOriginalRequest(userInput);
        state.setLatestUserInput(userInput);
        stateService.saveState(sessionId, state);

        // 构建 StateGraph 输入 — messages 必须是 Message 对象，不能是 HashMap
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("messages", List.of(new UserMessage(userInput)));
        inputs.put(OrchestrationStateKeys.ORIGINAL_REQUEST, userInput);
        inputs.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        inputs.put(OrchestrationStateKeys.ORCH_STATUS, "PLANNING");

        // 每次新编排用唯一 threadId，避免 MemorySaver 残留旧状态
        String threadId = sessionId + "-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("[OrchestrationAgent.startOrchestration] Using fresh threadId={}", threadId);

        // 保存 graphThreadId 用于 resume
        state.setGraphThreadId(threadId);
        stateService.saveState(sessionId, state);

        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        return orchestrationGraph.graphResponseStream(inputs, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            // Flux 完成时追加最终结果 chunk
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, threadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    // ==================== GraphResponse 处理 ====================

    /**
     * 处理单个 GraphResponse — 只产出中间进度 chunk，不产出最终结果
     */
    private StreamChunk handleGraphResponse(GraphResponse<NodeOutput> response, String sessionId) {
        try {
            // 只发业务节点进度 chunk，不做中断检测
            // 中断检测统一由 extractFinalResult 在 Flux 结束时处理，避免重复 INTERRUPTED chunk
            var outputFuture = response.getOutput();
            if (outputFuture != null && outputFuture.isDone() && !outputFuture.isCompletedExceptionally()) {
                NodeOutput nodeOutput = outputFuture.get();
                if (nodeOutput != null && !nodeOutput.isEND()) {
                    syncState(sessionId);
                    String nodeName = nodeOutput.node();
                    log.info("[OrchestrationAgent] Node completed: {}", nodeName);
                    // 只对业务节点发进度 chunk，跳过框架内部节点
                    if (isUserFacingNode(nodeName)) {
                        return StreamChunk.chunk("ORCHESTRATION", describeNodeProgress(nodeName, sessionId));
                    }
                    return null;
                }
            }
            return null;
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.handleGraphResponse] Error", e);
            return null;
        }
    }

    /** 只对用户关心的业务节点发进度，跳过框架内部节点 */
    private static boolean isUserFacingNode(String nodeName) {
        if (nodeName == null) return false;
        if (nodeName.startsWith("_")) return false;
        if (nodeName.startsWith("__")) return false;
        if ("executeStepNode".equals(nodeName)) return false;
        if ("conditionCheckNode".equals(nodeName)) return false;
        return true;
    }

    /** 根据节点名生成用户友好的进度描述 */
    private String describeNodeProgress(String nodeName, String sessionId) {
        if (nodeName.equals("planNode")) return "📋 正在制定执行计划...";
        if (nodeName.equals("summarizeNode")) return "📝 正在生成汇总报告...";
        if (nodeName.endsWith("_agent")) return "⚙️ 正在执行: " + nodeName.replace("_agent", "");
        return "步骤完成: " + nodeName;
    }

    /**
     * Flux 完成后提取最终结果 — 从 CompiledGraph.getState() 取最终输出
     * 优先检测 L2 子图 interrupt (WAITING_QUESTION)，返回问题给用户
     */
    private StreamChunk extractFinalResult(String sessionId, String threadId) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) {
                    // 优先检查 L2 子图 interrupt → 返回问题给用户
                    String waitingQuestion = extractTextFromState(state, OrchestrationStateKeys.WAITING_QUESTION);
                    if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                        log.info("[OrchestrationAgent] L2 interrupt: question={}", waitingQuestion);
                        stateBridge.syncFromGraph(sessionId, state);
                        return StreamChunk.interrupted("ORCHESTRATION", waitingQuestion);
                    }

                    // 正常完成 — 提取 orch_outputContent
                    String content = extractTextFromState(state, "orch_outputContent");

                    log.info("[OrchestrationAgent] Final state keys: {}", state.data().keySet());
                    log.info("[OrchestrationAgent] Final orch_outputContent: {}", content);

                    stateBridge.syncFromGraph(sessionId, state);
                    return StreamChunk.complete("ORCHESTRATION", content);
                }
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.extractFinalResult] Error", e);
        }
        return StreamChunk.complete("ORCHESTRATION", "");
    }

    /** Extract text from state key — handles both String and AssistantMessage (ReactAgent outputKey) */
    private String extractTextFromState(OverAllState state, String key) {
        Object val = state.value(key).orElse(null);
        if (val == null) return "";
        if (val instanceof org.springframework.ai.chat.messages.Message msg) return msg.getText();
        return val.toString();
    }

    private void syncState(String sessionId) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(sessionId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) stateBridge.syncFromGraph(sessionId, state);
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.syncState] Error", e);
        }
    }

    /**
     * 检查中断信号 — 通过 CompiledGraph.getState() 读取 OverAllState
     */
    private StreamChunk checkInterruption(String sessionId) {
        try {
            // 必须用 graphThreadId（而非 sessionId）查询图状态
            OrchestrationStateService.OrchestrationState extState = stateService.get(sessionId);
            String graphThreadId = (extState != null) ? extState.getGraphThreadId() : null;
            if (graphThreadId == null || graphThreadId.isEmpty()) {
                log.debug("[OrchestrationAgent.checkInterruption] No graphThreadId for session={}", sessionId);
                return null;
            }
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot == null) return null;

            OverAllState state = snapshot.state();
            if (state == null) return null;

            // 检查是否有中断原因
            String interruptionReason = state.value(OrchestrationStateKeys.INTERRUPTION_REASON, "");
            if (interruptionReason != null && !interruptionReason.isEmpty() && !"null".equals(interruptionReason)) {
                String question = state.value(OrchestrationStateKeys.WAITING_QUESTION, "");
                log.info("[OrchestrationAgent.checkInterruption] Interruption: reason={}, question={}",
                    interruptionReason, question);

                stateBridge.syncFromGraph(sessionId, state);
                return StreamChunk.interrupted("ORCHESTRATION", question);
            }

            // 检查是否在中断节点暂停
            String nextNode = snapshot.next();
            if (nextNode != null && !nextNode.isEmpty() && !nextNode.equals("__END__")) {
                String question = state.value(OrchestrationStateKeys.WAITING_QUESTION, "");
                if (question != null && !question.isEmpty()) {
                    log.info("[OrchestrationAgent.checkInterruption] InterruptBefore at node={}, question={}",
                        nextNode, question);

                    stateBridge.syncFromGraph(sessionId, state);
                    return StreamChunk.interrupted("ORCHESTRATION", question);
                }
            }
        } catch (Exception e) {
            log.debug("[OrchestrationAgent.checkInterruption] Check failed", e);
        }
        return null;
    }
}
