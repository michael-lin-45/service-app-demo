package com.mobileagent.app.orchestration.decompose;

import com.mobileagent.app.orchestration.model.ConditionalAnswer;
import com.mobileagent.app.orchestration.model.DecomposeOperation;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Strategy for MERGE operations (Pass 2).
 *
 * <p>Logic:
 * <ul>
 *   <li>Find PENDING/INTERRUPTED step with matching op.getIntent()</li>
 *   <li>Semantic merge of rewrittenInput:
 *     <ul>
 *       <li>If existing is empty → use op.getContent()</li>
 *       <li>If neither contains the other → concatenate with "，"</li>
 *       <li>If one contains the other → use the richer one</li>
 *     </ul>
 *   </li>
 *   <li>Preserve condition from op (if present): set on step</li>
 *   <li>Preserve dependsOnStepIds from resolveDependsOnStepId (if condition present)</li>
 *   <li>Preserve answerIfNotMet as ConditionalAnswer (if condition + answerIfNotMet both present):
 *     <ul>
 *       <li>condition = op.getCondition()</li>
 *       <li>answerIfMet = merged rewrittenInput</li>
 *       <li>cancelIfNotMet = true</li>
 *       <li>dependsOnStepId = resolveDependsOnStepId(op.getDependsOnIntent())</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@Slf4j
@Component
public class MergeOperation implements DecomposeOperationStrategy {

    @Override
    public String type() {
        return "MERGE";
    }

    @Override
    public int pass() {
        return 2;
    }

    @Override
    public void apply(DecomposeOperation op, DecomposeContext context) {
        // Find PENDING/INTERRUPTED step with matching intent, update rewrittenInput with content
        // Also preserve condition/dependsOn/answerIfNotMet if present (e.g. from INSERT→MERGE conversion)
        if (op.getIntent() != null) {
            for (Object o : context.getStepsMutable()) {
                if (o instanceof OrchestrationStep s) {
                    if (op.getIntent().equals(s.getIntent())
                            && (s.getStatus() == StepStatus.PENDING || s.getStatus() == StepStatus.INTERRUPTED)) {
                        // Merge rewrittenInput: if op.content is a partial update,
                        // combine with existing input; otherwise use op.content as-is
                        String existing = s.getRewrittenInput() != null ? s.getRewrittenInput() : "";
                        String merged;
                        if (op.getContent() != null && !op.getContent().isBlank()) {
                            // If existing input has product/context info that op.content lacks,
                            // prepend existing context to avoid losing info
                            if (!existing.isEmpty() && !op.getContent().contains(existing)
                                    && !existing.contains(op.getContent())) {
                                // Semantic merge: existing provides context, op provides update
                                // e.g. existing="买入一些朝朝盈" + content="买入600股" → "买600股朝朝盈"
                                // We trust the LLM's content to be the merged result if it's rich enough;
                                // otherwise, concatenate with context preservation
                                merged = existing + "，" + op.getContent();
                            } else {
                                merged = op.getContent();
                            }
                        } else {
                            merged = existing;
                        }
                        s.setRewrittenInput(merged);
                        log.info("[OrchestrationAgent.applyDecomposeOperations] MERGE stepId={}: rewrittenInput='{}' → '{}'",
                            s.getStepId(), existing, merged);

                        // Preserve condition/dependsOn if present (from INSERT→MERGE conversion)
                        if (op.getCondition() != null && !op.getCondition().isBlank()) {
                            s.setCondition(op.getCondition());
                            String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                            if (depStepId != null) {
                                s.setDependsOnStepIds(depStepId);
                            }
                            log.info("[OrchestrationAgent.applyDecomposeOperations] MERGE condition on stepId={}: condition={}, dependsOnStepId={}",
                                s.getStepId(), op.getCondition(), depStepId);
                        }
                        // Preserve answerIfNotMet if present — store as ConditionalAnswer on the step
                        if (op.getCondition() != null && !op.getCondition().isBlank()
                                && op.getAnswerIfNotMet() != null && !op.getAnswerIfNotMet().isBlank()) {
                            ConditionalAnswer ca = new ConditionalAnswer();
                            ca.setCondition(op.getCondition());
                            ca.setAnswerIfMet(merged);
                            ca.setCancelIfNotMet(true); // condition not met → skip this step
                            String depStepId = context.resolveDependsOnStepId(op.getDependsOnIntent());
                            ca.setDependsOnStepId(depStepId);
                            s.setConditionalAnswer(ca);
                            log.info("[OrchestrationAgent.applyDecomposeOperations] MERGE ConditionalAnswer on stepId={}: condition={}, answerIfMet={}, cancelIfNotMet=true, dependsOnStepId={}",
                                s.getStepId(), ca.getCondition(), ca.getAnswerIfMet(), ca.getDependsOnStepId());
                        }
                        break;
                    }
                }
            }
        }
    }
}
