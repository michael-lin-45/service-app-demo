package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.bridge.OrchestrationStateBridge;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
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
 */
@Slf4j
@Component
public class GraphRunner {

    private final CompiledGraph orchestrationGraph;
    private final OrchestrationStateService stateService;
    private final OrchestrationStateBridge stateBridge;
    private final StepResultSinkRegistry sinkRegistry;
    private final DomainRouter domainRouter;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final OrchestrationProperties orchestrationProperties;
    private final L1InterruptScanner l1InterruptScanner;

    public GraphRunner(CompiledGraph orchestrationGraph,
                       OrchestrationStateService stateService,
                       OrchestrationStateBridge stateBridge,
                       StepResultSinkRegistry sinkRegistry,
                       DomainRouter domainRouter,
                       MemorySessionStateStoreAdapter globalSessionStore,
                       OrchestrationProperties orchestrationProperties,
                       L1InterruptScanner l1InterruptScanner) {
        this.orchestrationGraph = orchestrationGraph;
        this.stateService = stateService;
        this.stateBridge = stateBridge;
        this.sinkRegistry = sinkRegistry;
        this.domainRouter = domainRouter;
        this.globalSessionStore = globalSessionStore;
        this.orchestrationProperties = orchestrationProperties;
        this.l1InterruptScanner = l1InterruptScanner;
    }

    /**
     * Start new orchestration — scan L1 interrupts, build graph inputs, execute StateGraph.
     */
    public Flux<StreamChunk> startOrchestration(String sessionId, String userInput) {
        log.info("[GraphRunner.startOrchestration] Session={}, input={}", sessionId, userInput);

        L1InterruptScanner.L1InterruptScanResult l1ScanResult = l1InterruptScanner.scan(sessionId, userInput);

        OrchestrationStateService.OrchestrationState state = new OrchestrationStateService.OrchestrationState();
        state.setStatus(OrchestrationStatus.PLANNING);
        stateService.saveState(sessionId, state);

        String plannerInput = userInput;
        String l1InterruptSummary = l1ScanResult.getSummary();
        if (l1InterruptSummary != null && !l1InterruptSummary.isEmpty()) {
            plannerInput = userInput + "\n\n" + l1InterruptSummary;
            log.info("[GraphRunner.startOrchestration] Injected L1 interrupt context into PlannerAgent input");
        }

        int orchMaxMessages = orchestrationProperties.getGlobal().getOrchMaxMessages();
        String conversationHistory = globalSessionStore.formatRecentItems(sessionId, orchMaxMessages);
        if (conversationHistory != null && !"(无历史对话)".equals(conversationHistory)) {
            plannerInput = plannerInput + "\n\n【对话历史】\n" + conversationHistory;
            log.info("[GraphRunner.startOrchestration] Injected {} messages of conversation history into PlannerAgent input",
                orchMaxMessages);
        }

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("messages", List.of(new UserMessage(plannerInput)));
        inputs.put(OrchestrationStateKeys.ORIGINAL_REQUEST, plannerInput);
        inputs.put(OrchestrationStateKeys.LATEST_USER_INPUT, userInput);
        inputs.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.PLANNING.name());
        inputs.put(OrchestrationStateKeys.SESSION_ID, sessionId);

        if (!l1ScanResult.getCancelledL1Intents().isEmpty()) {
            List<Map<String, String>> cancelledList = l1ScanResult.getCancelledL1Intents().stream()
                .map(c -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("intent", c.getIntent());
                    m.put("domain", c.getDomain());
                    m.put("threadId", c.getThreadId());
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

        state.setGraphThreadId(threadId);
        stateService.saveState(sessionId, state);

        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        Sinks.Many<StreamChunk> sink = sinkRegistry.register(threadId);

        Flux<StreamChunk> graphFlux = orchestrationGraph.graphResponseStream(inputs, config)
            .mapNotNull(response -> handleGraphResponse(response, sessionId))
            .doOnComplete(() -> {
                sink.tryEmitComplete();
                log.info("[GraphRunner] Graph stream completed, sink completed for threadId={}", threadId);
            })
            .doOnError(e -> sink.tryEmitComplete());

        return Flux.merge(graphFlux, sinkRegistry.getFlux(threadId))
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, threadId);
                sinkRegistry.unregister(threadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    /**
     * Resume graph after decompose/replan/terminal fallback.
     *
     * @param resumeData state updates to inject on resume (null = state already updated via updateState)
     */
    public Flux<StreamChunk> resumeGraph(String sessionId, String graphThreadId,
                                          OrchestrationStateService.OrchestrationState extState,
                                          String userInput, Map<String, Object> resumeData) {
        extState.setStatus(OrchestrationStatus.EXECUTING);
        stateService.saveState(sessionId, extState);

        RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();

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
            .concatWith(Flux.defer(() -> {
                StreamChunk finalChunk = extractFinalResult(sessionId, graphThreadId);
                sinkRegistry.unregister(graphThreadId);
                return finalChunk != null ? Flux.just(finalChunk) : Flux.empty();
            }));
    }

    // ==================== Private helpers ====================

    private StreamChunk handleGraphResponse(GraphResponse<NodeOutput> response, String sessionId) {
        try {
            Object rawValue = null;
            if (response.getOutput() != null && !response.getOutput().isCompletedExceptionally()) {
                rawValue = response.getOutput().join();
            } else if (response.resultValue().isPresent()) {
                rawValue = response.resultValue().get();
            }

            if (rawValue instanceof NodeOutput nodeOutput && !nodeOutput.isEND()) {
                syncState(sessionId);
                String nodeName = nodeOutput.node();
                if (nodeName.contains("agent") || nodeName.contains("condition") || nodeName.contains("step")
                    || nodeName.contains("wait")) {
                    log.info("[GraphRunner] Graph node completed: {}", nodeName);
                }
            }
            return null;
        } catch (Exception e) {
            log.debug("[GraphRunner.handleGraphResponse] Error", e);
            return null;
        }
    }

    private StreamChunk extractFinalResult(String sessionId, String threadId) {
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) {
                    String waitingQuestion = extractTextFromState(state, OrchestrationStateKeys.WAITING_QUESTION);
                    if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                        log.info("[GraphRunner] L2 interrupt detected: question={} — INTERRUPT SSE emitted by LifecycleListener",
                            waitingQuestion);
                        saveWaitingQuestionToStep(state);
                        stateBridge.syncFromGraph(sessionId, state);
                        return null;
                    }

                    String content = extractTextFromState(state, "orch_outputContent");
                    log.info("[GraphRunner] Final orch_outputContent: '{}'", content);

                    try {
                        stateBridge.syncFromGraph(sessionId, state);
                    } catch (Exception syncEx) {
                        log.warn("[GraphRunner] Failed to sync state for session={}: {}", sessionId, syncEx.getMessage());
                    }

                    try {
                        domainRouter.clearLastDomain(sessionId);
                        log.info("[GraphRunner] Orchestration DONE, cleared lastDomain for session={}", sessionId);
                    } catch (Exception clearEx) {
                        log.warn("[GraphRunner] Failed to clear lastDomain for session={}: {}", sessionId, clearEx.getMessage());
                    }

                    log.info("[GraphRunner] Returning COMPLETE: contentLen={}", content != null ? content.length() : 0);
                    return StreamChunk.complete("ORCHESTRATION", content);
                }
            }
        } catch (Exception e) {
            log.error("[GraphRunner.extractFinalResult] Error reading final state", e);
        }
        return StreamChunk.complete("ORCHESTRATION", "");
    }

    private void saveWaitingQuestionToStep(OverAllState state) {
        try {
            int currentIdx = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            String waitingQuestion = (String) state.value(OrchestrationStateKeys.WAITING_QUESTION).orElse("");

            if (steps != null && currentIdx >= 0 && currentIdx < steps.size()) {
                Object obj = steps.get(currentIdx);
                if (obj instanceof OrchestrationStep step && waitingQuestion != null && !waitingQuestion.isEmpty()) {
                    step.setWaitingQuestion(waitingQuestion);
                    log.info("[GraphRunner] Saved waitingQuestion='{}' to step stepId={}",
                        waitingQuestion, step.getStepId());
                }
            }
        } catch (Exception e) {
            log.debug("[GraphRunner.saveWaitingQuestionToStep] Error: {}", e.getMessage());
        }
    }

    private String extractTextFromState(OverAllState state, String key) {
        Object val = state.value(key).orElse(null);
        if (val == null) return "";
        if (val instanceof org.springframework.ai.chat.messages.Message msg) return msg.getText();
        return val.toString();
    }

    private void syncState(String sessionId) {
        try {
            OrchestrationStateService.OrchestrationState extState = stateService.get(sessionId);
            String graphThreadId = (extState != null) ? extState.getGraphThreadId() : null;
            if (graphThreadId == null || graphThreadId.isEmpty()) return;
            RunnableConfig config = RunnableConfig.builder().threadId(graphThreadId).build();
            var snapshot = orchestrationGraph.getState(config);
            if (snapshot != null) {
                OverAllState state = snapshot.state();
                if (state != null) stateBridge.syncFromGraph(sessionId, state);
            }
        } catch (Exception e) {
            log.debug("[GraphRunner.syncState] Error", e);
        }
    }
}
