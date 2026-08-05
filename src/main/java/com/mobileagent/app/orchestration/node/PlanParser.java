package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses orch_plan (PlannerAgent LLM JSON output) into List&lt;OrchestrationStep&gt;.
 *
 * <p>Handles:
 * <ul>
 *   <li>Markdown code fences (```json ... ```)</li>
 *   <li>Root object with "steps" array</li>
 *   <li>Bare array of steps</li>
 *   <li>orch_plan value may be String or Message type</li>
 * </ul>
 *
 * <p>Extracted from StepPreparator to isolate plan parsing as a single responsibility.
 */
@Slf4j
@Component
public class PlanParser {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final StepTypeResolver stepTypeResolver;

    public PlanParser(StepTypeResolver stepTypeResolver) {
        this.stepTypeResolver = stepTypeResolver;
    }

    /**
     * Parse orch_plan from state into a list of OrchestrationStep objects.
     *
     * @param state Current OverAllState containing orch_plan
     * @return parsed steps, or null if plan is absent/invalid
     */
    public List<OrchestrationStep> parsePlanIntoSteps(OverAllState state) {
        try {
            Object planObj = state.value(OrchestrationStateKeys.ORCH_PLAN).orElse(null);
            if (planObj == null) return null;

            // ReactAgent outputKey writes AssistantMessage, not String
            String planJson;
            if (planObj instanceof Message msg) {
                planJson = msg.getText();
                log.info("[PlanParser] orch_plan is Message type, extracted text length={}", planJson != null ? planJson.length() : 0);
            } else {
                planJson = planObj.toString();
                log.info("[PlanParser] orch_plan is {} type, toString length={}", planObj.getClass().getSimpleName(), planJson.length());
            }

            if (planJson == null || planJson.isEmpty()) {
                log.warn("[PlanParser] orch_plan text content is empty");
                return null;
            }

            // Strip markdown code fences if present
            planJson = stripMarkdownFence(planJson);

            JsonNode root = OBJECT_MAPPER.readTree(planJson);

            // Root may be { "steps": [...], "reasoning": "..." } or bare [...]
            JsonNode stepsNode = root.has("steps") ? root.get("steps") : root;

            if (!stepsNode.isArray()) {
                log.warn("[PlanParser] orch_plan does not contain a steps array, got: {}",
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
                step.setStatus(StepStatus.PENDING);

                // Phase 2A: Generate stable stepId (s-0, s-1, s-2...)
                step.setStepId("s-" + step.getIndex());

                // P2: Resolve StepType (L2/SKILL) from intent name
                step.setStepType(stepTypeResolver.resolve(step.getIntent()));

                // Phase 2A: Parse dependsOnStepIds (Planner may output it)
                // Normalize numeric indices to stepId format: "0" → "s-0", "1,2" → "s-1,s-2"
                // Planner outputs numeric indices, but findStepById() expects stepId format ("s-0")
                JsonNode dependsNode = stepNode.get("dependsOnStepIds");
                String dependsOnRaw = (dependsNode == null || dependsNode.isNull() || dependsNode.asText("").isEmpty())
                    ? null : dependsNode.asText();
                step.setDependsOnStepIds(normalizeDependsOnStepIds(dependsOnRaw));

                steps.add(step);

                log.info("[PlanParser] Parsed step: index={} stepId={} domain={} intent={} condition={} dependsOn={}",
                    step.getIndex(), step.getStepId(), step.getDomain(), step.getIntent(),
                    step.getCondition(), step.getDependsOnStepIds());
            }

            // Print full PlannerAgent plan (debug essential) — rewrittenInput full text, no truncation
            log.info("[PlanParser] ========== PlannerAgent PLAN ({} steps) ==========", steps.size());
            for (OrchestrationStep s : steps) {
                log.info("[PlanParser]   ── Step s-{} ──", s.getIndex());
                log.info("[PlanParser]     domain={}  intent={}  condition={}  dependsOn={}",
                    s.getDomain(), s.getIntent(), s.getCondition(), s.getDependsOnStepIds());
                log.info("[PlanParser]     desc='{}'", s.getDescription());
                log.debug("[PlanParser]     rewrittenInput='{}'", s.getRewrittenInput());
            }
            log.info("[PlanParser] ========== END PLAN ==========");

            return steps;
        } catch (Exception e) {
            log.error("[PlanParser] Failed to parse orch_plan into steps", e);
            return null;
        }
    }

    String stripMarkdownFence(String json) {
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

    /**
     * Normalize dependsOnStepIds from planner output to stepId format.
     * Planner may output numeric indices ("0", "1") or stepId format ("s-0", "s-1").
     * Always normalize to stepId format so findStepById() can match.
     *
     * Examples: "0" → "s-0", "1,2" → "s-1,s-2", "s-0,s-1" → "s-0,s-1" (idempotent)
     */
    String normalizeDependsOnStepIds(String dependsOn) {
        if (dependsOn == null || dependsOn.isEmpty()) return null;
        String[] parts = dependsOn.split("\\s*,\\s*");
        List<String> normalized = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            try {
                int idx = Integer.parseInt(part);
                normalized.add("s-" + idx);
            } catch (NumberFormatException e) {
                normalized.add(part); // already stepId format or other
            }
        }
        return normalized.isEmpty() ? null : String.join(",", normalized);
    }
}
