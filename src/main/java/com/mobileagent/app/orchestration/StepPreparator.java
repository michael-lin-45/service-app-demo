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

        // ===== 1. Parse plan into STEPS on first call =====
        @SuppressWarnings("unchecked")
        List<?> stepsRaw = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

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

        return updates;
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
                steps.add(step);

                log.info("[StepPreparator] Parsed step: index={} domain={} intent={} condition={}",
                    step.getIndex(), step.getDomain(), step.getIntent(), step.getCondition());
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
