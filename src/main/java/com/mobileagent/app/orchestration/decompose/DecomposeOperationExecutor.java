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

/**
 * Orchestrates the 2-Pass execution of decompose operations.
 *
 * <p>This is the main class that coordinates the strategy pattern:
 * <ol>
 *   <li>Sort ops by order</li>
 *   <li>Pass 1: CANCEL_ALL, CANCEL (handled directly), INSERT (via InsertOperation strategy)</li>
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
    private final InsertOperation insertStrategy;
    private final AnswerOperation answerStrategy;
    private final ConditionOperation conditionStrategy;
    private final MergeOperation mergeStrategy;

    public DecomposeOperationExecutor(SubGraphProperties subGraphProperties,
                                       StepTypeResolver stepTypeResolver,
                                       InsertOperation insertStrategy,
                                       AnswerOperation answerStrategy,
                                       ConditionOperation conditionStrategy,
                                       MergeOperation mergeStrategy) {
        this.subGraphProperties = subGraphProperties;
        this.stepTypeResolver = stepTypeResolver;
        this.insertStrategy = insertStrategy;
        this.answerStrategy = answerStrategy;
        this.conditionStrategy = conditionStrategy;
        this.mergeStrategy = mergeStrategy;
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

        // 2. Pass 1: CANCEL_ALL, CANCEL (direct), INSERT (strategy)
        for (DecomposeOperation op : ops) {
            String type = op.getType();
            if (type == null) continue;

            switch (type) {
                case "CANCEL_ALL":
                    applyCancelAll(context);
                    break;
                case "CANCEL":
                    applyCancel(op, context);
                    break;
                case "INSERT":
                    insertStrategy.apply(op, context);
                    break;
                default:
                    break;
            }
        }

        // 3. createInsertedSteps — batch-create steps from context.getInsertOps()
        createInsertedSteps(context);

        // 4. Pass 2: ANSWER, CONDITION, MERGE (strategies)
        //    MUST run before setupInsertAutoResume so that ANSWER/CONDITION can set
        //    ConditionalAnswer first, then setupInsertAutoResume merges the INSERT dependency.
        //    If reversed, ANSWER would overwrite the auto-resume ConditionalAnswer.
        for (DecomposeOperation op : ops) {
            String type = op.getType();
            if (type == null) continue;

            switch (type) {
                case "ANSWER":
                    answerStrategy.apply(op, context);
                    break;
                case "CONDITION":
                    conditionStrategy.apply(op, context);
                    break;
                case "MERGE":
                    mergeStrategy.apply(op, context);
                    break;
                default:
                    // CANCEL_ALL/CANCEL already handled in Pass 1, INSERT may have been converted to ANSWER/MERGE
                    break;
            }
        }

        // 5. setupInsertAutoResume — merge INSERT dependency into ConditionalAnswer
        //    After Pass 2, INTERRUPTED step may already have ConditionalAnswer (from ANSWER/CONDITION order>1).
        //    Merge lastInsertedStepIdForAutoResume into its dependsOnStepId to ensure all INSERTs
        //    complete before the INTERRUPTED step auto-resumes (prevents execution order violations).
        setupInsertAutoResume(context);

        // 6. resortPendingSteps — re-sort by LLM order
        resortPendingSteps(context, ops);

        // 7. checkAtLeastOneApplied — sanity check
        checkAtLeastOneApplied(context);

        // 8. buildStateUpdate — return updateData map
        return buildStateUpdate(context, ops);
    }

    // ==================== Pass 1: CANCEL handlers ====================

    /**
     * Cancel all non-COMPLETED/SKIPPED steps.
     * Has l2ThreadId in existingStepThreadMap → cancelSignal=true, keep status.
     * No l2ThreadId → CANCELLED.
     *
     * <p>From OrchestrationAgent lines 392-416.
     */
    private void applyCancelAll(DecomposeContext context) {
        for (Object o : context.getStepsMutable()) {
            if (o instanceof OrchestrationStep s) {
                if (s.getStatus() != StepStatus.COMPLETED && s.getStatus() != StepStatus.SKIPPED) {
                    String threadId = context.getExistingStepThreadMap().get(s.getStepId());
                    if (threadId != null && !threadId.isEmpty()) {
                        // L2 subgraph active — set cancelSignal so L2GraphTool cancels it cleanly
                        s.setCancelSignal(true);
                        s.setRewrittenInput("用户取消该操作");
                        s.setL2ThreadId(threadId);
                        // Keep status as-is (INTERRUPTED/PENDING) so L2GraphTool can pick it up
                        log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL_ALL cancelSignal: stepId={} intent={} l2ThreadId={}",
                            s.getStepId(), s.getIntent(), threadId);
                    } else {
                        // No L2 subgraph — mark CANCELLED directly, will be skipped
                        s.setStatus(StepStatus.CANCELLED);
                        s.setCancelReason("用户主动取消");
                        log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL_ALL cancelled: stepId={} intent={}",
                            s.getStepId(), s.getIntent());
                    }
                }
            }
        }
    }

    /**
     * Cancel a specific step by op.getIntent().
     * Same cancelSignal vs CANCELLED logic. If no intent specified → cancel interruptedStep.
     *
     * <p>From OrchestrationAgent lines 417-467.
     */
    private void applyCancel(DecomposeOperation op, DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        if (op.getIntent() != null) {
            // Find the step matching op.getIntent()
            OrchestrationStep cancelTarget = null;
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s
                        && op.getIntent().equals(s.getIntent())
                        && s.getStatus() != StepStatus.COMPLETED
                        && s.getStatus() != StepStatus.SKIPPED
                        && s.getStatus() != StepStatus.CANCELLED) {
                    cancelTarget = s;
                    break;
                }
            }
            if (cancelTarget != null) {
                String threadId = context.getExistingStepThreadMap().get(cancelTarget.getStepId());
                if (threadId != null && !threadId.isEmpty()) {
                    // L2 subgraph active — set cancelSignal so L2GraphTool cancels it cleanly
                    cancelTarget.setCancelSignal(true);
                    cancelTarget.setRewrittenInput("用户取消该操作");
                    cancelTarget.setL2ThreadId(threadId);
                    log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL cancelSignal: stepId={} intent={} l2ThreadId={}",
                        cancelTarget.getStepId(), cancelTarget.getIntent(), threadId);
                } else {
                    // No L2 subgraph — mark CANCELLED directly, will be skipped
                    cancelTarget.setStatus(StepStatus.CANCELLED);
                    cancelTarget.setCancelReason("用户主动取消");
                    log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL cancelled: stepId={} intent={}",
                        cancelTarget.getStepId(), cancelTarget.getIntent());
                }
                // ★ 清理下游步骤对被取消步骤的 dependsOn 引用
                // CANCEL 一个步骤时，下游步骤不应因依赖不满足而被连带取消
                // 例如：取消转账不影响购买5000股的执行
                removeDownstreamDependsOn(context.getStepsMutable(), cancelTarget.getStepId());
            } else {
                log.warn("[OrchestrationAgent.applyDecomposeOperations] CANCEL: no active step found for intent={}", op.getIntent());
            }
        } else if (interruptedStep != null) {
            // No intent specified — cancel the interrupted step (backward compatible)
            String threadId = context.getExistingStepThreadMap().get(interruptedStep.getStepId());
            if (threadId != null && !threadId.isEmpty()) {
                interruptedStep.setCancelSignal(true);
                interruptedStep.setRewrittenInput("用户取消该操作");
                interruptedStep.setL2ThreadId(threadId);
                log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL cancelSignal (no intent): stepId={} intent={} l2ThreadId={}",
                    interruptedStep.getStepId(), interruptedStep.getIntent(), threadId);
            } else {
                interruptedStep.setStatus(StepStatus.CANCELLED);
                interruptedStep.setCancelReason("用户主动取消");
                log.info("[OrchestrationAgent.applyDecomposeOperations] CANCEL cancelled (no intent): stepId={} intent={}",
                    interruptedStep.getStepId(), interruptedStep.getIntent());
            }
            // ★ 清理下游步骤对被取消步骤的 dependsOn 引用
            removeDownstreamDependsOn(context.getStepsMutable(), interruptedStep.getStepId());
        }
    }

    // ==================== Step creation ====================

    /**
     * Batch-create steps from context.getInsertOps().
     *
     * <p>From OrchestrationAgent lines 506-532.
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
                log.warn("[OrchestrationAgent.applyDecomposeOperations] Cannot create step for intent={}", op.getIntent());
                continue;
            }
            stepsMutable.add(insertPos, newStep);
            if (firstInsertIndex < 0) firstInsertIndex = insertPos;
            context.getInsertedIntentToStepId().put(op.getIntent(), newStep.getStepId());
            lastInsertedStepIdForAutoResume = newStep.getStepId();
            insertPos++;

            // Transfer condition and dependsOnStepIds from DecomposeOperation to the new step.
            // LLM may return INSERT + condition (e.g. "如果收入>5000就转1000" → INSERT TRANSFER condition="收入>5000"),
            // which must be preserved on the step for conditionCheckNode to evaluate.
            if (op.getCondition() != null && !op.getCondition().isEmpty()) {
                newStep.setCondition(op.getCondition());
                String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                if (depStepId != null) {
                    newStep.setDependsOnStepIds(depStepId);
                }
                log.info("[OrchestrationAgent.applyDecomposeOperations] INSERT step condition: stepId={}, condition={}, dependsOnStepIds={}",
                    newStep.getStepId(), op.getCondition(), depStepId);
            }

            log.info("[OrchestrationAgent.applyDecomposeOperations] INSERT step: stepId={}, intent={}, content={}",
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
     *
     * <p>From OrchestrationAgent lines 534-554.
     */
    private void setupInsertAutoResume(DecomposeContext context) {
        OrchestrationStep interruptedStep = context.getInterruptedStep();

        // === INSERT auto-resume: when user inserts new intent during INTERRUPTED step,
        // the new intent executes first, then the INTERRUPTED step auto-resumes.
        // This matches replan semantics: "先做新的，再回到原来的"。
        // Set ConditionalAnswer (unconditional) on INTERRUPTED step, dependsOn last INSERT step.
        // When INSERT completes, conditionCheckNode Phase 2D detects this and auto-resumes INTERRUPTED,
        // ensuring INTERRUPTED step resumes before other PENDING steps (e.g. TRANSFER).
        if (interruptedStep != null && !context.getInsertOps().isEmpty() && !context.isHasImmediateAnswer()) {
            ConditionalAnswer existing = interruptedStep.getConditionalAnswer();
            String lastInsertId = context.getLastInsertedStepIdForAutoResume();
            if (existing == null) {
                // No conditional answer yet — set unconditional auto-resume
                ConditionalAnswer autoResume = new ConditionalAnswer();
                autoResume.setCondition(null); // unconditional — always resume after INSERT completes
                autoResume.setAnswerIfMet(interruptedStep.getRewrittenInput()); // keep original input
                autoResume.setCancelIfNotMet(false);
                autoResume.setDependsOnStepId(lastInsertId);
                interruptedStep.setConditionalAnswer(autoResume);
                log.info("[OrchestrationAgent.applyDecomposeOperations] Auto-resume ConditionalAnswer set on INTERRUPTED step: stepId={}, dependsOnStepId={} — INSERT completes → INTERRUPTED auto-resumes",
                    interruptedStep.getStepId(), lastInsertId);
            } else {
                // Conditional answer already set by ANSWER/CONDITION order>1 — merge auto-resume dependency.
                // Append lastInsertedStepIdForAutoResume to existing dependsOnStepId so INTERRUPTED step
                // waits for ALL INSERTs to complete, not just the condition's dependency.
                // Without this, Phase 2D fires as soon as the condition dependency completes,
                // skipping INSERT steps that should execute before the INTERRUPTED step.
                if (lastInsertId != null && !lastInsertId.isEmpty()) {
                    String existingDeps = existing.getDependsOnStepId();
                    if (existingDeps == null || existingDeps.isEmpty()) {
                        existing.setDependsOnStepId(lastInsertId);
                    } else if (!existingDeps.contains(lastInsertId)) {
                        existing.setDependsOnStepId(existingDeps + "," + lastInsertId);
                    }
                }
                log.info("[OrchestrationAgent.applyDecomposeOperations] Merged auto-resume dependency into existing ConditionalAnswer: stepId={}, dependsOnStepId={} — waits for all INSERTs",
                    interruptedStep.getStepId(), existing.getDependsOnStepId());
            }
        }
    }

    // ==================== Post-Pass-2: resort & check ====================

    /**
     * Re-sort PENDING steps after INTERRUPTED step based on LLM's order field.
     *
     * <p>From OrchestrationAgent lines 722-795.
     */
    private void resortPendingSteps(DecomposeContext context, List<DecomposeOperation> ops) {
        List<Object> stepsMutable = context.getStepsMutable();
        int currentIdx = context.getCurrentIdx();

        // === Re-sort PENDING steps after INTERRUPTED step based on LLM's order field ===
        // When decompose produces a mix of INSERT (new steps at currentIdx+1) and MERGE (existing steps at original position),
        // the list index may not reflect the user's intended execution order.
        // E.g. MERGE(PURCHASE, order=2) stays at index 3, INSERT(INTERPRET, order=3) inserted at index 2
        //      → INTERPRET executes before PURCHASE, but user said PURCHASE first.
        // Fix: re-sort PENDING steps after INTERRUPTED step by the LLM's `order` field.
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
                // At least one step not in this decompose batch — keep current relative position
                return Integer.compare(sa.getIndex(), sb.getIndex());
            });

            stepsMutable.clear();
            stepsMutable.addAll(beforeCurrent);
            stepsMutable.addAll(afterCurrent);

            // Re-index all steps after re-sort
            for (int i = 0; i < stepsMutable.size(); i++) {
                Object obj = stepsMutable.get(i);
                if (obj instanceof OrchestrationStep s) {
                    s.setIndex(i);
                }
            }

            // Update firstInsertIndex: it may have moved after re-sort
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

            log.info("[OrchestrationAgent.applyDecomposeOperations] Re-sorted steps by user order: stepOrderMap={}", stepOrderMap);
        }
    }

    /**
     * Sanity check: did any operation actually take effect?
     * Throws IllegalStateException if nothing applied.
     *
     * <p>From OrchestrationAgent lines 797-828.
     */
    private void checkAtLeastOneApplied(DecomposeContext context) {
        boolean anyApplied = context.isHasImmediateAnswer() || context.getFirstInsertIndex() >= 0;
        boolean hasCancelSignalStep = false;
        if (!anyApplied) {
            // Check if CANCEL/CANCEL_ALL or MERGE actually modified anything
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s) {
                    if (s.getStatus() == StepStatus.CANCELLED
                            || s.isCancelSignal()
                            || (s.getConditionalAnswer() != null && s.getStatus() == StepStatus.INTERRUPTED)) {
                        anyApplied = true;
                        if (s.isCancelSignal()) {
                            hasCancelSignalStep = true;
                        }
                    }
                }
            }
        } else {
            // Also check for cancelSignal steps when ANSWER/INSERT exist
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s && s.isCancelSignal()) {
                    hasCancelSignalStep = true;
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
     *   <li>hasImmediateAnswer → LATEST_USER_INPUT=answerContent, CURRENT_STEP_INDEX=currentIdx, clear WAITING_QUESTION/WAITING_STEP_ID, messages</li>
     *   <li>firstInsertIndex>=0 → CURRENT_STEP_INDEX=firstInsertIndex, clear WAITING_QUESTION/WAITING_STEP_ID, LATEST_USER_INPUT=userInput, messages</li>
     *   <li>firstCancelSignalIndex>=0 → route to cancel step</li>
     *   <li>else (MERGE-only, pure CANCEL PENDING) → clear WAITING_QUESTION/WAITING_STEP_ID</li>
     * </ol>
     * Plus: STEPS=stepsMutable, cleanup cancelled stepIds from L2_STEP_THREAD_MAP.
     *
     * <p>From OrchestrationAgent lines 830-905.
     */
    private Map<String, Object> buildStateUpdate(DecomposeContext context, List<DecomposeOperation> ops) {
        List<Object> stepsMutable = context.getStepsMutable();
        int currentIdx = context.getCurrentIdx();

        // === Update graph state ===
        Map<String, Object> updateData = new LinkedHashMap<>();
        updateData.put(OrchestrationStateKeys.STEPS, stepsMutable);

        // Find first cancelSignal step index (for routing when no ANSWER/INSERT)
        // Skip COMPLETED/SKIPPED/CANCELLED steps — their cancelSignal is stale (already processed by L2GraphTool)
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
            // ANSWER order=1: resume INTERRUPTED step with answer content
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getAnswerContent());
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, currentIdx);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put("messages", List.of(new UserMessage(context.getAnswerContent())));
        } else if (context.getFirstInsertIndex() >= 0) {
            // No immediate answer but INSERTs exist — execute first step after INTERRUPTED.
            // resortPendingSteps already re-sorted steps after INTERRUPTED by LLM order,
            // so currentIdx+1 is always the correct first step to execute (whether INSERT or MERGE).
            // Using firstInsertIndex would skip MERGE steps that were re-sorted before the first INSERT.
            // MUST clear WAITING_STEP_ID: new INSERT steps have no L2 subgraph to resume.
            // Without this, L2GraphTool reads old WAITING_STEP_ID (e.g. cancelled WEALTH_PURCHASE's s-1),
            // finds the old L2 threadId, and tries to resume a wrong subgraph with wrong intent → ERROR.
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, context.getCurrentIdx() + 1);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
        } else if (firstCancelSignalIndex >= 0) {
            // No ANSWER/INSERT but cancelSignal steps exist — route to cancel step so L2GraphTool can
            // execute executeCancelStep() → GES.cancelGraph() → clean L2 termination
            updateData.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, firstCancelSignalIndex);
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
            log.info("[OrchestrationAgent.applyDecomposeOperations] Routing to cancelSignal step: index={}, stepId={}",
                firstCancelSignalIndex, firstCancelSignalStepId);
        } else {
            // No ANSWER, no INSERT, no cancelSignal (e.g. MERGE-only, pure CANCEL of PENDING) — clear WAITING_QUESTION, let graph route
            updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");
            updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
            updateData.put(OrchestrationStateKeys.LATEST_USER_INPUT, context.getUserInput());
            updateData.put("messages", List.of(new UserMessage(context.getUserInput())));
        }

        // Clean up: remove threadId entries for truly CANCELLED steps (no L2 to cancel, won't resume)
        // But KEEP threadId entries for cancelSignal steps — L2GraphTool needs them to call GES.cancelGraph()
        Map<String, String> stepThreadMap = context.getExistingStepThreadMap();
        if (stepThreadMap != null) {
            Set<String> cancelledStepIds = new LinkedHashSet<>();
            for (Object o : stepsMutable) {
                if (o instanceof OrchestrationStep s && s.getStatus() == StepStatus.CANCELLED) {
                    // Only remove truly CANCELLED steps (no active L2 subgraph)
                    // cancelSignal steps keep their threadId for L2GraphTool cancel flow
                    cancelledStepIds.add(s.getStepId());
                }
            }
            if (!cancelledStepIds.isEmpty()) {
                // Must create a mutable copy for removal, then put into updateData
                Map<String, String> mutableMap = new LinkedHashMap<>(stepThreadMap);
                mutableMap.keySet().removeAll(cancelledStepIds);
                updateData.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, mutableMap);
                log.info("[OrchestrationAgent.applyDecomposeOperations] Cleaned {} cancelled stepIds from L2_STEP_THREAD_MAP",
                    cancelledStepIds.size());
            }
        }

        return updateData;
    }

    // ==================== Helper: createStepFromIntent ====================

    /**
     * Create a new OrchestrationStep from yml intent lookup.
     * Looks up intent in routing.intents (SubGraphProperties) to get domain/description.
     *
     * <p>From OrchestrationAgent lines 985-1010.
     */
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
            log.warn("[OrchestrationAgent.createStepFromIntent] Intent not found in routing.intents: {}", intentName);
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

    /**
     * 清理下游步骤对被取消步骤的 dependsOn 引用。
     *
     * <p>当一个步骤被 CANCEL 时，依赖它的下游步骤不应因 dependsOn 不满足而被连带 SKIPPED。
     * 例如：s-1(TRANSFER) 被取消，s-2(WEALTH_PURCHASE) dependsOn=s-1，
     * 取消转账不应导致购买也被跳过——s-2 应该移除对 s-1 的依赖，独立执行。
     *
     * <p>只处理非 COMPLETED/SKIPPED/CANCELLED 的下游步骤（已终结的步骤不需要改）。
     *
     * @param stepsMutable 步骤列表
     * @param cancelledStepId 被取消步骤的 stepId
     */
    private void removeDownstreamDependsOn(List<Object> stepsMutable, String cancelledStepId) {
        for (Object o : stepsMutable) {
            if (o instanceof OrchestrationStep s
                    && s.getStatus() != StepStatus.COMPLETED
                    && s.getStatus() != StepStatus.SKIPPED
                    && s.getStatus() != StepStatus.CANCELLED) {
                String dependsOn = s.getDependsOnStepIds();
                if (dependsOn != null && dependsOn.contains(cancelledStepId)) {
                    // 移除对被取消步骤的依赖引用
                    String[] deps = dependsOn.split("\\s*,\\s*");
                    List<String> remaining = new java.util.ArrayList<>();
                    for (String dep : deps) {
                        if (!dep.trim().equals(cancelledStepId)) {
                            remaining.add(dep.trim());
                        }
                    }
                    String newDependsOn = String.join(",", remaining);
                    s.setDependsOnStepIds(newDependsOn.isEmpty() ? null : newDependsOn);
                    log.info("[OrchestrationAgent.applyDecomposeOperations] Removed dependsOn {} from stepId={} (step cancelled), new dependsOn={}",
                        cancelledStepId, s.getStepId(), newDependsOn.isEmpty() ? "null" : newDependsOn);
                }
            }
        }
    }
}
