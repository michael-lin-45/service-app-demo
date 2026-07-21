package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.domain.DomainHandler;

import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * L1 cancel intent processing — adopted deferred cancel signals from startOrchestration.
 *
 * <p>Single responsibility: process cancelled L1 intents stored in graph state by
 * startOrchestration(). Sets cancelSignal=true on matching steps (L2GraphTool will cancel
 * the L2 subgraph via _cancelSignal → cancelExecution), writes l2ThreadId from cancelled
 * L1 data to L2_STEP_THREAD_MAP, releases L1 ActiveAgentInfo, then the caller clears the key.
 *
 * <p>Design: steps with cancelSignal=true stay PENDING (not CANCELLED), so L2GraphTool
 * can execute the cancel flow: detect cancelSignal → call GES.cancelGraph() →
 * inject _cancelSignal=true into L2 subgraph → subgraph's cancelAwareExtractParams/cancelAwareAsk
 * detects it → routes to cancelExecution → clean termination → GES auto-clears checkpoint.
 *
 * <p>Unified operation: same releaseL1Resources for both cancel and answer scenarios —
 * clear ActiveAgentInfo, preserve L2 checkpoint (GES handles cleanup).
 */
@Slf4j
@Component
public class L1CancelIntentProcessor {

    private final DomainServiceRegistry domainServiceRegistry;

    public L1CancelIntentProcessor(DomainServiceRegistry domainServiceRegistry) {
        this.domainServiceRegistry = domainServiceRegistry;
    }

    /**
     * Process cancelled L1 intents — set cancelSignal=true on matching steps + release L1 ActiveAgentInfo.
     *
     * <p>Called once from prepareStep() after plan parsing. Clears CANCELLED_L1_INTENTS from state
     * after processing to ensure idempotency.
     *
     * <p>Design: steps with cancelSignal=true stay PENDING (not CANCELLED), so L2GraphTool
     * can execute the cancel flow: detect cancelSignal → call GES.cancelGraph() →
     * inject _cancelSignal=true into L2 subgraph → subgraph's cancelAwareExtractParams/cancelAwareAsk
     * detects it → routes to cancelExecution → clean termination → GES auto-clears checkpoint.
     *
     * <p>Unified operation: same releaseL1Resources for both cancel and answer scenarios —
     * clear ActiveAgentInfo, preserve L2 checkpoint (GES handles cleanup).
     */
    public void processCancelledL1Intents(OverAllState state, List<Map<String, String>> cancelledL1Raw,
                                          List<?> stepsRaw, Map<String, Object> updates) {
        String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");

        // Collect cancelled intent names and group by domain
        List<String> cancelledIntentNames = new ArrayList<>();
        Map<String, List<String>> domainToCancelledIntents = new LinkedHashMap<>();

        for (Map<String, String> ci : cancelledL1Raw) {
            String intent = ci.get("intent");
            String domain = ci.get("domain");
            String threadId = ci.get("threadId");
            if (intent != null && !intent.isEmpty()) {
                cancelledIntentNames.add(intent);
                domainToCancelledIntents.computeIfAbsent(domain, k -> new ArrayList<>()).add(intent);
            }
        }

        // 1. Set cancelSignal=true on matching steps + set l2ThreadId from cancelled L1 data
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) stepsRaw;
        for (OrchestrationStep step : StepFinder.stream(stepsObj).toList()) {
            if (cancelledIntentNames.contains(step.getIntent())
                    && step.getStatus() != StepStatus.COMPLETED
                    && step.getStatus() != StepStatus.SKIPPED) {
                step.setCancelSignal(true);
                step.setRewrittenInput("用户取消该操作");
                // Set l2ThreadId from cancelled L1 data so L2GraphTool can find the checkpoint to cancel
                for (Map<String, String> ci : cancelledL1Raw) {
                    if (step.getIntent().equals(ci.get("intent")) && ci.get("threadId") != null) {
                        step.setL2ThreadId(ci.get("threadId"));
                        // Also write to L2_STEP_THREAD_MAP
                        @SuppressWarnings("unchecked")
                        Map<String, String> stepThreadMap = (Map<String, String>) updates.getOrDefault(
                            OrchestrationStateKeys.L2_STEP_THREAD_MAP,
                            state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(new LinkedHashMap<>()));
                        if (!(stepThreadMap instanceof LinkedHashMap)) {
                            stepThreadMap = new LinkedHashMap<>(stepThreadMap);
                        }
                        stepThreadMap.put(step.getStepId(), ci.get("threadId"));
                        updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                        break;
                    }
                }
                log.info("[L1CancelIntentProcessor] Set cancelSignal on step: stepId={}, intent={}, l2ThreadId={}",
                    step.getStepId(), step.getIntent(), step.getL2ThreadId());
            }
        }

        // 2. Release L1 ActiveAgentInfo for cancelled intents (clear info, preserve checkpoint)
        for (Map.Entry<String, List<String>> entry : domainToCancelledIntents.entrySet()) {
            String domain = entry.getKey();
            List<String> intents = entry.getValue();
            try {
                DomainHandler handler = domainServiceRegistry.getHandler(domain);
                if (handler != null) {
                    handler.releaseL1Resources(sessionId, intents);
                    log.info("[L1CancelIntentProcessor] Released L1 ActiveAgentInfo for cancelled intents: domain={}, intents={}",
                        domain, intents);
                }
            } catch (Exception e) {
                log.warn("[L1CancelIntentProcessor] Failed to release L1 resources for domain={}: {}", domain, e.getMessage());
            }
        }

        log.info("[L1CancelIntentProcessor] Processed {} cancelled L1 intents (cancelSignal set, ActiveAgentInfo released)",
            cancelledL1Raw.size());
    }
}
