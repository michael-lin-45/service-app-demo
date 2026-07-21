package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.condition.ConditionFieldProviderResolver;
import com.mobileagent.app.orchestration.condition.NumericCondition;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Orchestrates the 2-Pass execution of decompose operations.
 *
 * <p>All operation types (CANCEL_ALL, CANCEL, INSERT, ANSWER, CONDITION, MERGE)
 * implement {@link DecomposeOperationStrategy} and are resolved via strategy map lookup.
 * No inline operation handling — every operation type has its own Strategy class.
 *
 * <p>Execution flow:
 * <ol>
 *   <li>Sort ops by order</li>
 *   <li>Pass 1: CANCEL_ALL, CANCEL, INSERT (via strategies)</li>
 *   <li>createInsertedSteps — batch-create steps from context.getInsertOps()</li>
 *   <li>setupInsertAutoResume — set ConditionalAnswer on INTERRUPTED step</li>
 *   <li>Pass 2: ANSWER, CONDITION, MERGE (via strategies)</li>
 *   <li>resortPendingSteps — re-sort by LLM order</li>
 *   <li>checkAtLeastOneApplied — sanity check</li>
 *   <li>buildStateUpdate — return updateData map</li>
 * </ol>
 */
@Slf4j
@Component
public class DecomposeOperationExecutor {

    private final SubGraphProperties subGraphProperties;
    private final StepTypeResolver stepTypeResolver;
    private final ConditionFieldProviderResolver conditionFieldProviderResolver;
    private final Map<String, DecomposeOperationStrategy> strategyMap;

    public DecomposeOperationExecutor(SubGraphProperties subGraphProperties,
                                       StepTypeResolver stepTypeResolver,
                                       ConditionFieldProviderResolver conditionFieldProviderResolver,
                                       List<DecomposeOperationStrategy> strategies) {
        this.subGraphProperties = subGraphProperties;
        this.stepTypeResolver = stepTypeResolver;
        this.conditionFieldProviderResolver = conditionFieldProviderResolver;
        // Build strategy lookup map from all Strategy beans
        this.strategyMap = strategies.stream()
            .collect(Collectors.toMap(DecomposeOperationStrategy::type, Function.identity()));
        log.info("[DecomposeOperationExecutor] Loaded {} strategies: {}",
            strategyMap.size(), strategyMap.keySet());
    }

    /**
     * Execute the 2-Pass strategy on the given operations.
     *
     * @param context the decompose context (holds mutable state)
     * @param ops     the operations to apply (will be sorted by order)
     * @return the updateData map for orchestrationGraph.updateState()
     */
    public Map<String, Object> execute(DecomposeContext context, List<DecomposeOperation> ops) {
        // 1. Sort operations by order
        ops.sort(Comparator.comparingInt(o -> o.getOrder() != 0 ? o.getOrder() : Integer.MAX_VALUE));

        // 2. Pass 1: strategies with pass() == 1 (CANCEL_ALL, CANCEL, INSERT)
        for (DecomposeOperation op : ops) {
            String type = op.getType();
            if (type == null) continue;
            DecomposeOperationStrategy strategy = strategyMap.get(type);
            if (strategy != null && strategy.pass() == 1) {
                strategy.apply(op, context);
            }
        }

        // 3. createInsertedSteps — batch-create steps from context.getInsertOps()
        createInsertedSteps(context);

        // 5. Pass 2: strategies with pass() == 2 (ANSWER, CONDITION, MERGE)
        //    MUST run before setupInsertAutoResume so that ANSWER/CONDITION can set
        //    ConditionalAnswer first, then setupInsertAutoResume merges the INSERT dependency.
        //    If reversed, ANSWER would overwrite the auto-resume ConditionalAnswer.
        for (DecomposeOperation op : ops) {
            String type = op.getType();
            if (type == null) continue;
            DecomposeOperationStrategy strategy = strategyMap.get(type);
            if (strategy != null && strategy.pass() == 2) {
                strategy.apply(op, context);
            }
        }

        // 6. setupInsertAutoResume — merge INSERT dependency into ConditionalAnswer
        setupInsertAutoResume(context);

        // 7. resortPendingSteps — re-sort by LLM order
        resortPendingSteps(context, ops);

        // 8. checkAtLeastOneApplied — sanity check
        checkAtLeastOneApplied(context);

        // 9. buildStateUpdate — return updateData map
        return buildStateUpdate(context, ops);
    }

    // ==================== Step creation ====================

    /**
     * Auto-add prerequisite query steps for condition fields not provided by any existing step.
     *
     * <p>For each condition found on PENDING/INTERRUPTED steps or in insertOps:
     * <ol>
     *   <li>Parse the condition via {@link NumericCondition#parse(String)} to extract fieldName</li>
     *   <li>If parse fails (null), skip — will be handled by SEMANTIC evaluation later</li>
     *   <li>Resolve provider intent via {@link ConditionFieldProviderResolver#resolveProviderIntent(String)}</li>
     *   <li>If no provider found, skip — field may come from a step we don't have mapping for</li>
     *   <li>Check if any step in stepsMutable already has that provider intent (any status except CANCELLED)</li>
     *   <li>If already exists, skip — do NOT create duplicate steps</li>
     *   <li>If not found → create a new step via {@link #createStepFromIntent}, set PENDING,
     *       insert at currentIdx+1 (after INTERRUPTED step), record in insertedIntentToStepId</li>
     * </ol>
     *
     * <p>After adding, re-indexes all steps (same pattern as createInsertedSteps).
     */
    private void addPrerequisiteStepsForConditions(DecomposeContext context) {
        List<Object> stepsMutable = context.getStepsMutable();
        int currentIdx = context.getCurrentIdx();

        // 1. Collect all condition strings from existing steps (PENDING/INTERRUPTED) AND from insertOps
        List<String> conditions = new ArrayList<>();
        for (OrchestrationStep s : StepFinder.stream(stepsMutable).toList()) {
            if (s.getStatus() == StepStatus.PENDING || s.getStatus() == StepStatus.INTERRUPTED) {
                if (s.getCondition() != null && !s.getCondition().isEmpty()) {
                    conditions.add(s.getCondition());
                }
            }
        }
        for (DecomposeOperation op : context.getInsertOps()) {
            if (op.getCondition() != null && !op.getCondition().isEmpty()) {
                conditions.add(op.getCondition());
            }
        }
        if (conditions.isEmpty()) return;

        // 2. For each condition, try to resolve a provider intent and add a prerequisite step if missing
        int insertPos = currentIdx + 1; // after INTERRUPTED step
        boolean addedAny = false;
        for (String condition : conditions) {
            NumericCondition parsed = NumericCondition.parse(condition);
            if (parsed == null) continue; // SEMANTIC condition — handled later by LLM

            String fieldName = parsed.fieldName();
            var providerOpt = conditionFieldProviderResolver.resolveProviderIntent(fieldName);
            if (providerOpt.isEmpty()) continue; // no mapping for this field

            String providerIntent = providerOpt.get();

            // Check if any step in stepsMutable already has that provider intent (any status except CANCELLED)
            boolean alreadyExists = StepFinder.stream(stepsMutable)
                .anyMatch(s -> providerIntent.equals(s.getIntent())
                    && s.getStatus() != StepStatus.CANCELLED);
            if (alreadyExists) continue;

            // Also check if we've already inserted a prerequisite for this intent in this pass
            if (context.getInsertedIntentToStepId().containsKey(providerIntent)) continue;

            // Create a new prerequisite step
            OrchestrationStep newStep = createStepFromIntent(providerIntent, "查询" + fieldName, context.getInterruptedStep());
            if (newStep == null) {
                log.warn("[DecomposeOperationExecutor] Cannot create prerequisite step for intent={}, field={}",
                    providerIntent, fieldName);
                continue;
            }
            newStep.setStatus(StepStatus.PENDING);
            stepsMutable.add(insertPos, newStep);
            context.getInsertedIntentToStepId().put(providerIntent, newStep.getStepId());
            insertPos++;
            addedAny = true;
            log.info("[DecomposeOperationExecutor] Auto-added prerequisite step: stepId={}, intent={}, field={}, condition='{}'",
                newStep.getStepId(), providerIntent, fieldName, condition);

            // Wire the new prerequisite step as a dependency of the conditional step(s)
            String newStepId = newStep.getStepId();
            for (OrchestrationStep s : StepFinder.stream(stepsMutable).toList()) {
                if (s.getStepId().equals(newStepId)) continue; // skip self
                if (condition.equals(s.getCondition())) {
                    String existingDeps = s.getDependsOnStepIds();
                    if (existingDeps == null || existingDeps.isEmpty()) {
                        s.setDependsOnStepIds(newStepId);
                    } else if (!existingDeps.contains(newStepId)) {
                        s.setDependsOnStepIds(existingDeps + "," + newStepId);
                    }
                    log.info("[DecomposeOperationExecutor] Wired dependency: conditional stepId={} now dependsOn={}",
                        s.getStepId(), s.getDependsOnStepIds());
                }
            }
        }

        // 3. Re-index all steps if any were added (same pattern as createInsertedSteps)
        if (addedAny) {
            List<OrchestrationStep> indexed = StepFinder.stream(stepsMutable).toList();
            for (int i = 0; i < indexed.size(); i++) {
                indexed.get(i).setIndex(i);
            }
        }
    }

    /**
     * Batch-create steps from context.getInsertOps().
     */
    private void createInsertedSteps(DecomposeContext context) {
        List<Object> stepsMutable = context.getStepsMutable();
        List<DecomposeOperation> insertOps = context.getInsertOps();

        // Sort insertOps by order
        insertOps.sort(Comparator.comparingInt(o -> o.getOrder() != 0 ? o.getOrder() : Integer.MAX_VALUE));

        int insertPos = context.getCurrentIdx() + 1; // after INTERRUPTED step
        int firstInsertIndex = -1;
        String lastInsertedStepIdForAutoResume = null;
        for (DecomposeOperation op : insertOps) {
            OrchestrationStep newStep = createStepFromIntent(op.getIntent(), op.getContent(), context.getInterruptedStep());
            if (newStep == null) {
                log.warn("[DecomposeOperationExecutor] Cannot create step for intent={}", op.getIntent());
                continue;
            }
            stepsMutable.add(insertPos, newStep);
            if (firstInsertIndex < 0) firstInsertIndex = insertPos;
            context.getInsertedIntentToStepId().put(op.getIntent(), newStep.getStepId());
            lastInsertedStepIdForAutoResume = newStep.getStepId();
            insertPos++;

            // Transfer condition and dependsOnStepIds from DecomposeOperation to the new step.
            if (op.getCondition() != null && !op.getCondition().isEmpty()) {
                newStep.setCondition(op.getCondition());
                String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                if (depStepId != null) {
                    newStep.setDependsOnStepIds(depStepId);
                }
                log.info("[DecomposeOperationExecutor] INSERT step condition: stepId={}, condition={}, dependsOnStepIds={}",
                    newStep.getStepId(), newStep.getCondition(), depStepId);
            }

            log.info("[DecomposeOperationExecutor] INSERT step: stepId={}, intent={}, content={}",
                newStep.getStepId(), newStep.getIntent(), newStep.getRewrittenInput());
        }

        context.setFirstInsertIndex(firstInsertIndex);
        context.setLastInsertedStepIdForAutoResume(lastInsertedStepIdForAutoResume);

        // Re-index all steps
        List<OrchestrationStep> indexed = StepFinder.stream(stepsMutable).toList();
        for (int i = 0; i < indexed.size(); i++) {
            indexed.get(i).setIndex(i);
        }
    }

    /**
     * Set unconditional ConditionalAnswer on INTERRUPTED step for INSERT auto-resume.
     */
    private void setupInsertAutoResume(DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        if (interruptedStep != null && !context.getInsertOps().isEmpty() && !context.isHasImmediateAnswer()) {
            ConditionalAnswer existing = interruptedStep.getConditionalAnswer();
            String lastInsertId = context.getLastInsertedStepIdForAutoResume();
            if (existing == null) {
                ConditionalAnswer autoResume = new ConditionalAnswer();
                autoResume.setCondition(null);
                autoResume.setAnswerIfMet(interruptedStep.getRewrittenInput());
                autoResume.setCancelIfNotMet(false);
                autoResume.setDependsOnStepId(lastInsertId);
                interruptedStep.setConditionalAnswer(autoResume);
                log.info("[DecomposeOperationExecutor] Auto-resume ConditionalAnswer set on INTERRUPTED step: stepId={}, dependsOnStepId={}",
                    interruptedStep.getStepId(), lastInsertId);
            } else {
                if (lastInsertId != null && !lastInsertId.isEmpty()) {
                    String existingDeps = existing.getDependsOnStepId();
                    if (existingDeps == null || existingDeps.isEmpty()) {
                        existing.setDependsOnStepId(lastInsertId);
                    } else if (!existingDeps.contains(lastInsertId)) {
                        existing.setDependsOnStepId(existingDeps + "," + lastInsertId);
                    }
                }
                log.info("[DecomposeOperationExecutor] Merged auto-resume dependency into existing ConditionalAnswer: stepId={}, dependsOnStepId={}",
                    interruptedStep.getStepId(), existing.getDependsOnStepId());
            }
        }
    }

    // ==================== Post-Pass-2: resort & check ====================

    /**
     * Re-sort PENDING steps after INTERRUPTED step based on LLM's order field.
     */
    private void resortPendingSteps(DecomposeContext context, List<DecomposeOperation> ops) {
        List<Object> stepsMutable = context.getStepsMutable();
        int currentIdx = context.getCurrentIdx();

        Map<String, Integer> stepOrderMap = new LinkedHashMap<>();
        for (DecomposeOperation op : ops) {
            if (op.getOrder() > 0 && op.getType() != null) {
                switch (op.getType()) {
                    case "INSERT":
                        String insertStepId = context.getInsertedIntentToStepId().get(op.getIntent());
                        if (insertStepId != null) {
                            stepOrderMap.put(insertStepId, op.getOrder());
                        }
                        break;
                    case "MERGE":
                        if (op.getIntent() != null) {
                            StepFinder.stream(stepsMutable)
                                .filter(s -> op.getIntent().equals(s.getIntent())
                                    && (s.getStatus() == StepStatus.PENDING || s.getStatus() == StepStatus.INTERRUPTED))
                                .findFirst()
                                .ifPresent(s -> stepOrderMap.put(s.getStepId(), op.getOrder()));
                        }
                        break;
                    default:
                        break;
                }
            }
        }

        if (!stepOrderMap.isEmpty() && currentIdx < stepsMutable.size() - 1) {
            List<Object> beforeCurrent = new ArrayList<>(stepsMutable.subList(0, currentIdx + 1));
            List<Object> afterCurrent = new ArrayList<>(stepsMutable.subList(currentIdx + 1, stepsMutable.size()));

            afterCurrent.sort((a, b) -> {
                OrchestrationStep sa = StepFinder.cast(a);
                OrchestrationStep sb = StepFinder.cast(b);
                if (sa == null || sb == null) return 0;
                Integer orderA = stepOrderMap.get(sa.getStepId());
                Integer orderB = stepOrderMap.get(sb.getStepId());
                if (orderA != null && orderB != null) return orderA.compareTo(orderB);
                return Integer.compare(sa.getIndex(), sb.getIndex());
            });

            stepsMutable.clear();
            stepsMutable.addAll(beforeCurrent);
            stepsMutable.addAll(afterCurrent);

            List<OrchestrationStep> reindexed = StepFinder.stream(stepsMutable).toList();
            for (int i = 0; i < reindexed.size(); i++) {
                reindexed.get(i).setIndex(i);
            }

            int firstInsertIndex = context.getFirstInsertIndex();
            if (firstInsertIndex >= 0) {
                for (int i = currentIdx + 1; i < stepsMutable.size(); i++) {
                    Optional<OrchestrationStep> opt = StepFinder.findAtIndex(stepsMutable, i);
                    if (opt.isPresent() && context.getInsertedIntentToStepId().containsValue(opt.get().getStepId())) {
                        firstInsertIndex = i;
                        break;
                    }
                }
                context.setFirstInsertIndex(firstInsertIndex);
            }

            log.info("[DecomposeOperationExecutor] Re-sorted steps by user order: stepOrderMap={}", stepOrderMap);
        }
    }

    /**
     * Sanity check: did any operation actually take effect?
     */
    private void checkAtLeastOneApplied(DecomposeContext context) {
        boolean anyApplied = context.isHasImmediateAnswer() || context.getFirstInsertIndex() >= 0;
        if (!anyApplied) {
            for (OrchestrationStep s : StepFinder.stream(context.getStepsMutable()).toList()) {
                if (s.getStatus() == StepStatus.CANCELLED
                        || s.isCancelSignal()
                        || (s.getConditionalAnswer() != null && s.getStatus() == StepStatus.INTERRUPTED)) {
                    anyApplied = true;
                    break;
                }
            }
        }
        if (!anyApplied) {
            throw new IllegalStateException(
                "No decompose operations could be applied (all intents unknown or no matching steps)");
        }
    }

    // ==================== State update builder ====================

    /**
     * Build the updateData map with 4-priority logic:
     * <ol>
     *   <li>hasImmediateAnswer → resume INTERRUPTED step with answer</li>
     *   <li>firstInsertIndex>=0 → execute first INSERT step</li>
     *   <li>firstCancelSignalIndex>=0 → route to cancel step</li>
     *   <li>else (MERGE-only, pure CANCEL PENDING) → clear WAITING_QUESTION</li>
     * </ol>
     */
    private Map<String, Object> buildStateUpdate(DecomposeContext context, List<DecomposeOperation> ops) {
        List<Object> stepsMutable = context.getStepsMutable();
        int currentIdx = context.getCurrentIdx();

        Map<String, Object> updateData = new LinkedHashMap<>();
        updateData.put(OrchestrationStateKeys.STEPS, stepsMutable);

        // Find first cancelSignal step index (for routing when no ANSWER/INSERT)
        int firstCancelSignalIndex = -1;
        String firstCancelSignalStepId = null;
        for (OrchestrationStep s : StepFinder.stream(stepsMutable).toList()) {
            if (s.isCancelSignal()
                    && s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED) {
                firstCancelSignalIndex = s.getIndex();
                firstCancelSignalStepId = s.getStepId();
                break;
            }
        }

        if (context.isHasImmediateAnswer()) {
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getAnswerContent());
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, currentIdx);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put("messages", List.of(new UserMessage(context.getAnswerContent())));
        } else if (context.getFirstInsertIndex() >= 0) {
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, context.getCurrentIdx() + 1);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
        } else if (firstCancelSignalIndex >= 0) {
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, firstCancelSignalIndex);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
            log.info("[DecomposeOperationExecutor] Routing to cancelSignal step: index={}, stepId={}",
                firstCancelSignalIndex, firstCancelSignalStepId);
        } else {
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
        }

        // Clean up: remove threadId entries for truly CANCELLED steps
        Map<String, String> stepThreadMap = context.getExistingStepThreadMap();
        if (stepThreadMap != null) {
            Set<String> cancelledStepIds = new LinkedHashSet<>();
            for (OrchestrationStep s : StepFinder.filterByStatus(stepsMutable, StepStatus.CANCELLED)) {
                cancelledStepIds.add(s.getStepId());
            }
            if (!cancelledStepIds.isEmpty()) {
                Map<String, String> mutableMap = new LinkedHashMap<>(stepThreadMap);
                mutableMap.keySet().removeAll(cancelledStepIds);
                updateData.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, mutableMap);
                log.info("[DecomposeOperationExecutor] Cleaned {} cancelled stepIds from L2_STEP_THREAD_MAP",
                    cancelledStepIds.size());
            }
        }

        return updateData;
    }

    // ==================== Helper: createStepFromIntent ====================

    private OrchestrationStep createStepFromIntent(String intentName, String content,
                                                      OrchestrationStep interruptedStep) {
        if (intentName == null || intentName.isEmpty()) return null;

        SubGraphProperties.SubGraphConfigProps intentConfig = null;
        for (SubGraphProperties.SubGraphConfigProps intent : subGraphProperties.getIntents()) {
            if (intentName.equals(intent.getName())) {
                intentConfig = intent;
                break;
            }
        }
        if (intentConfig == null) {
            log.warn("[DecomposeOperationExecutor] Intent not found in routing.intents: {}", intentName);
            return null;
        }

        OrchestrationStep step = new OrchestrationStep();
        step.setStepId("s-ins-" + Integer.toHexString((int)(System.nanoTime() & 0xFFFFFF)));
        step.setDomain(intentConfig.getDomain());
        step.setIntent(intentConfig.getName());
        step.setDescription(intentConfig.getDescription());
        step.setRewrittenInput(content);
        step.setStatus(StepStatus.PENDING);
        step.setStepType(stepTypeResolver.resolve(intentConfig.getName()));
        return step;
    }
}
