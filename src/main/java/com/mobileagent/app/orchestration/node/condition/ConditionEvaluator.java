package com.mobileagent.app.orchestration.node.condition;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.DomainOutputKeyResolver;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.node.condition.ConditionClassifier.CompoundParts;
import com.mobileagent.app.util.TemplateUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Condition evaluator — extracted from OrchestrationCondition (God Class decomposition).
 *
 * <p>Owns ALL condition evaluation logic: classification-first pipeline (NUMERIC / SEMANTIC /
 * COMPOUND), scoped result resolution, redundant condition step collapse, and conditional
 * answer target discovery.
 *
 * <h3>Shared Mutable State</h3>
 * <p>{@code collapseRedundantConditionSteps} and {@code findConditionalAnswerTarget} mutate
 * the {@code stepsRaw} (List&lt;Object&gt;) list <b>in place</b> — they mark steps COMPLETED /
 * SKIPPED / CANCELLED and clear conditionalAnswer fields directly on the shared step objects.
 * This is ACCEPTABLE because the caller (OrchestrationCondition coordinator) passes the same
 * {@code stepsRaw} reference that will later be written back into state via
 * {@code updates.put(STEPS, stepsRaw)}. No defensive copy is made — both methods operate on
 * the live step list so that subsequent code in the same checkAndRoute cycle sees the mutations.
 *
 * <h3>Dependencies</h3>
 * <ul>
 *   <li>{@link DomainOutputKeyResolver} — domain→outputKey mapping for scoped result resolution</li>
 *   <li>{@link ConditionFieldProviderResolver} — alias field resolution for numeric extraction fallback</li>
 *   <li>{@code domainChatClient} {@link ChatClient} — LLM evaluation for SEMANTIC conditions</li>
 * </ul>
 */
@Slf4j
@Component
public class ConditionEvaluator {

    private static final Pattern UNBOUND_STEP_RESULT = Pattern.compile(
            "(?i)\\bsteps?\\s*(?:\\d+|\\[\\s*\\d+\\s*\\])\\s*\\.\\s*[A-Za-z_$]");

    private final DomainOutputKeyResolver domainOutputKeyResolver;
    private final ConditionFieldProviderResolver conditionFieldProviderResolver;
    private final ChatClient conditionChatClient;

    public ConditionEvaluator(DomainOutputKeyResolver domainOutputKeyResolver,
                               ConditionFieldProviderResolver conditionFieldProviderResolver,
                               @Qualifier("domainChatClient") ChatClient conditionChatClient) {
        this.domainOutputKeyResolver = domainOutputKeyResolver;
        this.conditionFieldProviderResolver = conditionFieldProviderResolver;
        this.conditionChatClient = conditionChatClient;
    }

    // ==================== Phase 2D: Conditional Answer Evaluation ====================

    /**
     * Find an INTERRUPTED step whose conditionalAnswer depends on the just-completed stepId,
     * and evaluate the condition.
     *
     * <p>Supports comma-separated dependsOnStepId in ConditionalAnswer (e.g., "s-0,s-1").
     * Only evaluates when ALL depended-on steps have completed — prevents premature
     * condition evaluation before all required data is available. Dependency resolution
     * is checked via {@link StepFinder#areDependenciesResolved}, the single canonical
     * implementation shared with {@code StepRouter.findNextPendingStep}.
     *
     * <p>Returns:
     * <ul>
     *   <li>Condition met → step (for AUTO_RESUME)</li>
     *   <li>Condition not met + cancelIfNotMet → step with status CANCELLED</li>
     *   <li>Condition not met + !cancelIfNotMet → null (fall through to popTopInterrupted)</li>
     * </ul>
     */
    public OrchestrationStep findConditionalAnswerTarget(List<Object> steps, String completedStepId,
                                                            Map<String, Object> stepResults) {
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.INTERRUPTED) continue;
            ConditionalAnswer ca = step.getConditionalAnswer();
            if (ca == null) continue;

            // Check if completedStepId is one of the depended-on steps
            // If dependsOnStepId is null/empty → no data dependency → evaluate immediately
            String dependsOnStepIds = ca.getDependsOnStepId();
            if (dependsOnStepIds != null && !dependsOnStepIds.isEmpty()) {
                if (!isDependedOnBy(completedStepId, dependsOnStepIds)) continue;

                // Check if ALL depended-on steps have completed
                if (!StepFinder.areDependenciesResolved(dependsOnStepIds, steps)) {
                    log.info("[ConditionEvaluator] Conditional answer not all dependencies met yet: stepId={}, dependsOn={}, completed={}",
                        step.getStepId(), dependsOnStepIds, completedStepId);
                    continue;
                }
            }
            // null/empty dependsOnStepId → no dependency → fall through to evaluate immediately

            // All dependencies met — evaluate condition with scoped results
            ConditionResult conditionResult = evaluateConditionalAnswerCondition(ca, steps, stepResults);
            log.info("[ConditionEvaluator] Conditional answer evaluation: stepId={}, condition='{}', result={}, cancelIfNotMet={}",
                step.getStepId(), ca.getCondition(), conditionResult, ca.isCancelIfNotMet());

            if (conditionResult == ConditionResult.MET) {
                return step; // Condition met → auto-resume
            } else if (conditionResult == ConditionResult.NOT_EVALUABLE) {
                // Cannot determine — clear conditionalAnswer so popTopInterrupted can recover this step.
                // Without clearing, popTopInterrupted skips steps with conditionalAnswer != null → deadlock.
                // Step stays INTERRUPTED with its waitingQuestion, so popTopInterrupted will find it and re-ask.
                log.warn("[ConditionEvaluator] Condition NOT_EVALUABLE for stepId={}, clearing conditionalAnswer (will be recovered by popTopInterrupted)",
                    step.getStepId());
                step.setConditionalAnswer(null);
                return null; // fall through — popTopInterrupted will find and re-ask
            } else {
                // NOT_MET
                if (ca.isCancelIfNotMet()) {
                    // Condition not met + "否则就算了" → cancel the step
                    step.setStatus(StepStatus.CANCELLED);
                    step.setCancelReason("条件不满足: " + ca.getCondition());
                    step.setConditionalAnswer(null);
                    log.info("[ConditionEvaluator] Condition not met + cancelIfNotMet, cancelled stepId={}, reason={}",
                        step.getStepId(), step.getCancelReason());
                    return step; // Return cancelled step so checkAndRoute can handle it
                } else {
                    // Condition not met, no cancel → clear conditional answer, fall through to popTopInterrupted
                    log.info("[ConditionEvaluator] Condition not met, clearing conditional answer for stepId={}",
                        step.getStepId());
                    step.setConditionalAnswer(null);
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Check if completedStepId is one of the comma-separated depended-on stepIds.
     */
    private boolean isDependedOnBy(String completedStepId, String dependsOnStepIds) {
        for (String depId : dependsOnStepIds.split("\\s*,\\s*")) {
            if (completedStepId.equals(depId.trim())) return true;
        }
        return false;
    }

    // ==================== Redundant Condition Step Collapse ====================

    /**
     * Collapse redundant "condition evaluation" steps produced by the planner.
     *
     * <p>When the planner creates a separate step like "判断收入是否>10000" (same intent as
     * the data-source step, with a condition field), that step would be routed to L2 again,
     * producing duplicate output. This method detects such steps and resolves them inline:
     * evaluate the condition directly and mark COMPLETED or SKIPPED — no L2 call needed.
     *
     * <p>Detection rule: step has a condition AND its dependsOn step has the same intent.
     *
     * <p><b>Mutates {@code steps} in place</b> — see class Javadoc.
     */
    public void collapseRedundantConditionSteps(List<Object> steps, Map<String, Object> stepResults) {
        for (OrchestrationStep step : StepFinder.stream(steps).toList()) {
            if (step.getStatus() != StepStatus.PENDING) continue;
            if (step.getCondition() == null || step.getCondition().isEmpty()) continue;
            if (step.getDependsOnStepIds() == null || step.getDependsOnStepIds().isEmpty()) continue;

            // Check if the depended-on step has the same intent
            String[] depIds = step.getDependsOnStepIds().split("\\s*,\\s*");
            boolean sameIntentAsDep = false;
            for (String depId : depIds) {
                if (depId.isEmpty()) continue;
                OrchestrationStep depStep = StepFinder.findById(steps, depId).orElse(null);
                if (depStep != null && step.getIntent() != null && step.getIntent().equals(depStep.getIntent())) {
                    sameIntentAsDep = true;
                    break;
                }
            }

            if (sameIntentAsDep) {
                ConditionResult result = evaluateStepCondition(step, steps, stepResults);
                if (result == ConditionResult.MET) {
                    step.setStatus(StepStatus.COMPLETED);
                } else if (result == ConditionResult.NOT_MET) {
                    step.setStatus(StepStatus.SKIPPED);
                    step.setCancelReason("条件不满足: " + step.getCondition());
                }
                // NOT_EVALUABLE: don't collapse, leave PENDING — condition data unavailable
                log.info("[ConditionEvaluator] Collapsed redundant condition step: stepId={}, intent={}, condition='{}', result={}",
                    step.getStepId(), step.getIntent(), step.getCondition(), result);
            }
        }
    }

    // ==================== Scoped Condition Evaluation ====================

    /**
     * Evaluate a step's condition against scoped results.
     * Scopes to only the results from steps that the current step depends on
     * (via {@code dependsOnStepIds}), preventing false matches from unrelated
     * step results (e.g., transfer serial "TXN277519" matching "income > 100000").
     *
     * @param step The step whose condition to evaluate
     * @param allSteps All orchestration steps
     * @param allResults All step results (will be scoped before evaluation)
     * @return MET if condition is met, NOT_MET if not met, NOT_EVALUABLE if data missing; null/empty condition → MET
     */
    public ConditionResult evaluateStepCondition(OrchestrationStep step,
                                            List<Object> allSteps, Map<String, Object> allResults) {
        log.info("[ConditionEvaluator.evaluateStepCondition] stepId={}, intent={}, condition='{}', dependsOnStepIds='{}'",
            step.getStepId(), step.getIntent(), step.getCondition(), step.getDependsOnStepIds());
        return evaluateScopedCondition(step.getCondition(), step.getDependsOnStepIds(), allSteps, allResults);
    }

    /**
     * Evaluate a ConditionalAnswer's condition against scoped results.
     * Scopes to only the results from the step(s) that the answer depends on
     * (via {@code ConditionalAnswer.dependsOnStepId}).
     */
    private ConditionResult evaluateConditionalAnswerCondition(ConditionalAnswer ca,
                                                         List<Object> allSteps, Map<String, Object> allResults) {
        return evaluateScopedCondition(ca.getCondition(), ca.getDependsOnStepId(), allSteps, allResults);
    }

    private ConditionResult evaluateScopedCondition(String condition, String dependsOn, List<Object> steps,
                                                     Map<String, Object> results) {
        return evaluateCondition(condition, filterResultsByDependency(dependsOn, steps, results),
                () -> accountResults(dependsOn, steps, results));
    }

    private Map<String, Object> accountResults(String dependsOn, List<Object> steps, Map<String, Object> results) {
        boolean explicit = dependsOn != null && !dependsOn.isBlank();
        if (explicit && !StepFinder.areDependenciesResolved(dependsOn, steps)) {
            return Map.of();
        }
        List<String> ids = explicit ? Arrays.stream(dependsOn.split(",")).map(String::strip).toList() : List.of();
        List<OrchestrationStep> accountSteps = StepFinder.stream(steps)
                .filter(step -> "BILL_ACCOUNT_QUERY".equals(step.getIntent()))
                .filter(step -> !explicit || ids.contains(step.getStepId()))
                .toList();
        if (accountSteps.size() != 1 || accountSteps.get(0).getStatus() != StepStatus.COMPLETED) {
            return Map.of();
        }
        OrchestrationStep source = accountSteps.get(0);
        String id = source.getStepId();
        if (id == null || id.isBlank()) {
            return Map.of();
        }
        Map<String, Object> owned = new LinkedHashMap<>();
        copyResultPair(results, owned, id);
        if (!owned.isEmpty() || explicit || source.getDomain() == null) {
            return owned;
        }

        // A legacy domain-only checkpoint has an identifiable owner only in a single-step domain.
        String domain = source.getDomain();
        if (StepFinder.stream(steps).filter(step -> domain.equals(step.getDomain())).count() == 1) {
            String key = domainOutputKeyResolver.getOutputKey(domain);
            if (key != null) {
                copyResultPair(results, owned, key);
            }
        }
        return owned;
    }

    private static void copyResultPair(Map<String, Object> source, Map<String, Object> target, String key) {
        if (source.containsKey(key)) {
            target.put(key, source.get(key));
        }
        String displayKey = key + "_display";
        if (source.containsKey(displayKey)) {
            target.put(displayKey, source.get(displayKey));
        }
    }

    /**
     * Filter step results to only the depended-on step(s)' results.
     *
     * <p>Supports comma-separated dependency identifiers (e.g., "1,2" or "s-0,s-1"),
     * enabling conditions that depend on multiple steps' results.
     *
     * <p>Behavior:
     * <ul>
     *   <li>dependsOn is null/empty → return allResults (backward compatible)</li>
     *   <li>dependsOn is single value → filter to that step's result</li>
     *   <li>dependsOn is comma-separated → filter to all listed steps' results</li>
     *   <li>depended-on step not found or no outputKey mapping → skip (log warning)</li>
     *   <li>no results resolved at all → return empty map (NOT_EVALUABLE downstream)</li>
     * </ul>
     *
     * <p>Domain→outputKey mapping is from yml config ({@code orchestration.agents[].domain + .outputKey}),
     * NOT from naming conventions — consistent with the project's config-as-truth principle.
     */
    private Map<String, Object> filterResultsByDependency(String dependsOn,
                                                             List<Object> allSteps, Map<String, Object> allResults) {
        if (dependsOn == null || dependsOn.isEmpty()) {
            return allResults; // No dependency — evaluate against all results
        }

        // Parse comma-separated dependency identifiers
        String[] depIdentifiers = dependsOn.split("\\s*,\\s*");
        Map<String, Object> filteredResults = new LinkedHashMap<>();
        boolean anyResolved = false;

        for (String depId : depIdentifiers) {
            if (depId.isEmpty()) continue;

            OrchestrationStep depStep = StepFinder.findById(allSteps, depId).orElse(null);
            if (depStep == null) {
                log.warn("[ConditionEvaluator] Cannot find depended-on step: {}, skipping", depId);
                continue;
            }

            String outputKey = domainOutputKeyResolver.getOutputKey(depStep.getDomain());
            if (outputKey == null) {
                log.warn("[ConditionEvaluator] No outputKey mapping for domain={}, skipping step {}",
                    depStep.getDomain(), depStep.getStepId());
                continue;
            }

            // Add the result and its _display variant
            if (allResults.containsKey(outputKey)) {
                filteredResults.put(outputKey, allResults.get(outputKey));
                anyResolved = true;
            }
            // Also include _display variant (client-visible natural language from STEP_DISPLAY_CONTENT)
            // so FieldTargetedExtractor can match Chinese field names in natural language output
            String displayKey = outputKey + "_display";
            if (allResults.containsKey(displayKey)) {
                filteredResults.put(displayKey, allResults.get(displayKey));
            }
            // Also include stepId-level entries (s-1, s-1_display) for FieldTargetedExtractor
            String stepIdKey = depStep.getStepId();
            if (allResults.containsKey(stepIdKey)) {
                filteredResults.put(stepIdKey, allResults.get(stepIdKey));
            }
            String stepIdDisplayKey = stepIdKey + "_display";
            if (allResults.containsKey(stepIdDisplayKey)) {
                filteredResults.put(stepIdDisplayKey, allResults.get(stepIdDisplayKey));
            }
        }

        if (!anyResolved) {
            log.error("[ConditionEvaluator] No results resolved for dependsOn='{}', availableStepIds={}, availableResultKeys={}",
                dependsOn,
                allSteps.stream()
                    .filter(s -> s instanceof OrchestrationStep)
                    .map(s -> ((OrchestrationStep) s).getStepId())
                    .toList(),
                allResults.keySet());
            return Map.of(); // No data → NOT_EVALUABLE downstream (honest signal, not cross-step contamination)
        }

        log.info("[ConditionEvaluator] Filtered results: dependsOn='{}' → keys={}", dependsOn, filteredResults.keySet());
        return filteredResults;
    }

    // ==================== Condition Evaluation (classification-first pipeline) ====================

    /**
     * Evaluate a step's condition string using classification-first pipeline.
     *
     * <p><b>Architecture: classify → route → evaluate</b>
     * <ol>
     *   <li>Classify condition into NUMERIC / SEMANTIC / COMPOUND (examines condition string ONLY)</li>
     *   <li>NUMERIC → parse field+operator+threshold → field-targeted extraction → compare</li>
     *   <li>SEMANTIC → LLM evaluation with orch-condition-eval.st template</li>
     *   <li>COMPOUND → split on conjunctions → evaluate each sub-condition recursively → combine</li>
     * </ol>
     *
     * <p>This eliminates the old code-first approach where regex scanning ALL numbers in results
     * produced false positives (serial numbers, dates, values from unrelated fields).
     * Now, semantic conditions are never hijacked because classification happens BEFORE
     * any result inspection.
     *
     * <p>IMPORTANT: Callers should use {@link #evaluateStepCondition} or
     * {@link #evaluateConditionalAnswerCondition} which scope results to
     * depended-on steps. Calling this directly with all stepResults may
     * produce false matches from unrelated step results.
     */
    private ConditionResult evaluateCondition(String condition, Map<String, Object> stepResults,
                                              Supplier<Map<String, Object>> accountResults) {
        if (condition == null || condition.isEmpty()) return ConditionResult.MET;

        if (UNBOUND_STEP_RESULT.matcher(condition).find()) {
            log.warn("[ConditionEvaluator] Unsupported planner step-result expression");
            return ConditionResult.NOT_EVALUABLE;
        }
        ConditionType type = ConditionClassifier.classify(condition);
        log.info("[ConditionEvaluator.evaluateCondition] Classified: condition='{}' → type={}", condition, type);

        return switch (type) {
            case COMPOUND -> evaluateCompoundCondition(condition, stepResults, accountResults);
            case NUMERIC  -> evaluateNumericCondition(condition, stepResults, accountResults);
            case SEMANTIC -> {
                String field = NumericCondition.comparisonField(condition);
                if (conditionFieldProviderResolver.isDeclaredUnavailable(field)
                        || conditionFieldProviderResolver.resolveAccountAmountLabels(field).isPresent()) {
                    yield evaluateNumericCondition(condition, stepResults, accountResults);
                }
                yield evaluateWithLLM(condition, stepResults);
            }
        };
    }

    /**
     * Evaluate a NUMERIC condition: parse field+operator+threshold, extract field value, compare.
     *
     * <p>Pipeline:
     * <ol>
     *   <li>Parse condition → NumericCondition (fieldName, operator, threshold)</li>
     *   <li>Field-targeted extraction from stepResults → Double value</li>
     *   <li>If field not found → try alias fields from the same provider intent</li>
     *   <li>Compare value against threshold</li>
     *   <li>If field and all aliases not found or parse fails → NOT_EVALUABLE (no LLM fallback for numeric)</li>
     * </ol>
     *
     * <p>This replaces the old tryCodeEvaluation + compareStepResults which scanned ALL numbers.
     * Key fix: when the field is missing, tries alias fields from the same provider intent
     * (e.g., condition="剩余金额>0" → L2 outputs "可用余额：78650.00元" → alias "可用余额" matches),
     * then returns NOT_EVALUABLE instead of falling back to LLM guessing.
     */
    private ConditionResult evaluateNumericCondition(String condition, Map<String, Object> stepResults,
                                                     Supplier<Map<String, Object>> accountResults) {
        NumericCondition parsed = NumericCondition.parse(condition);
        if (parsed == null) {
            // Parse failed — should not happen if classifier said NUMERIC, but defensive
            log.info("[ConditionEvaluator.evaluateNumericCondition] Condition classified as NUMERIC but cannot be parsed: '{}', returning NOT_EVALUABLE", condition);
            return ConditionResult.NOT_EVALUABLE;
        }

        String fieldName = parsed.fieldName();

        // 被意图显式声明为「识别但不提供」的字段（如总资产、持仓）→ 直接不可评估：
        // 不得用 provides-fields 的同义别名（余额）顶替，也不进入依赖该条件的购买步骤。
        if (conditionFieldProviderResolver.isDeclaredUnavailable(fieldName)) {
            log.info("[ConditionEvaluator.evaluateNumericCondition] Field '{}' is declared unavailable for condition '{}', returning NOT_EVALUABLE",
                fieldName, condition);
            return ConditionResult.NOT_EVALUABLE;
        }

        Optional<List<String>> accountLabels = conditionFieldProviderResolver.resolveAccountAmountLabels(fieldName);
        if (accountLabels.isPresent()) {
            NumericCondition cnyCondition = NumericCondition.parseCny(condition);
            if (cnyCondition == null) {
                return ConditionResult.NOT_EVALUABLE;
            }
            Double amount = FieldTargetedExtractor.extractConsistentAccountAmount(accountLabels.get(), accountResults.get());
            if (amount == null) {
                return ConditionResult.NOT_EVALUABLE;
            }
            return cnyCondition.compare(amount) ? ConditionResult.MET : ConditionResult.NOT_MET;
        }

        Double value = FieldTargetedExtractor.extract(fieldName, stepResults);

        // Field not found — try alias fields from the same provider intent
        String matchedField = fieldName;
        if (value == null) {
            List<String> aliases = conditionFieldProviderResolver.resolveAliasFields(fieldName);
            for (String alias : aliases) {
                value = FieldTargetedExtractor.extract(alias, stepResults);
                if (value != null) {
                    matchedField = alias;
                    log.info("[ConditionEvaluator.evaluateNumericCondition] Field '{}' not found, matched via alias '{}' for condition '{}'",
                        fieldName, alias, condition);
                    break;
                }
            }
        }

        if (value == null) {
            // Field and all aliases not found in results — fallback to LLM evaluation
            // Reason: Planner-generated field names are natural language (e.g., "本月理财收益")
            // that may not literally appear in L2 output, but an LLM can understand the
            // semantic correspondence (e.g., "本月理财收益" ↔ "理财收益: 86.50元" in display content).
            log.info("[ConditionEvaluator.evaluateNumericCondition] Field '{}' (and aliases) not found in step results for condition '{}', falling back to LLM evaluation",
                fieldName, condition);
            return evaluateWithLLM(condition, stepResults);
        }

        boolean result = parsed.compare(value);
        log.info("[ConditionEvaluator.evaluateNumericCondition] condition='{}', field='{}', matchedAlias='{}', extractedValue={}, threshold={}, operator={} → {}",
            condition, fieldName, matchedField.equals(fieldName) ? "(exact)" : matchedField, value, parsed.threshold(), parsed.operator(), result);
        return result ? ConditionResult.MET : ConditionResult.NOT_MET;
    }

    /**
     * Evaluate a COMPOUND condition: split on conjunctions, evaluate each sub-condition, combine.
     *
     * <p>Short-circuit evaluation with tri-state logic:
     * <ul>
     *   <li>AND (且/并且/和): stops at first NOT_MET → NOT_MET; stops at first NOT_EVALUABLE → NOT_EVALUABLE
     *       (cannot determine whole condition if any part is unevaluable)</li>
     *   <li>OR (或/或者): stops at first MET → MET; if all NOT_MET → NOT_MET;
     *       if mix of NOT_MET + NOT_EVALUABLE → NOT_EVALUABLE</li>
     * </ul>
     *
     * <p>This saves LLM calls when the result is already determined by a code-evaluated part.
     */
    private ConditionResult evaluateCompoundCondition(String condition, Map<String, Object> stepResults,
                                                      Supplier<Map<String, Object>> accountResults) {
        CompoundParts parts = ConditionClassifier.splitCompound(condition);
        List<String> subConditions = parts.subConditions();
        boolean isAnd = parts.isAnd();

        log.info("[ConditionEvaluator.evaluateCompoundCondition] condition='{}', isAnd={}, parts={}", condition, isAnd, subConditions);

        boolean sawNotEvaluable = false;
        for (String subCondition : subConditions) {
            ConditionResult subResult = evaluateCondition(subCondition, stepResults, accountResults);

            if (isAnd) {
                // AND: short-circuit on NOT_MET or NOT_EVALUABLE
                if (subResult == ConditionResult.NOT_MET) {
                    log.info("[ConditionEvaluator.evaluateCompoundCondition] AND short-circuit: sub='{}' → NOT_MET, whole condition → NOT_MET", subCondition);
                    return ConditionResult.NOT_MET;
                }
                if (subResult == ConditionResult.NOT_EVALUABLE) {
                    log.info("[ConditionEvaluator.evaluateCompoundCondition] AND short-circuit: sub='{}' → NOT_EVALUABLE, whole condition → NOT_EVALUABLE", subCondition);
                    return ConditionResult.NOT_EVALUABLE;
                }
            } else {
                // OR: short-circuit on MET
                if (subResult == ConditionResult.MET) {
                    log.info("[ConditionEvaluator.evaluateCompoundCondition] OR short-circuit: sub='{}' → MET, whole condition → MET", subCondition);
                    return ConditionResult.MET;
                }
                if (subResult == ConditionResult.NOT_EVALUABLE) {
                    sawNotEvaluable = true;
                }
            }
        }

        // AND: all MET → MET. OR: all NOT_MET (or mix of NOT_MET + NOT_EVALUABLE) → NOT_MET or NOT_EVALUABLE.
        ConditionResult result;
        if (isAnd) {
            result = ConditionResult.MET;  // AND with all MET = MET
        } else {
            // OR: no MET encountered; if any NOT_EVALUABLE → NOT_EVALUABLE, else NOT_MET
            result = sawNotEvaluable ? ConditionResult.NOT_EVALUABLE : ConditionResult.NOT_MET;
        }
        log.info("[ConditionEvaluator.evaluateCompoundCondition] Final: condition='{}', isAnd={} → {}", condition, isAnd, result);
        return result;
    }

    /**
     * Evaluate condition using lightweight LLM call.
     * Loads prompt from prompts/orch-condition-eval.st template, renders with condition + step results.
     * Only triggered for SEMANTIC conditions (numeric conditions return NOT_EVALUABLE when data missing).
     *
     * <p>Response parsing (tri-state):
     * <ul>
     *   <li>"unevaluable" → NOT_EVALUABLE (LLM cannot determine — required data missing)</li>
     *   <li>"true" (without "false") → MET</li>
     *   <li>otherwise → NOT_MET</li>
     * </ul>
     *
     * <p>Exception → NOT_EVALUABLE (was: return false). This prevents false negatives when
     * LLM call fails — caller can decide to keep step PENDING instead of skipping.
     */
    private ConditionResult evaluateWithLLM(String condition, Map<String, Object> stepResults) {
        try {
            // Build step results summary
            StringBuilder resultsText = new StringBuilder();
            for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
                String val = FieldTargetedExtractor.extractTextValue(entry.getValue());
                if (val != null && !val.isEmpty()) {
                    // Truncate long results to keep prompt small
                    if (val.length() > 300) val = val.substring(0, 300) + "...";
                    resultsText.append("- ").append(entry.getKey()).append(": ").append(val).append("\n");
                }
            }

            // Load and render template
            String template = com.mobileagent.app.i18n.PromptTemplateResolver.current("prompts/orch-condition-eval.st");
            String prompt = template
                .replace("{condition}", condition)
                .replace("{step_results}", resultsText.length() > 0 ? resultsText.toString() : "（无结果）");

            String response = conditionChatClient.prompt()
                .messages(new SystemMessage(prompt))
                .call()
                .content();

            if (response != null) {
                String trimmed = response.trim().toLowerCase();
                ConditionResult result;
                if (trimmed.matches(".*\\bunevaluable\\b.*")) {
                    result = ConditionResult.NOT_EVALUABLE;
                } else if (trimmed.matches(".*\\btrue\\b.*") && !trimmed.matches(".*\\bfalse\\b.*")) {
                    result = ConditionResult.MET;
                } else {
                    result = ConditionResult.NOT_MET;
                }
                log.info("[ConditionEvaluator.evaluateWithLLM] condition='{}', response='{}', result={}",
                    condition, trimmed, result);
                return result;
            }
        } catch (Exception e) {
            log.warn("[ConditionEvaluator.evaluateWithLLM] LLM evaluation failed for '{}': {}", condition, e.getMessage());
        }

        // LLM failed — NOT_EVALUABLE (cannot determine; caller decides whether to skip or keep PENDING)
        return ConditionResult.NOT_EVALUABLE;
    }

    // ==================== Step Results Collection ====================

    /**
     * Collect step results from state AND pending updates for condition evaluation.
     *
     * <p>Why read updates too: {@code writeStepResults()} writes STEP_RESULTS into the {@code updates} map,
     * which hasn't been merged back into {@code state} yet (framework merges after checkAndRoute returns).
     * Reading only from {@code state} would miss the just-completed step's results, causing
     * downstream condition evaluation to see empty results and incorrectly SKIP conditional steps.
     *
     * <p>Merge strategy: start with state's STEP_RESULTS, then overlay updates' STEP_RESULTS.
     * Updates take precedence — they contain the latest (just-written) results.
     */
    public Map<String, Object> collectStepResults(OverAllState state, Map<String, Object> updates) {
        Map<String, Object> stepResults = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (rawResults != null) stepResults.putAll(rawResults);

        // Overlay pending updates — these contain just-written STEP_RESULTS not yet merged into state
        Object updatedResults = updates.get(OrchestrationStateKeys.STEP_RESULTS);
        if (updatedResults instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pendingResults = (Map<String, Object>) updatedResults;
            stepResults.putAll(pendingResults);
        }

        return stepResults;
    }
}
