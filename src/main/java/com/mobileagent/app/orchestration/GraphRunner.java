package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.banking.BalanceAccountSelector;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.i18n.Messages;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import com.mobileagent.app.router.domain.DomainRouter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.*;

/**
 * Manages graph execution lifecycle — start, resume, and final result extraction.
 *
 * <p>Encapsulates the StateGraph interaction patterns:
 * <ul>
 *   <li>{@link #startOrchestration} — new orchestration: scan L1, build inputs, execute graph</li>
 *   <li>{@link #resumeGraph} — resume after decompose/replan/terminal fallback</li>
 * </ul>
 *
 * <p>Both methods share the same flux pattern: graph stream + sink merge + final result extraction.
 *
 * <p>ORCH_STATUS 的唯一真源是图状态 OverAllState。此组件只保存 graphThreadId（定位图），
 * 不再维护外部状态缓存，也不再调用任何 syncFromGraph。
 * D1-persist: graphThreadId 委托到 SessionStateStore（通过 globalSessionStore Facade）。
 */
@Slf4j
@Component
public class GraphRunner {

    private final CompiledGraph orchestrationGraph;
    private final StepResultSinkRegistry sinkRegistry;
    private final DomainRouter domainRouter;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final OrchestrationProperties orchestrationProperties;
    private final L1InterruptScanner l1InterruptScanner;

    public GraphRunner(CompiledGraph orchestrationGraph,
                       StepResultSinkRegistry sinkRegistry,
                       DomainRouter domainRouter,
                       MemorySessionStateStoreAdapter globalSessionStore,
                       OrchestrationProperties orchestrationProperties,
                       L1InterruptScanner l1InterruptScanner) {
        this.orchestrationGraph = orchestrationGraph;
        this.sinkRegistry = sinkRegistry;
        this.domainRouter = domainRouter;
        this.globalSessionStore = globalSessionStore;
        this.orchestrationProperties = orchestrationProperties;
        this.l1InterruptScanner = l1InterruptScanner;
    }

    /**
     * Localized conversation-history label injected ahead of planner history (F8).
     */
    static String historyLabel(boolean english) {
        return english ? "[Conversation History]" : "【对话历史】";
    }

    /**
     * Start new orchestration — scan L1 interrupts, build graph inputs, execute StateGraph.
     */
    public Flux<StreamChunk> startOrchestration(String sessionId, String userInput) {
        log.info("[GraphRunner.startOrchestration] Session={}, input={}", sessionId, userInput);

        L1InterruptScanner.L1InterruptScanResult l1ScanResult = l1InterruptScanner.scan(sessionId, userInput);

        String l1InterruptSummary = l1ScanResult.summary();

        int orchMaxMessages = orchestrationProperties.getGlobal().getOrchMaxMessages();
        com.mobileagent.app.i18n.TurnContext.Frozen frozen = com.mobileagent.app.i18n.TurnContext.current();
        if (frozen == null) {
            frozen = com.mobileagent.app.i18n.TurnContext.soleForSession(sessionId);
        }
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(
            frozen != null ? frozen.locale() : "zh-CN");
        String conversationHistory = globalSessionStore.formatRecentItems(sessionId, orchMaxMessages, english);
        List<org.springframework.ai.chat.messages.Message> plannerMessages = new ArrayList<>();
        if (l1InterruptSummary != null && !l1InterruptSummary.isEmpty()) {
            plannerMessages.add(new UserMessage(l1InterruptSummary));
            log.info("[GraphRunner.startOrchestration] Injected L1 interrupt context into PlannerAgent input");
        }
        if (conversationHistory != null && !"(无历史对话)".equals(conversationHistory)
                && !"(no history)".equals(conversationHistory)) {
            plannerMessages.add(new UserMessage(historyLabel(english) + "\n" + conversationHistory));
            log.info("[GraphRunner.startOrchestration] Injected {} messages of conversation history into PlannerAgent input",
                orchMaxMessages);
        }
        plannerMessages.add(new UserMessage(userInput));

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("messages", plannerMessages);
        inputs.put(OrchestrationStateKeys.ORIGINAL_REQUEST, userInput);
        inputs.put(OrchestrationStateKeys.RAW_TURN_INPUT, userInput);
        inputs.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        inputs.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.PLANNING.name());
        inputs.put(OrchestrationStateKeys.ORCH_PLAN_FAILED, false);
        inputs.put(OrchestrationStateKeys.STEP_PUBLIC_RESULTS, Map.of());
        inputs.put(OrchestrationStateKeys.SESSION_ID, sessionId);
        if (frozen != null) {
            inputs.put(OrchestrationStateKeys.TURN_LOCALE, frozen.locale());
            inputs.put(OrchestrationStateKeys.TURN_ID, frozen.turnId());
            if (frozen.productCode() != null) {
                inputs.put(OrchestrationStateKeys.PRODUCT_CODE, frozen.productCode());
            }
            if (!frozen.productCodes().isEmpty()) {
                inputs.put(OrchestrationStateKeys.PRODUCT_CODES, frozen.productCodes());
            }
        }
        inputs.put(OrchestrationStateKeys.LAST_BUSINESS_TYPE, "");
        inputs.put(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE, "");

        if (!l1ScanResult.cancelledL1Intents().isEmpty()) {
            List<Map<String, String>> cancelledList = l1ScanResult.cancelledL1Intents().stream()
                .map(c -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("intent", c.intent());
                    m.put("domain", c.domain());
                    m.put("threadId", c.threadId());
                    return m;
                })
                .toList();
            inputs.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, cancelledList);
            log.info("[GraphRunner.startOrchestration] Stored {} cancelled L1 intents in graph state inputs",
                cancelledList.size());
        }

        String threadId = sessionId + "-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("[GraphRunner.startOrchestration] Using fresh threadId={}", threadId);

        inputs.put(OrchestrationStateKeys.GRAPH_THREAD_ID, threadId);

        // D1-persist: save graphThreadId to SessionStateStore (via Facade)
        globalSessionStore.saveGraphThreadId(sessionId, threadId);

        RunnableConfig config = executionConfig(threadId, sessionId);
        Sinks.Many<StreamChunk> sink = sinkRegistry.register(threadId);

        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(inputs, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                sink.tryEmitComplete();
                log.info("[GraphRunner] Graph stream completed, sink completed for threadId={}", threadId);
            })
            .doOnError(e -> sink.tryEmitComplete());

        return Flux.merge(graphFlux, sinkRegistry.getFlux(threadId))
            .concatWith(Flux.defer(() -> Flux.fromIterable(extractFinalResult(sessionId, threadId))))
            .doFinally(sig -> {
                finishOrchestrationTrace(config, sig);
                sinkRegistry.unregister(threadId);
            });
    }

    /**
     * Resume graph after decompose/replan/terminal fallback.
     *
     * @param resumeData state updates to inject on resume (null = state already updated via updateState)
     */
    public Flux<StreamChunk> resumeGraph(String sessionId, String graphThreadId,
                                          String userInput, Map<String, Object> resumeData) {
        RunnableConfig config = executionConfig(graphThreadId, sessionId);
        var frozen = config.metadata(com.mobileagent.app.execution.CancellableNode.TURN_METADATA)
                .filter(com.mobileagent.app.i18n.TurnContext.Frozen.class::isInstance)
                .map(com.mobileagent.app.i18n.TurnContext.Frozen.class::cast).orElse(null);
        if (frozen != null) {
            com.mobileagent.app.execution.CancellationGuard.check();
            try {
                orchestrationGraph.updateState(config, Map.of(
                        OrchestrationStateKeys.TURN_ID, frozen.turnId(),
                        OrchestrationStateKeys.RAW_TURN_INPUT, userInput == null ? "" : userInput,
                        OrchestrationStateKeys.TURN_LOCALE, frozen.locale(),
                        OrchestrationStateKeys.PRODUCT_CODE, frozen.productCode() == null ? "" : frozen.productCode(),
                        OrchestrationStateKeys.PRODUCT_CODES, frozen.productCodes()), null);
            } catch (Exception failure) {
                throw reactor.core.Exceptions.propagate(failure);
            }
        }

        if (resumeData != null) {
            resumeData.put(OrchestrationStateKeys.GRAPH_THREAD_ID, graphThreadId);
        }

        if (sinkRegistry.getSink(graphThreadId) == null) {
            sinkRegistry.register(graphThreadId);
        }

        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(resumeData, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
                log.info("[GraphRunner] Graph stream completed (resume), sink completed for threadId={}", graphThreadId);
            })
            .doOnError(e -> {
                Sinks.Many<StreamChunk> sink = sinkRegistry.getSink(graphThreadId);
                if (sink != null) sink.tryEmitComplete();
            });

        return Flux.merge(graphFlux, sinkRegistry.getFlux(graphThreadId))
            .concatWith(Flux.defer(() -> Flux.fromIterable(extractFinalResult(sessionId, graphThreadId))))
            .doFinally(sig -> {
                finishOrchestrationTrace(config, sig);
                sinkRegistry.unregister(graphThreadId);
            });
    }

    // ==================== Checkpoint cleanup (reference: GES clearCheckpoint) ====================

    /**
     * 清理编排图 checkpoint — 编排正常完成后释放该 threadId 的所有 checkpoint
     *
     * <p>参考 {@link com.mobileagent.app.execution.GraphExecutionEngine#clearCheckpoint} 实现，
     * L2 子图完成后也会调用 saver.release() 清理 checkpoint。编排图应有同样的生命周期管理。
     *
     * <p>调用时机：编排到达 END（正常完成或 CANCEL 完成）。
     * <p>不调用时机：INTERRUPTED（需要保留 checkpoint 供 resume 恢复）。
     *
     * <p>清理内容：
     * <ol>
     *   <li>checkpointSaver.release(config) — 删除 CheckpointSaver 中该 threadId 的所有 checkpoint</li>
     *   <li>globalSessionStore.removeGraphThreadId(sessionId) — 删除 SessionStateStore 中的 graphThreadId，
     *       下次进入 OrchestrationAgent.handle() 直接走 startOrchestration，不再尝试读取已删除的 checkpoint</li>
     * </ol>
     */
    private void clearOrchestrationCheckpoint(String sessionId, String threadId) {
        try {
            var saverOpt = orchestrationGraph.compileConfig.checkpointSaver();
            if (saverOpt.isPresent()) {
                var tag = saverOpt.get().release(
                    RunnableConfig.builder().threadId(threadId).build());
                log.info("[GraphRunner] Orchestration checkpoint cleared: threadId={}, checkpointsRemoved={}",
                    threadId, tag.checkpoints().size());
            }
        } catch (Exception e) {
            log.warn("[GraphRunner] Failed to clear orchestration checkpoint: threadId={}, error={}",
                threadId, e.getMessage());
        }
        try {
            globalSessionStore.removeGraphThreadId(sessionId);
            log.info("[GraphRunner] Removed graphThreadId for session={}", sessionId);
        } catch (Exception e) {
            log.warn("[GraphRunner] Failed to remove graphThreadId for session={}, error={}", sessionId, e.getMessage());
        }
    }

    // ==================== Private helpers ====================

    private RunnableConfig executionConfig(String threadId, String sessionId) {
        var builder = RunnableConfig.builder().threadId(threadId);
        var frozen = com.mobileagent.app.i18n.TurnContext.boundExecution();
        if (frozen == null) frozen = com.mobileagent.app.i18n.TurnContext.soleForSession(sessionId);
        if (frozen != null) builder.addMetadata(com.mobileagent.app.execution.CancellableNode.TURN_METADATA, frozen);
        return builder.build();
    }

    private StreamChunk handleGraphResponse(GraphResponse<NodeOutput> response, String sessionId) {
        try {
            Object rawValue = null;
            if (response.getOutput() != null) {
                rawValue = response.getOutput().join();
            } else if (response.resultValue().isPresent()) {
                rawValue = response.resultValue().get();
            }

            if (rawValue instanceof NodeOutput nodeOutput && !nodeOutput.isEND()) {
                String nodeName = nodeOutput.node();
                if (nodeName.contains("agent") || nodeName.contains("condition") || nodeName.contains("step")
                    || nodeName.contains("wait")) {
                    log.info("[GraphRunner] Graph node completed: {}", nodeName);
                }
            }
            return null;
        } catch (Exception e) {
            recordNodeFailure(e);
            throw new IllegalStateException("node failure was not propagated");
        }
    }

    /** Identity-bounded diagnostic walk. Does not decide success, cancellation, or the thrown failure. */
    static Throwable diagnosticCause(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cause = error;
        while (cause.getCause() != null && seen.add(cause)) cause = cause.getCause();
        return cause;
    }

    static void recordNodeFailure(Exception error) {
        Throwable cause = diagnosticCause(error);
        log.warn("[GraphRunner] Node failure: type={}, location={}", cause.getClass().getSimpleName(),
                cause.getStackTrace().length == 0 ? "unknown" : cause.getStackTrace()[0]);
        com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(error);
        throw reactor.core.Exceptions.propagate(error);
    }

    private List<StreamChunk> extractFinalResult(String sessionId, String threadId) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) {
                    List<?> steps = state.<List<?>>value(OrchestrationStateKeys.STEPS).orElse(List.of());
                    String turnId = state.value(OrchestrationStateKeys.TURN_ID, "");
                    boolean balanceRejected = steps.stream()
                            .anyMatch(item -> item instanceof OrchestrationStep step
                                    && step.getStatus() == StepStatus.REJECTED
                                    && Objects.equals(step.getRejectionTurnId(), turnId));
                    StreamChunk refusal = balanceRejected ? balanceRefusal(state) : null;
                    String waitingQuestion = extractTextFromState(state, OrchestrationStateKeys.WAITING_QUESTION);
                    if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                        log.info("[GraphRunner] L2 interrupt detected: questionChars={} — emitting INTERRUPTED",
                            waitingQuestion.length());
                        saveWaitingQuestionToStep(state);
                        StreamChunk interruption = StreamChunk.interrupted("ORCHESTRATION", waitingQuestion);
                        return refusal == null ? List.of(interruption) : List.of(stepRefusalNotice(refusal), interruption);
                    }

                    // 编排到达 END（正常完成 / CANCEL_ALL 全部取消后结束 / 规划失败）
                    // 参考 GES clearCheckpoint：完成后释放 checkpoint，防止 Redis key 残留
                    String content = extractTextFromState(state, OrchestrationStateKeys.ORCH_OUTPUT_CONTENT);
                    log.info("[GraphRunner] Final orch_outputContent: '{}'", content);

                    try {
                        domainRouter.clearLastDomain(sessionId);
                        log.info("[GraphRunner] Orchestration DONE, cleared lastDomain for session={}", sessionId);
                    } catch (Exception clearEx) {
                        log.warn("[GraphRunner] Failed to clear lastDomain for session={}: {}", sessionId, clearEx.getMessage());
                    }

                    clearOrchestrationCheckpoint(sessionId, threadId);

                    if (hasRejectedBalanceStep(state)) {
                        Map<?, ?> results = state.<Map<?, ?>>value(OrchestrationStateKeys.STEP_PUBLIC_RESULTS).orElse(Map.of());
                        List<String> completed = steps.stream()
                                .filter(OrchestrationStep.class::isInstance).map(OrchestrationStep.class::cast)
                                .filter(step -> step.getStatus() == StepStatus.COMPLETED)
                                .map(step -> results.get(step.getStepId()))
                                .filter(String.class::isInstance).map(String.class::cast)
                                .filter(body -> !body.isBlank()).toList();
                        if (completed.isEmpty() && refusal != null) {
                            return List.of(refusal);
                        }
                        String body = String.join("\n\n", completed);
                        if (refusal != null) {
                            // COMPLETE replaces the current bubble in the mobile UI.
                            body = refusal.getErrorMessage() + "\n\n" + body;
                        }
                        StreamChunk result = OrchestrationBusinessResultBridge.attach(
                                StreamChunk.complete("ORCHESTRATION", body), state);
                        return refusal == null ? List.of(result) : List.of(stepRefusalNotice(refusal), result);
                    }

                    // 规划失败 → 返回 StreamChunk.error()，让前端展示错误提示
                    Boolean planFailed = (Boolean) state.value(OrchestrationStateKeys.ORCH_PLAN_FAILED).orElse(false);
                    if (planFailed) {
                        log.info("[GraphRunner] Returning ERROR: planFailed, contentLen={}", content != null ? content.length() : 0);
                        return List.of(StreamChunk.builder()
                            .type(ChunkType.ERROR)
                            .intent("ORCHESTRATION")
                            .errorMessage(content)
                            .build());
                    }

                    var projection = SummaryReferenceGuard.project(state, content);
                    if (projection.rejected()) {
                        log.warn("[GraphRunner] Summary reference rejected: reason=UNGROUNDED_REFERENCE, resultsUnavailable={}",
                                projection.unavailable());
                        if (projection.unavailable()) return List.of(StreamChunk.error(projection.content()));
                    }
                    content = projection.content();
                    log.info("[GraphRunner] Returning COMPLETE: contentLen={}", content != null ? content.length() : 0);
                    return List.of(OrchestrationBusinessResultBridge.attach(
                            StreamChunk.complete("ORCHESTRATION", content), state));
                }
            }
        } catch (Exception e) {
            log.error("[GraphRunner.extractFinalResult] Error reading final state", e);
            return List.of(StreamChunk.error("编排执行异常: " + e.getMessage()));
        }
        // Fallback: no valid content found in state
        return List.of(StreamChunk.complete("ORCHESTRATION", ""));
    }

    static boolean hasRejectedBalanceStep(OverAllState state) {
        return state.<List<?>>value(OrchestrationStateKeys.STEPS).orElse(List.of()).stream()
                .anyMatch(item -> item instanceof OrchestrationStep step
                        && BalanceAccountSelector.INTENT.equals(step.getIntent()) && step.getStatus() == StepStatus.REJECTED);
    }

    private static StreamChunk stepRefusalNotice(StreamChunk refusal) {
        // ERROR terminates client timing. Keep this reason scoped to the refused step in a mixed turn.
        return StreamChunk.chunk(refusal.getIntent(), refusal.getErrorMessage())
                .withOutcome(null, refusal.getOutcomeReason());
    }

    private static StreamChunk balanceRefusal(OverAllState state) {
        String locale = state.value(OrchestrationStateKeys.TURN_LOCALE, "zh-CN");
        return StreamChunk.builder().type(ChunkType.ERROR).intent(BalanceAccountSelector.INTENT)
                .errorMessage(Messages.get(BalanceAccountSelector.MESSAGE_KEY, locale)).build()
                .withOutcome("error", BalanceAccountSelector.REASON);
    }

    private void saveWaitingQuestionToStep(OverAllState state) {
        try {
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");

            if (currentIdx >= 0 && currentIdx < steps.size()
                    && waitingQuestion != null && !waitingQuestion.isEmpty()) {
                StepFinder.findAtIndex(steps, currentIdx).ifPresent(step -> {
                    step.setWaitingQuestion(waitingQuestion);
                    log.info("[GraphRunner] Saved waitingQuestion='{}' to step stepId={}",
                        waitingQuestion, step.getStepId());
                });
            }
        } catch (Exception e) {
            log.debug("[GraphRunner.saveWaitingQuestionToStep] Error: {}", e.getMessage());
        }
    }

    private void finishOrchestrationTrace(RunnableConfig config, reactor.core.publisher.SignalType signal) {
        try {
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null && snapshot.state() != null) {
                GraphTraceLifecycleListener.finishInstalledListeners(
                        orchestrationGraph, snapshot.state().data(), terminalGraphOutcome(config, signal, snapshot.state()));
            }
        } catch (Exception e) {
            log.debug("[GraphRunner] finish graph trace skipped: errorType={}",
                    e.getClass().getSimpleName());
        }
    }

    private String terminalGraphOutcome(RunnableConfig config, reactor.core.publisher.SignalType signal, OverAllState state) {
        var frozen = config.metadata(com.mobileagent.app.execution.CancellableNode.TURN_METADATA)
                .filter(com.mobileagent.app.i18n.TurnContext.Frozen.class::isInstance)
                .map(com.mobileagent.app.i18n.TurnContext.Frozen.class::cast).orElse(null);
        var reason = frozen == null ? null : frozen.cancellation().reason();
        if (reason == com.mobileagent.app.execution.CancellationToken.Reason.TIMEOUT
                || reason == com.mobileagent.app.execution.CancellationToken.Reason.FAILURE) return "FAILED";
        if (reason == com.mobileagent.app.execution.CancellationToken.Reason.USER_CANCELLED) return "CANCELLED";
        if (signal == reactor.core.publisher.SignalType.ON_ERROR) return "FAILED";
        if (signal == reactor.core.publisher.SignalType.CANCEL) return "CANCELLED";
        String question = extractTextFromState(state, OrchestrationStateKeys.WAITING_QUESTION);
        return question != null && !question.isBlank() ? "WAITING_USER" : "COMPLETED";
    }

    private String extractTextFromState(OverAllState state, String key) {
        Object val = state.value(key).orElse(null);
        if (val == null) return "";
        if (val instanceof org.springframework.ai.chat.messages.Message msg) return msg.getText();
        return val.toString();
    }
}
