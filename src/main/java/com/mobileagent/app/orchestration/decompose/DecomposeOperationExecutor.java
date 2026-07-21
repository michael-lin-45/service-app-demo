package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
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
    private final Map<String, DecomposeOperationStrategy> strategyMap;

    public DecomposeOperationExecutor(SubGraphProperties subGraphProperties,
                                       StepTypeResolver stepTypeResolver,
                                       List<DecomposeOperationStrategy> strategies) {
        this.subGraphProperties = subGraphProperties;
        this.stepTypeResolver = stepTypeResolver;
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

        // 4. Pass 2: strategies with pass() == 2 (ANSWER, CONDITION, MERGE)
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

        // 5. setupInsertAutoResume — merge INSERT dependency into ConditionalAnswer
        setupInsertAutoResume(context);

        // 6. resortPendingSteps — re-sort by LLM order
        resortPendingSteps(context, ops);

        // 7. checkAtLeastOneApplied — sanity check
        checkAtLeastOneApplied(context);

        // 8. buildStateUpdate — return updateData map
        return buildStateUpdate(context, ops);
    }

    // ==================== Step creation ====================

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
        for (int i = 0; i < stepsMutable.size(); i++) {
            Object obj = stepsMutable.get(i);
            if (obj instanceof OrchestrationStep s) {
                s.setIndex(i);
            }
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
                            for (Object o : stepsMutable) {
                                if (o instanceof OrchestrationStep s
                                        && op.getIntent().equals(s.getIntent())
                                        && (s.getStatus() == StepStatus.PENDING || s.getStatus() == StepStatus.INTERRUPTED)) {
                                    stepOrderMap.put(s.getStepId(), op.getOrder());
                                    break;
                                }
                            }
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
                OrchestrationStep sa = a instanceof OrchestrationStep ? (OrchestrationStep) a : null;
                OrchestrationStep sb = b instanceof OrchestrationStep ? (OrchestrationStep) b : null;
                if (sa == null || sb == null) return 0;
                Integer orderA = stepOrderMap.get(sa.getStepId());
                Integer orderB = stepOrderMap.get(sb.getStepId());
                if (orderA != null && orderB != null) return orderA.compareTo(orderB);
                return Integer.compare(sa.getIndex(), sb.getIndex());
            });

            stepsMutable.clear();
            stepsMutable.addAll(beforeCurrent);
            stepsMutable.addAll(afterCurrent);

            for (int i = 0; i < stepsMutable.size(); i++) {
                Object obj = stepsMutable.get(i);
                if (obj instanceof OrchestrationStep s) {
                    s.setIndex(i);
                }
            }

            int firstInsertIndex = context.getFirstInsertIndex();
            if (firstInsertIndex >= 0) {
                for (int i = currentIdx + 1; i < stepsMutable.size(); i++) {
                    Object obj = stepsMutable.get(i);
                    if (obj instanceof OrchestrationStep s && context.getInsertedIntentToStepId().containsValue(s.getStepId())) {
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
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s) {
                    if (s.getStatus() == StepStatus.CANCELLED
                            || s.isCancelSignal()
                            || (s.getConditionalAnswer() != null && s.getStatus() == StepStatus.INTERRUPTED)) {
                        anyApplied = true;
                        break;
                    }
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
        for (Object o : stepsMutable) {
            if (o instanceof OrchestrationStep s && s.isCancelSignal()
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
            for (Object o : stepsMutable) {
                if (o instanceof OrchestrationStep s && s.getStatus() == StepStatus.CANCELLED) {
                    cancelledStepIds.add(s.getStepId());
                }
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
