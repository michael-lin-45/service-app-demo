package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
    private static final java.util.regex.Pattern CJK =
        java.util.regex.Pattern.compile("[\\u3400-\\u9fff\\uf900-\\ufaff]");
    private static final Map<String, String> INTENT_ENGLISH = Map.ofEntries(
        Map.entry("TRANSFER", "Transfer money"),
        Map.entry("BILL_QUERY", "Query bill details"),
        Map.entry("BILL_ACCOUNT_QUERY", "Query account balance and holdings"),
        Map.entry("WEALTH_FILTER", "Filter wealth products"),
        Map.entry("WEALTH_RECOMMEND", "Recommend wealth products"),
        Map.entry("WEALTH_INTERPRET", "Explain wealth products"),
        Map.entry("WEALTH_PURCHASE", "Purchase a wealth product"),
        Map.entry("WEALTH_RISK_ASSESSMENT", "Assess risk tolerance"),
        Map.entry("WEALTH_PORTFOLIO_COMPARE", "Compare portfolios"),
        Map.entry("WEALTH_PLANNING_REPORT", "Produce a wealth planning report"),
        Map.entry("WEALTH_MARKET_INSIGHT", "Summarize market conditions"),
        Map.entry("ACCOUNT_ASSET_ANALYSIS", "Analyze account assets"),
        Map.entry("CLARIFY_PENDING", "Clarify pending information"));

    private final StepTypeResolver stepTypeResolver;

    public PlanParser(StepTypeResolver stepTypeResolver) {
        this.stepTypeResolver = stepTypeResolver;
    }

    private static boolean englishTurn(OverAllState state) {
        return com.mobileagent.app.i18n.AppLocale.isEnglish(
            state.<String>value(OrchestrationStateKeys.TURN_LOCALE).orElse("zh-CN"));
    }

    /**
     * 英文轮步骤输入规范化：模型可能把中文改写带进英文轮。
     * 优先用英文 description，其次用意图英文短语；都不可用时保留原值并记 WARN。
     * 中文分支不经过此方法，原值逐字保留。
     */
    private static String englishStepInput(String rewrittenInput, String description, String intent) {
        if (rewrittenInput == null || !CJK.matcher(rewrittenInput).find()) return rewrittenInput;
        if (description != null && !description.isBlank() && !CJK.matcher(description).find()) {
            return description;
        }
        String label = INTENT_ENGLISH.get(intent);
        if (label != null) return label;
        log.warn("[PlanParser] English turn step input still contains non-English text: intent={}", intent);
        return rewrittenInput;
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

            // Use 0-based list position as index (same pattern as ReplanExecutor).
            // Planner may output 1-based indices (1,2,3) but all readers expect 0-based (0,1,2).
            // Build a planner-index → stepId mapping so dependsOnStepIds can be remapped in a second pass.
            List<OrchestrationStep> steps = new ArrayList<>();
            Map<Integer, String> plannerIndexToStepId = new HashMap<>();

            for (JsonNode stepNode : stepsNode) {
                OrchestrationStep step = new OrchestrationStep();
                int plannerIndex = stepNode.path("index").asInt(steps.size());
                // 0-based list position — the canonical index for all downstream readers
                step.setIndex(steps.size());
                step.setDomain(stepNode.path("domain").asText(""));
                step.setIntent(stepNode.path("intent").asText(""));
                step.setDescription(stepNode.path("description").asText(""));
                step.setRewrittenInput(stepNode.path("rewrittenInput").asText(
                    stepNode.path("description").asText("")));  // fallback to description
                if (englishTurn(state)) {
                    step.setRewrittenInput(englishStepInput(step.getRewrittenInput(), step.getDescription(), step.getIntent()));
                }
                // condition: null if absent or explicitly null
                JsonNode condNode = stepNode.get("condition");
                if (condNode != null && !condNode.isNull() && !condNode.isTextual()) {
                    log.warn("[PlanParser] Rejecting planner condition with unsupported type: plannerIndex={} type={}",
                            plannerIndex, condNode.getNodeType());
                    return null;
                }
                step.setCondition((condNode == null || condNode.isNull() || condNode.asText("").isEmpty())
                    ? null : condNode.asText());
                step.setStatus(StepStatus.PENDING);

                // Phase 2A: Generate stable stepId from 0-based index (s-0, s-1, s-2...)
                step.setStepId("s-" + step.getIndex());

                // P2: Resolve StepType (L2/SKILL) from intent name
                step.setStepType(stepTypeResolver.resolve(step.getIntent()));

                // Map planner's index to our stepId for dependsOnStepIds resolution
                plannerIndexToStepId.put(plannerIndex, step.getStepId());

                // Store raw dependsOnStepIds for second-pass remapping
                JsonNode dependsNode = stepNode.get("dependsOnStepIds");
                if (dependsNode != null && !dependsNode.isNull()) {
                    if (dependsNode.isArray()) {
                        List<String> items = new ArrayList<>();
                        for (JsonNode item : dependsNode) {
                            items.add(item.asText());
                        }
                        step.setDependsOnStepIds(String.join(",", items));
                    } else {
                        step.setDependsOnStepIds(dependsNode.asText(""));
                    }
                }

                steps.add(step);

                log.info("[PlanParser] Parsed step: plannerIndex={} index={} stepId={} domain={} intent={} condition={} dependsOnRaw={}",
                    plannerIndex, step.getIndex(), step.getStepId(), step.getDomain(), step.getIntent(),
                    step.getCondition(), step.getDependsOnStepIds());
            }

            // Second pass: remap dependsOnStepIds from planner indices to 0-based stepIds
            // e.g. planner index 2 → plannerIndexToStepId.get(2) → "s-1" (0-based)
            for (OrchestrationStep step : steps) {
                String raw = step.getDependsOnStepIds();
                if (step.getCondition() != null && !hasConditionDependencies(raw, step, plannerIndexToStepId)) {
                    log.warn("[PlanParser] Rejecting conditional step with an unresolved dependency: stepId={}",
                            step.getStepId());
                    return null;
                }
                if (raw != null && !raw.isEmpty()) {
                    step.setDependsOnStepIds(remapDependsOnStepIds(raw, plannerIndexToStepId));
                }
                log.info("[PlanParser] Remapped step: stepId={} dependsOn={}", step.getStepId(), step.getDependsOnStepIds());
            }

            String request = state.value(OrchestrationStateKeys.ORIGINAL_REQUEST, "");
            boolean replanning = OrchestrationStatus.REPLANNING.name()
                    .equals(state.value(OrchestrationStateKeys.ORCH_STATUS, ""));
            if (!AvailableBalanceRequestCondition.bind(request, replanning, steps)) {
                log.warn("[PlanParser] Rejecting unbound read-only product balance condition");
                return null;
            }

            // Print full PlannerAgent plan (debug) — rewrittenInput full text, no truncation
            log.debug("[PlanParser] ========== PlannerAgent PLAN ({} steps) ==========", steps.size());
            for (OrchestrationStep s : steps) {
                log.debug("[PlanParser]   ── Step {} ── index={} domain={} intent={} stepType={} condition={} dependsOn={}",
                    s.getStepId(), s.getIndex(), s.getDomain(), s.getIntent(), s.getStepType(), s.getCondition(), s.getDependsOnStepIds());
                log.debug("[PlanParser]     desc='{}'", s.getDescription());
                log.debug("[PlanParser]     rewrittenInput='{}'", s.getRewrittenInput());
            }
            log.debug("[PlanParser] ========== END PLAN ==========");

            return steps;
        } catch (Exception e) {
            log.error("[PlanParser] Failed to parse orch_plan into steps", e);
            return null;
        }
    }

    private static boolean hasConditionDependencies(String raw, OrchestrationStep step,
                                                     Map<Integer, String> plannerIndexToStepId) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        for (String entry : raw.split(",", -1)) {
            String id = entry.strip();
            try {
                id = plannerIndexToStepId.get(Integer.parseInt(id));
            } catch (NumberFormatException ignored) {
                // Existing callers may already emit a remapped step ID.
            }
            if (id == null || id.equals(step.getStepId()) || !plannerIndexToStepId.containsValue(id)) {
                return false;
            }
        }
        return true;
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
     * Remap dependsOnStepIds from planner indices to 0-based stepIds using the mapping.
     *
     * Planner outputs 1-based indices (1,2,3). plannerIndexToStepId maps those
     * to 0-based stepIds (s-0,s-1,s-2). Falls back to passthrough for already-stepId
     * format or unrecognized values.
     *
     * Examples (with mapping {1→s-0, 2→s-1, 3→s-2}):
     *   "2" → "s-1", "1,2" → "s-0,s-1", "s-0" → "s-0" (idempotent)
     */
    String remapDependsOnStepIds(String dependsOn, Map<Integer, String> plannerIndexToStepId) {
        if (dependsOn == null || dependsOn.isEmpty()) return null;
        String[] parts = dependsOn.split("\\s*,\\s*");
        List<String> remapped = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            try {
                int plannerIdx = Integer.parseInt(part);
                String stepId = plannerIndexToStepId.get(plannerIdx);
                remapped.add(stepId != null ? stepId : "s-" + plannerIdx);
            } catch (NumberFormatException e) {
                remapped.add(part); // already stepId format or other
            }
        }
        return remapped.isEmpty() ? null : String.join(",", remapped);
    }
}
