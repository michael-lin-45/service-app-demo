package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Step preparation — injects rewrittenInput into messages for ReactAgent consumption.
 * Core operation: take the current OrchestrationStep, build a user message from
 * its rewrittenInput, and update all observability fields in OverAllState.
 *
 * <h3>Plan Parsing (v4.3)</h3>
 * <p>On first call, if STEPS is empty but orch_plan has content,
 * parse orch_plan JSON into List&lt;OrchestrationStep&gt; and write to STEPS.
 * This solves the chicken-and-egg problem: planNode routing checks orch_plan,
 * but STEPS (needed by domain agents) is only populated here.
 */
@Slf4j
@Component
public class StepPreparator {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * Prepare step input for ReactAgent node.
     * Core operation: inject rewrittenInput as user message into messages.
     * Also update observability fields.
     *
     * <p>On first call, parses orch_plan into STEPS if STEPS is empty.
     *
     * @param state Current OverAllState
     * @return Map of state updates to merge
     */
    public Map<String, Object> prepareStep(OverAllState state) {
        Map<String, Object> updates = new LinkedHashMap<>();

        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
        @SuppressWarnings("unchecked")
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

        // ===== 0. REPLANNING merge: planNode just re-planned for an interruption =====
        if ("REPLANNING".equals(orchStatus) && state.value("orch_plan").isPresent()) {
            List<OrchestrationStep> newPlannedSteps = parsePlanIntoSteps(state);
            if (newPlannedSteps != null && !newPlannedSteps.isEmpty()) {
                int replanLevel = (int) state.value(OrchestrationStateKeys.REPLAN_LEVEL).orElse(2);
                String interruptedStepId = (String) state.value(OrchestrationStateKeys.REPLAN_INTERRUPTED_STEP_ID).orElse("");
                Object condAnswerObj = state.value(OrchestrationStateKeys.REPLAN_CONDITIONAL_ANSWER).orElse(null);

                List<Object> merged = new ArrayList<>(stepsRaw);
                String firstNewStepId = null;
                for (int i = 0; i < newPlannedSteps.size(); i++) {
                    OrchestrationStep ps = newPlannedSteps.get(i);
                    ps.setLevel(replanLevel);
                    ps.setIndex(merged.size());
                    ps.setStepId("s-ins-" + Integer.toHexString((int)(System.nanoTime() & 0xFFFFFF)) + "-" + i);
                    ps.setStatus(StepStatus.PENDING);
                    if (i == 0) firstNewStepId = ps.getStepId();
                    merged.add(ps);
                    log.info("[StepPreparator] Merged replan step: stepId={}, index={}, level={}, domain={}, intent={}",
                        ps.getStepId(), ps.getIndex(), ps.getLevel(), ps.getDomain(), ps.getIntent());
                }

                if (condAnswerObj instanceof com.mobileagent.app.orchestration.model.ConditionalAnswer ca
                        && firstNewStepId != null && !interruptedStepId.isEmpty()) {
                    ca.setDependsOnStepId(firstNewStepId);
                    for (Object obj : merged) {
                        if (obj instanceof OrchestrationStep s && interruptedStepId.equals(s.getStepId())) {
                            s.setConditionalAnswer(ca);
                            log.info("[StepPreparator] Set ConditionalAnswer on interrupted stepId={}: dependsOn={}, condition={}",
                                s.getStepId(), firstNewStepId, ca.getCondition());
                            break;
                        }
                    }
                }

                // Prepare the first new step for execution
                OrchestrationStep firstStep = newPlannedSteps.get(0);
                firstStep.setStatus(StepStatus.RUNNING);
                String rewrittenInput = firstStep.getRewrittenInput();
                if (rewrittenInput == null || rewrittenInput.isEmpty()) {
                    rewrittenInput = firstStep.getDescription();
                }

                updates.put(OrchestrationStateKeys.STEPS, merged);
                updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, firstStep.getIndex());
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");
                updates.put(OrchestrationStateKeys.WAITING_STEP_ID, ""); // clear so L2GraphTool uses CURRENT_STEP_INDEX
                updates.put("messages", List.of(new UserMessage(rewrittenInput)));
                updates.put(OrchestrationStateKeys.CURRENT_ACTION, describeStep(firstStep));
                updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
                updates.put(OrchestrationStateKeys.AGENT_NAME, firstStep.getDomain().toLowerCase() + "_agent");
                updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");
                updates.put(OrchestrationStateKeys.REPLAN_LEVEL, null);
                updates.put(OrchestrationStateKeys.REPLAN_INTERRUPTED_STEP_ID, null);
                updates.put(OrchestrationStateKeys.REPLAN_CONDITIONAL_ANSWER, null);

                log.info("[StepPreparator] REPLANNING prepared first step: stepId={}, index={}, domain={}, intent={}",
                    firstStep.getStepId(), firstStep.getIndex(), firstStep.getDomain(), firstStep.getIntent());

                passThroughStepThreadMap(state, updates);
                return updates;
            } else {
                log.warn("[StepPreparator] REPLANNING but planNode produced no steps — aborting");
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
                return updates;
            }
        }

        // ===== 1. Parse plan into STEPS on first call =====
        if ((stepsRaw == null || stepsRaw.isEmpty()) && state.value("orch_plan").isPresent()) {
            List<OrchestrationStep> parsedSteps = parsePlanIntoSteps(state);
            if (parsedSteps != null && !parsedSteps.isEmpty()) {
                updates.put(OrchestrationStateKeys.STEPS, parsedSteps);
                stepsRaw = parsedSteps;
                log.info("[StepPreparator] Parsed {} steps from orch_plan", parsedSteps.size());
            } else {
                log.warn("[StepPreparator] orch_plan present but failed to parse steps — aborting");
                updates.put(OrchestrationStateKeys.ORCH_STATUS, "DONE");
                return updates;
            }
        }

        // ===== 2. Get current step =====
        int currentIndex = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        OrchestrationStep step = getStepAtIndex(stepsRaw, currentIndex);
        if (step == null) {
            log.warn("[StepPreparator.prepareStep] No step at index {}, cannot prepare", currentIndex);
            return Map.of(OrchestrationStateKeys.ORCH_STATUS, "DONE");
        }

        // ===== 3. Inject rewrittenInput as user message =====
        // ReactAgent expects Message objects in messages, NOT HashMap
        String rewrittenInput = step.getRewrittenInput();
        if (rewrittenInput == null || rewrittenInput.isEmpty()) {
            rewrittenInput = step.getDescription(); // fallback
        }
        updates.put("messages", List.of(new UserMessage(rewrittenInput)));

        // ===== 4. Update observability fields =====
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, step.getIndex());
        updates.put(OrchestrationStateKeys.CURRENT_ACTION, describeStep(step));
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
        updates.put(OrchestrationStateKeys.AGENT_NAME, step.getDomain().toLowerCase() + "_agent");
        updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");
        updates.put(OrchestrationStateKeys.NEXT_ACTION, describeNextStep(stepsRaw, step));
        updates.put(OrchestrationStateKeys.ORCH_STATUS, "EXECUTING");

        // 5. Mark step as RUNNING
        step.setStatus(StepStatus.RUNNING);

        log.info("[StepPreparator.prepareStep] Prepared step {}/{}: domain={} intent={} action={}",
            step.getIndex(), stepsRaw.size(), step.getDomain(), step.getIntent(),
            describeStep(step));

        passThroughStepThreadMap(state, updates);
        return updates;
    }

    /**
     * Pass through L2_STEP_THREAD_MAP — ReplaceStrategy clears keys not in node output.
     * Same pattern as OrchestrationCondition.passThroughStepThreadMap().
     */
    private void passThroughStepThreadMap(OverAllState state, Map<String, Object> updates) {
        if (!updates.containsKey(OrchestrationStateKeys.L2_STEP_THREAD_MAP)) {
            Object stepThreadMap = state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(null);
            if (stepThreadMap != null) {
                updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
            }
        }
    }

    // ==================== Plan Parsing ====================

    /**
     * Parse orch_plan (Planner LLM JSON output) into List&lt;OrchestrationStep&gt;.
     *
     * <p>Handles:
     * <ul>
     *   <li>Markdown code fences (```json ... ```)</li>
     *   <li>Root object with "steps" array</li>
     *   <li>Bare array of steps</li>
     *   <li>orch_plan value may be String or other object type</li>
     * </ul>
     */
    private List<OrchestrationStep> parsePlanIntoSteps(OverAllState state) {
        try {
            Object planObj = state.value("orch_plan").orElse(null);
            if (planObj == null) return null;

            // ReactAgent outputKey writes AssistantMessage, not String
            String planJson;
            if (planObj instanceof Message msg) {
                planJson = msg.getText();
                log.info("[StepPreparator] orch_plan is Message type, extracted text length={}", planJson != null ? planJson.length() : 0);
            } else {
                planJson = planObj.toString();
                log.info("[StepPreparator] orch_plan is {} type, toString length={}", planObj.getClass().getSimpleName(), planJson.length());
            }

            if (planJson == null || planJson.isEmpty()) {
                log.warn("[StepPreparator] orch_plan text content is empty");
                return null;
            }

            // Strip markdown code fences if present
            planJson = stripMarkdownFence(planJson);

            JsonNode root = OBJECT_MAPPER.readTree(planJson);

            // Root may be { "steps": [...], "reasoning": "..." } or bare [...]
            JsonNode stepsNode = root.has("steps") ? root.get("steps") : root;

            if (!stepsNode.isArray()) {
                log.warn("[StepPreparator] orch_plan does not contain a steps array, got: {}",
                    stepsNode.getNodeType());
                return null;
            }

            List<OrchestrationStep> steps = new ArrayList<>();
            for (JsonNode stepNode : stepsNode) {
                OrchestrationStep step = new OrchestrationStep();
                step.setIndex(stepNode.path("index").asInt(0));
                step.setDomain(stepNode.path("domain").asText(""));
                step.setIntent(stepNode.path("intent").asText(""));
                step.setDescription(stepNode.path("description").asText(""));
                step.setRewrittenInput(stepNode.path("rewrittenInput").asText(
                    stepNode.path("description").asText("")));  // fallback to description
                // condition: null if absent or explicitly null
                JsonNode condNode = stepNode.get("condition");
                step.setCondition((condNode == null || condNode.isNull() || condNode.asText("").isEmpty())
                    ? null : condNode.asText());
                // type: default EXECUTE
                String typeStr = stepNode.path("type").asText("EXECUTE");
                try {
                    step.setType(StepType.valueOf(typeStr));
                } catch (IllegalArgumentException e) {
                    step.setType(StepType.EXECUTE);
                }
                step.setStatus(StepStatus.PENDING);

                // Phase 2A: Generate stable stepId (s-0, s-1, s-2...)
                step.setStepId("s-" + step.getIndex());
                // Phase 2A: Initial plan steps get level=1
                step.setLevel(1);

                // Phase 2A: Parse dependsOnStepIndex (Planner may output it)
                JsonNode dependsNode = stepNode.get("dependsOnStepIndex");
                step.setDependsOnStepIndex((dependsNode == null || dependsNode.isNull() || dependsNode.asText("").isEmpty())
                    ? null : dependsNode.asText());

                steps.add(step);

                log.info("[StepPreparator] Parsed step: index={} stepId={} domain={} intent={} condition={} dependsOn={}",
                    step.getIndex(), step.getStepId(), step.getDomain(), step.getIntent(),
                    step.getCondition(), step.getDependsOnStepIndex());
            }

            return steps;
        } catch (Exception e) {
            log.error("[StepPreparator] Failed to parse orch_plan into steps", e);
            return null;
        }
    }

    private String stripMarkdownFence(String json) {
        String trimmed = json.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            int lastBacktick = trimmed.lastIndexOf("```");
            if (firstNewline > 0 && lastBacktick > firstNewline) {
                trimmed = trimmed.substring(firstNewline + 1, lastBacktick).trim();
            }
        }
        return trimmed;
    }

    // ==================== Helpers ====================

    private String describeStep(OrchestrationStep step) {
        return step.getIntent() + "→" + step.getDescription();
    }

    private String describeNextStep(List<?> steps, OrchestrationStep current) {
        int nextIdx = current.getIndex() + 1;
        OrchestrationStep next = getStepAtIndex(steps, nextIdx);
        if (next != null) {
            return next.getIntent() + "→" + next.getDescription();
        }
        return "无（最后一步）";
    }

    @SuppressWarnings("unchecked")
    private OrchestrationStep getStepAtIndex(List<?> steps, int index) {
        if (steps == null || index < 0 || index >= steps.size()) return null;
        Object obj = steps.get(index);
        if (obj instanceof OrchestrationStep) return (OrchestrationStep) obj;
        // PlannerAgent may output steps as LinkedHashMap (from JSON deserialization)
        // Handle this gracefully — return null, caller should handle
        return null;
    }
}
