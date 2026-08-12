package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.data.SubGraphProperties;

import com.mobileagent.app.orchestration.model.OrchestrationProperties;

import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepIdGenerator;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.model.StepThreadMapHelper;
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
 *   <li>setConditionDependencyOnInsert — set ConditionalAnswer on INTERRUPTED step</li>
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
    private final int maxClarifyCycles;

    public DecomposeOperationExecutor(SubGraphProperties subGraphProperties,
                                       StepTypeResolver stepTypeResolver,
                                       OrchestrationProperties orchestrationProperties,
                                       List<DecomposeOperationStrategy> strategies) {
        this.subGraphProperties = subGraphProperties;
        this.stepTypeResolver = stepTypeResolver;
        this.maxClarifyCycles = orchestrationProperties.getGlobal().getMaxClarifyCycles();
        // Build strategy lookup map from all Strategy beans
        this.strategyMap = strategies.stream()
            .collect(Collectors.toMap(DecomposeOperationStrategy::type, Function.identity()));
        // ★ B3 fix: CLARIFY 复用 INSERT 策略（设计文档 §8.2）— decompose LLM 输出 type=CLARIFY 时，
        //   不再被 strategyMap.get("CLARIFY") 返回 null 静默丢弃，而是走 INSERT 逻辑创建 CLARIFY_PENDING 步骤
        DecomposeOperationStrategy insertStrategy = this.strategyMap.get("INSERT");
        if (insertStrategy != null && !this.strategyMap.containsKey("CLARIFY")) {
            this.strategyMap.put("CLARIFY", insertStrategy);
            log.info("[DecomposeOperationExecutor] CLARIFY→INSERT strategy alias registered");
        }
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
        // 0. Normalize CLARIFY ops — enforce structural invariant: at most 1 CLARIFY per input
        normalizeClarifyOps(ops);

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

        // 3b. Promote INSERT AFTER → INSERT BEFORE when CONDITION depends on it.
        // If a CONDITION op has dependsOnIntent pointing to an INSERT AFTER step,
        // that INSERT must execute before the INTERRUPTED step resumes
        // (otherwise the condition can't be evaluated → deadlock).
        promoteConditionDependenciesToInsertBefore(context, ops);

        // 4. Pass 2: strategies with pass() == 2 (ANSWER, CONDITION, MERGE)
        //    MUST run before setConditionDependencyOnInsert so that ANSWER/CONDITION can set
        //    ConditionalAnswer first, then setConditionDependencyOnInsert merges the INSERT dependency.
        //    If reversed, ANSWER would overwrite the auto-resume ConditionalAnswer.
        for (DecomposeOperation op : ops) {
            String type = op.getType();
            if (type == null) continue;
            DecomposeOperationStrategy strategy = strategyMap.get(type);
            if (strategy != null && strategy.pass() == 2) {
                strategy.apply(op, context);
            }
        }

        // 6. setConditionDependencyOnInsert — merge INSERT dependency into ConditionalAnswer
        setConditionDependencyOnInsert(context);

        // 7. resortPendingSteps — re-sort by LLM order
        resortPendingSteps(context, ops);

        // 8. checkAtLeastOneApplied — sanity check
        checkAtLeastOneApplied(context);

        // 9. buildStateUpdate — return updateData map
        return buildStateUpdate(context, ops);
    }

    // ==================== CLARIFY normalization ====================

    /**
     * Normalize CLARIFY operations — enforce structural invariant: at most 1 CLARIFY per input.
     *
     * <p>Merges multiple CLARIFY ops into one (concatenated content with "；", lowest order).
     * This is a code-level safety net; the prompt already instructs the LLM to merge,
     * but LLM compliance is not guaranteed.
     *
     * <p>Operates on structured data (type field), not string pattern matching.
     * Deterministic, zero false positives.
     *
     * <p>NOTE: INSERT→CLARIFY conversion is intentionally NOT implemented here.
     * If the LLM misclassifies a CLARIFY-eligible segment as INSERT(query), the L2-level
     * CLARIFY (within step execution, when parameters are missing) is the correct safety net.
     * String-pattern heuristics violate "parse, don't validate" and introduce false positives.
     */
    private void normalizeClarifyOps(List<DecomposeOperation> ops) {
        List<DecomposeOperation> clarifyOps = new ArrayList<>();
        for (DecomposeOperation op : ops) {
            if ("CLARIFY".equals(op.getType())) {
                clarifyOps.add(op);
            }
        }

        if (clarifyOps.size() <= 1) return; // nothing to merge

        // Build merged CLARIFY op
        String mergedContent = clarifyOps.stream()
            .map(DecomposeOperation::getContent)
            .filter(c -> c != null && !c.isEmpty())
            .collect(Collectors.joining("；"));

        int minOrder = clarifyOps.stream()
            .mapToInt(DecomposeOperation::getOrder)
            .filter(o -> o > 0)
            .min()
            .orElse(clarifyOps.get(0).getOrder());

        // Remove all original CLARIFY ops
        ops.removeAll(clarifyOps);

        // Add single merged CLARIFY op
        DecomposeOperation merged = new DecomposeOperation();
        merged.setType("CLARIFY");
        merged.setIntent(null); // defaults to CLARIFY_PENDING in createInsertedSteps
        merged.setContent(mergedContent);
        merged.setOrder(minOrder);
        ops.add(merged);

        log.info("[DecomposeOperationExecutor] Normalized {} CLARIFY ops → 1 merged: content='{}'",
            clarifyOps.size(), mergedContent);
    }

    // ==================== Step creation ====================

    /**
     * Batch-create steps from context.getInsertOps().
     */
    private void createInsertedSteps(DecomposeContext context) {
        List<Object> stepsMutable = context.getStepsMutable();
        List<DecomposeOperation> insertOps = context.getInsertOps();

        // ★ B2 fix: CLARIFY 循环防护 — 检查已有 CLARIFY 步骤数，达上限时不再创建新 CLARIFY 步骤（设计文档 §16.6）
        long existingClarifyCount = StepFinder.stream(stepsMutable)
            .filter(s -> "CLARIFY".equals(s.getDomain()) || "CLARIFY_PENDING".equals(s.getIntent()))
            .count();
        if (existingClarifyCount >= maxClarifyCycles) {
            log.warn("[DecomposeOperationExecutor] CLARIFY cycle limit reached ({}/{}), skipping CLARIFY insertions",
                existingClarifyCount, maxClarifyCycles);
            insertOps = insertOps.stream()
                .filter(op -> !"CLARIFY".equals(op.getType()) && !"CLARIFY_PENDING".equals(op.getIntent()))
                .toList();
        }

        // Sort insertOps by order
        insertOps.sort(Comparator.comparingInt(o -> o.getOrder() != 0 ? o.getOrder() : Integer.MAX_VALUE));

        int insertPos = context.getCurrentIdx() + 1; // after INTERRUPTED step
        int firstInsertIndex = -1;
        for (DecomposeOperation op : insertOps) {
            // CLARIFY 操作的 intent 为 null（LLM 输出 type=CLARIFY 时不设 intent），
            // 但创建步骤需要 intent → 强制设为 CLARIFY_PENDING
            String intentName = op.getIntent();
            if ("CLARIFY".equals(op.getType()) && (intentName == null || intentName.isEmpty())) {
                intentName = "CLARIFY_PENDING";
                log.debug("[DecomposeOperationExecutor] CLARIFY op has null intent, defaulting to CLARIFY_PENDING");
            }
            OrchestrationStep newStep = createStepFromIntent(intentName, op.getContent(), context.getInterruptedStep());
            if (newStep == null) {
                log.warn("[DecomposeOperationExecutor] Cannot create step for intent={}", op.getIntent());
                continue;
            }
            stepsMutable.add(insertPos, newStep);
            // Propagate insertBefore from DecomposeOperation to step
            newStep.setInsertBefore(op.isInsertBefore());
            // firstInsertIndex tracks the first INSERT BEFORE step (for routing + interruptedFloor exemption)
            if (firstInsertIndex < 0 && op.isInsertBefore()) firstInsertIndex = insertPos;
            context.getInsertedIntentToStepId().put(intentName, newStep.getStepId());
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

        // Re-index all steps
        List<OrchestrationStep> indexed = StepFinder.stream(stepsMutable).toList();
        for (int i = 0; i < indexed.size(); i++) {
            indexed.get(i).setIndex(i);
        }
    }

    /**
     * Promote INSERT AFTER steps to INSERT BEFORE when a CONDITION operation depends on them.
     *
     * <p>If a CONDITION op has {@code dependsOnIntent} pointing to an INSERT AFTER step,
     * that INSERT must execute before the INTERRUPTED step resumes — otherwise the condition
     * can't be evaluated (the depended-on step's result isn't available) → deadlock.
     *
     * <p>After promotion, recalculate {@code firstInsertIndex} if the promoted step
     * now has a lower index than the current firstInsertIndex.
     */
    private void promoteConditionDependenciesToInsertBefore(DecomposeContext context, List<DecomposeOperation> ops) {
        for (DecomposeOperation op : ops) {
            if (!"CONDITION".equals(op.getType())) continue;
            String depIntent = op.getDependsOnIntent();
            if (depIntent == null || depIntent.isEmpty()) continue;

            // Handle comma-separated dependsOnIntent (e.g., "BILL_QUERY,WEALTH_FILTER")
            for (String singleIntent : depIntent.split(",")) {
                String trimmed = singleIntent.trim();
                if (trimmed.isEmpty()) continue;
                String depStepId = context.getInsertedIntentToStepId().get(trimmed);
                if (depStepId == null) continue;

                // Find the step and promote if it's INSERT AFTER
                for (OrchestrationStep step : StepFinder.stream(context.getStepsMutable()).toList()) {
                    if (step.getStepId().equals(depStepId) && !step.isInsertBefore()) {
                        step.setInsertBefore(true);
                        log.info("[DecomposeOperationExecutor] Promoted INSERT AFTER → INSERT BEFORE for CONDITION dependency: stepId={}, intent={}, dependsOnIntent={}",
                            step.getStepId(), step.getIntent(), trimmed);

                        // Recalculate firstInsertIndex if promoted step has lower index
                        int currentFirst = context.getFirstInsertIndex();
                        if (currentFirst < 0 || step.getIndex() < currentFirst) {
                            context.setFirstInsertIndex(step.getIndex());
                        }
                    }
                }
            }
        }
    }

    /**
     * Merge INSERT step dependency into existing ConditionalAnswer (from CONDITION operation).
     *
     * <p>When the user provides a CONDITION operation (e.g., "如果有余额就买1000元"),
     * the CONDITION strategy sets a ConditionalAnswer with real condition/answerIfMet.
     * This method adds the INSERT step's stepId as a dependency so the ConditionalAnswer
     * only triggers after the INSERT step completes.
     *
     * <p><b>DO NOT create new ConditionalAnswer here.</b> When the user inserts a new intent
     * without answering the pending question (e.g., "还是先帮我解读一下"), the INTERRUPTED
     * step must NOT auto-resume after the INSERT completes — the user hasn't answered the
     * question. Instead, the orchestration should return to WAITING_USER and re-ask the
     * pending question (handled by popTopInterrupted in StepRouter).
     *
     * <p>Previously this method created a ConditionalAnswer with
     * {@code answerIfMet=interruptedStep.getRewrittenInput()} when no existing ConditionalAnswer
     * was present. This caused the L2 to receive the original plan input (e.g., "买些华夏现金宝货币基金")
     * as a "fake answer" to the pending question (e.g., "购买多少金额？"), leading the LLM
     * to skip the question and advance to the next step incorrectly.
     */
    private void setConditionDependencyOnInsert(DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        if (interruptedStep == null || context.getInsertOps().isEmpty()) return;

        ConditionalAnswer existing = interruptedStep.getConditionalAnswer();
        if (existing == null) {
            // No ConditionalAnswer from CONDITION operation — do NOT create auto-resume.
            // After INSERT step completes, popTopInterrupted will find this INTERRUPTED step
            // and set WAITING_USER to re-ask the pending question.
            log.info("[DecomposeOperationExecutor] No ConditionalAnswer on INTERRUPTED step (stepId={}), " +
                "INSERT steps will execute then WAITING_USER will re-ask the pending question",
                interruptedStep.getStepId());
            return;
        }

        // dependsOnStepId is set once by ConditionOperation/applyDelayedAnswer (write-once principle).
        // Only set fallback when null — never append to an already-set dependency.
        // Appending creates deadlocks: adds steps whose results are irrelevant to condition evaluation,
        // and those steps may be deferred by interruptedFloor (circular wait).
        String existingDeps = existing.getDependsOnStepId();
        if (existingDeps == null || existingDeps.isEmpty()) {
            // Fallback: use FIRST INSERT step (not last — under interruptedFloor,
            // only the first INSERT can execute before the INTERRUPTED step resumes).
            // Use firstInsertIndex (not findFirst on the map) to avoid duplicate-intent overwrite bug.
            String firstInsertId = StepFinder.findAtIndex(context.getStepsMutable(), context.getFirstInsertIndex())
                .map(OrchestrationStep::getStepId).orElse(null);
            if (firstInsertId != null && !firstInsertId.isEmpty()) {
                existing.setDependsOnStepId(firstInsertId);
            }
            log.info("[DecomposeOperationExecutor] Set null dependsOnStepId to FIRST INSERT: stepId={}, dependsOnStepId={}",
                interruptedStep.getStepId(), existing.getDependsOnStepId());
        } else {
            // dependsOnStepId already set by ConditionOperation/applyDelayedAnswer — do NOT modify.
            log.info("[DecomposeOperationExecutor] dependsOnStepId already set (write-once): stepId={}, dependsOnStepId={}",
                interruptedStep.getStepId(), existingDeps);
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
                    case "CLARIFY":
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
                // Primary sort: insertBefore desc (true before false — 打岔 before 顺便)
                int beforeCmp = Boolean.compare(sb.isInsertBefore(), sa.isInsertBefore());
                if (beforeCmp != 0) return beforeCmp;
                // Secondary sort: order asc (LLM's explicit ordering)
                Integer orderA = stepOrderMap.get(sa.getStepId());
                Integer orderB = stepOrderMap.get(sb.getStepId());
                if (orderA != null && orderB != null) return orderA.compareTo(orderB);
                // Tertiary sort: index asc (position-based)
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
                    if (opt.isPresent() && opt.get().isInsertBefore()
                            && context.getInsertedIntentToStepId().containsValue(opt.get().getStepId())) {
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
            // Also check for INSERT AFTER steps (insertBefore=false) which firstInsertIndex doesn't track
            anyApplied = !context.getInsertedIntentToStepId().isEmpty();
        }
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
            // Route to firstInsertIndex (the first INSERT BEFORE step) — not currentIdx+1,
            // because resortPendingSteps may have reordered steps after insertion.
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, context.getFirstInsertIndex());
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
        Set<String> cancelledStepIds = new LinkedHashSet<>();
        for (OrchestrationStep s : StepFinder.filterByStatus(stepsMutable, StepStatus.CANCELLED)) {
            cancelledStepIds.add(s.getStepId());
        }
        if (StepThreadMapHelper.removeAll(updateData, context.getExistingStepThreadMap(), cancelledStepIds)) {
            log.info("[DecomposeOperationExecutor] Cleaned {} cancelled stepIds from L2_STEP_THREAD_MAP",
                cancelledStepIds.size());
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
        step.setStepId(StepIdGenerator.nextInsertedStepId());
        step.setDomain(intentConfig.getDomain());
        step.setIntent(intentConfig.getName());
        step.setDescription(intentConfig.getDescription());
        step.setRewrittenInput(content);
        step.setStatus(StepStatus.PENDING);
        step.setStepType(stepTypeResolver.resolve(intentConfig.getName()));
        return step;
    }
}
