package com.mobileagent.app.orchestration.bridge;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.OrchestrationStateService;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class OrchestrationStateBridge {
    private final OrchestrationStateService stateService;

    public OrchestrationStateBridge(OrchestrationStateService stateService) {
        this.stateService = stateService;
    }

    /** Sync from OverAllState to OrchestrationState (after graph execution) */
    public void syncFromGraph(String sessionId, OverAllState graphState) {
        OrchestrationStateService.OrchestrationState view = stateService.getOrCheckExpired(sessionId);
        if (view == null) return;

        // Single direction: OverAllState → OrchestrationState
        String orchStatus = graphState.value(OrchestrationStateKeys.ORCH_STATUS, "");
        if (orchStatus != null && !orchStatus.isEmpty()) {
            view.setStatus(mapStatus(orchStatus));
        }
        view.setCurrentStepIndex(graphState.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, 0));
        view.setWaitingQuestion(graphState.<String>value(OrchestrationStateKeys.WAITING_QUESTION).orElse(null));
        view.setWaitingForStepIndex(graphState.value(OrchestrationStateKeys.WAITING_STEP_INDEX, -1));

        // Sync L2 pending threadId (for L2GraphTool resume)
        String l2PendingThreadId = graphState.<String>value(OrchestrationStateKeys.L2_PENDING_THREAD_ID).orElse(null);
        if (l2PendingThreadId != null && !l2PendingThreadId.isEmpty()) {
            log.debug("[OrchestrationStateBridge] L2 pending threadId synced: {}", l2PendingThreadId);
        }

        // Phase 2A: Sync L2 step→thread map
        Map<?, ?> stepThreadMapRaw = (Map<?, ?>) graphState.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
        if (stepThreadMapRaw != null) {
            Map<String, String> stepThreadMap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : stepThreadMapRaw.entrySet()) {
                stepThreadMap.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
            view.setL2StepThreadMap(stepThreadMap);
            log.debug("[OrchestrationStateBridge] L2 stepThreadMap synced: {} entries", stepThreadMap.size());
        }

        // Phase 2A: Sync waiting stepId
        view.setWaitingStepId(graphState.<String>value(OrchestrationStateKeys.WAITING_STEP_ID).orElse(null));

        // Phase 2D: Sync auto-resume signals
        view.setAutoResumeStepId(graphState.<String>value(OrchestrationStateKeys.AUTO_RESUME_STEP_ID).orElse(null));
        view.setAutoResumeAnswer(graphState.<String>value(OrchestrationStateKeys.AUTO_RESUME_ANSWER).orElse(null));

        // Sync steps from graph state
        List<?> stepsRaw = (List<?>) graphState.value(OrchestrationStateKeys.STEPS).orElse(null);
        if (stepsRaw != null) {
            // Filter to only OrchestrationStep instances (skip LinkedHashMap etc.)
            List<OrchestrationStep> steps = stepsRaw.stream()
                .filter(s -> s instanceof OrchestrationStep)
                .map(s -> (OrchestrationStep) s)
                .toList();
            if (!steps.isEmpty()) {
                view.setSteps(steps);
                log.debug("[OrchestrationStateBridge] Synced {} steps to external state", steps.size());
            }
        }

        // Sync observability fields
        view.setCurrentAction(graphState.value(OrchestrationStateKeys.CURRENT_ACTION, ""));
        view.setNextAction(graphState.value(OrchestrationStateKeys.NEXT_ACTION, ""));
        view.setAgentPhase(graphState.value(OrchestrationStateKeys.AGENT_PHASE, ""));
        view.setAgentName(graphState.value(OrchestrationStateKeys.AGENT_NAME, ""));

        stateService.saveState(sessionId, view);
    }

    /** Enqueue pending input */
    public void injectPendingInput(String sessionId, String userInput) {
        stateService.enqueuePendingInput(sessionId, userInput);
    }

    private OrchestrationStatus mapStatus(String status) {
        try {
            return OrchestrationStatus.valueOf(status);
        } catch (Exception e) {
            return OrchestrationStatus.EXECUTING; // default
        }
    }
}
