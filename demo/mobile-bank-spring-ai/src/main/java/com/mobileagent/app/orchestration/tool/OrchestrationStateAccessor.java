package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepResumeBindingHelper;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepThreadMapHelper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * OrchestrationStateAccessor — unified state read access for orchestration tools.
 *
 * <p>Encapsulates the boilerplate pattern of resolving OverAllState from
 * ToolContext → RunnableConfig → threadId → CompiledGraph.getState(),
 * providing a template method {@link #withState} that handles null checks,
 * exception logging, and state resolution in one place.
 *
 * <p>All orchestration tools (L2GraphTool, AskUserTool) share this accessor
 * instead of duplicating state-reading boilerplate.
 *
 * <h3>Architecture: Template Method + Convenience Methods</h3>
 * <ul>
 *   <li>{@link #withState} — template method: resolve state, execute reader, handle errors</li>
 *   <li>Convenience methods — each wraps withState for a specific state key</li>
 *   <li>{@link #extractTraceId} — standalone (no state resolution needed)</li>
 * </ul>
 */
@Slf4j
public class OrchestrationStateAccessor {

    private final AtomicReference<CompiledGraph> orchestrationGraphRef;

    public OrchestrationStateAccessor(AtomicReference<CompiledGraph> orchestrationGraphRef) {
        this.orchestrationGraphRef = orchestrationGraphRef;
    }

    // ===== Template Method =====

    /**
     * Template method: resolve OverAllState from ToolContext, execute the reader function.
     * Returns empty Optional if state cannot be resolved (null graph, null threadId, etc.).
     *
     * <p>Eliminates the 6-line boilerplate repeated in every state reader:
     * <pre>
     * if (orchestrationGraphRef == null || orchestrationGraphRef.get() == null) return ...;
     * try {
     *     String threadId = ToolContextHelper.getConfig(ctx).flatMap(RunnableConfig::threadId).orElse(null);
     *     if (threadId == null || threadId.isEmpty()) return ...;
     *     var snapshot = orchestrationGraphRef.get().getState(RunnableConfig.builder().threadId(threadId).build());
     *     if (snapshot == null || snapshot.state() == null) return ...;
     *     return reader.apply(snapshot.state());
     * } catch (Exception e) { ... }
     * </pre>
     */
    public <T> Optional<T> withState(ToolContext ctx, Function<OverAllState, T> reader) {
        // Phase 1: State resolution — failures are expected (graph not initialized, no threadId, etc.)
        if (orchestrationGraphRef == null || orchestrationGraphRef.get() == null) return Optional.empty();
        OverAllState state;
        String threadId = null;
        try {
            threadId = ToolContextHelper.getConfig(ctx)
                .flatMap(RunnableConfig::threadId).orElse(null);
            if (threadId == null || threadId.isEmpty()) return Optional.empty();
            var snapshot = orchestrationGraphRef.get().getState(
                RunnableConfig.builder().threadId(threadId).build());
            if (snapshot == null || snapshot.state() == null) return Optional.empty();
            state = snapshot.state();
        } catch (Exception e) {
            log.debug("[OrchestrationStateAccessor] State resolution failed: threadId={}, error={}", threadId, e.getMessage());
            return Optional.empty();
        }
        // Phase 2: Reader execution — failures indicate bugs (NPE, ClassCast, etc.)
        try {
            return Optional.ofNullable(reader.apply(state));
        } catch (Exception e) {
            log.warn("[OrchestrationStateAccessor] Reader failed: {}", e.getMessage(), e);
            return Optional.empty();
        }
    }

    // ===== Convenience Methods =====

    /**
     * Extract traceId (orchestration graph threadId) from ToolContext.
     * Does not require state resolution — reads directly from RunnableConfig.
     */
    public String extractTraceId(ToolContext ctx) {
        if (ctx == null) return "unknown";
        return ToolContextHelper.getConfig(ctx).flatMap(RunnableConfig::threadId).orElse("no-thread");
    }

    /**
     * Read current stepId from orchestration graph state.
     * First tries WAITING_STEP_ID (set on interrupt), then falls back to
     * finding the step at CURRENT_STEP_INDEX.
     */
    public Optional<String> readCurrentStepId(ToolContext ctx) {
        return withState(ctx, state -> {
            // Priority 1: WAITING_STEP_ID (set when step interrupts)
            String waitingStepId = state.value(OrchestrationStateKeys.WAITING_STEP_ID, "");
            if (waitingStepId != null && !waitingStepId.isEmpty()) {
                return waitingStepId;
            }
            // Priority 2: Find step at CURRENT_STEP_INDEX
            int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
            if (currentIdx >= 0) {
                @SuppressWarnings("unchecked")
                List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
                if (currentIdx < steps.size()) {
                    return StepFinder.findAtIndex(steps, currentIdx)
                        .map(OrchestrationStep::getStepId).orElse(null);
                }
            }
            return null;
        });
    }

    /** Read the intent of a specific step by stepId */
    public Optional<String> readStepIntent(ToolContext ctx, String stepId) {
        if (stepId == null) return Optional.empty();
        return withState(ctx, state -> {
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            return StepFinder.findById(steps, stepId)
                .map(OrchestrationStep::getIntent)
                .orElse(null);
        });
    }

    /**
     * Read sessionId from orchestration graph state.
     * SESSION_ID is stored in graph state inputs by OrchestrationAgent.startOrchestration().
     */
    public Optional<String> readSessionId(ToolContext ctx) {
        return withState(ctx, state ->
            state.value(OrchestrationStateKeys.SESSION_ID, ""));
    }

    /**
     * Read l2ThreadId from the OrchestrationStep itself — fallback when stepThreadMap is lost.
     * Returns l2ThreadId for INTERRUPTED or RUNNING steps that have a saved l2ThreadId.
     * RUNNING is included because StepPreparator changes INTERRUPTED→RUNNING before L2GraphTool runs.
     * COMPLETED/PENDING steps are excluded: COMPLETED doesn't need resume, PENDING was never interrupted.
     */
    public Optional<String> readL2ThreadIdFromStep(ToolContext ctx, String stepId) {
        if (stepId == null) return Optional.empty();
        return withState(ctx, state -> {
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            OrchestrationStep step = StepFinder.findById(steps, stepId).orElse(null);
            if (step != null) {
                if (step.getStatus() == StepStatus.INTERRUPTED || step.getStatus() == StepStatus.RUNNING) {
                    String tid = step.getL2ThreadId();
                    if (tid != null && !tid.isEmpty()) {
                        return tid;
                    }
                }
                log.debug("[OrchestrationStateAccessor] Skipping l2ThreadId for stepId={}: status={} (not INTERRUPTED/RUNNING or no l2ThreadId)",
                    stepId, step.getStatus());
            }
            return null;
        });
    }

    /**
     * Read rewrittenInput from the OrchestrationStep — the user's direct answer to the interrupt question.
     * Used for L2 resume: the L2 subgraph has checkpoint and knows its own context,
     * it only needs the user's answer, not ReactAgent's rewritten version.
     */
    public Optional<String> readStepRewrittenInput(ToolContext ctx, String stepId) {
        if (stepId == null) return Optional.empty();
        return withState(ctx, state -> {
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            OrchestrationStep step = StepFinder.findById(steps, stepId).orElse(null);
            if (step != null) {
                String rewrittenInput = step.getRewrittenInput();
                if (rewrittenInput != null && !rewrittenInput.isEmpty()) {
                    log.info("[OrchestrationStateAccessor] Read step rewrittenInput for resume: stepId={}, rewrittenInput='{}'",
                        stepId, rewrittenInput.length() > 200 ? rewrittenInput.substring(0, 200) + "..." : rewrittenInput);
                    return rewrittenInput;
                }
            }
            return null;
        });
    }

    /** Read L2_STEP_THREAD_MAP from orchestration graph state */
    public Optional<Map<String, String>> readStepThreadMap(ToolContext ctx) {
        return withState(ctx, state -> {
            Map<String, String> map = StepThreadMapHelper.get(state);
            return map.isEmpty() ? null : map;
        });
    }

    /** Read the raw resume binding (toolName + separator + threadId) for a step. */
    public Optional<String> readStepResumeBinding(ToolContext ctx, String stepId) {
        if (stepId == null) return Optional.empty();
        return withState(ctx, state -> StepResumeBindingHelper.get(state).get(stepId));
    }

    /**
     * Clear the step's l2ThreadId fallback so a cancelled/switched step can never re-expose
     * an old pointer. Mutates the same step object held by graph state (status updates rely
     * on the same semantics).
     */
    public boolean clearStepL2ThreadId(ToolContext ctx, String stepId) {
        if (stepId == null) return false;
        return withState(ctx, state -> {
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            OrchestrationStep step = StepFinder.findById(steps, stepId).orElse(null);
            if (step == null) return false;
            step.setL2ThreadId(null);
            return true;
        }).orElse(false);
    }

    /**
     * Check if the current step has cancelSignal=true.
     * Doesn't care about step origin — unified for both L1-adopted and orchestration-decomposed cancel.
     */
    public boolean isCancelStep(ToolContext ctx, String stepId) {
        if (stepId == null) return false;
        return withState(ctx, state -> {
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            return StepFinder.findById(steps, stepId)
                .map(OrchestrationStep::isCancelSignal)
                .orElse(false);
        }).orElse(false);
    }
}
