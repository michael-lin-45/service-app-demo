package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.domain.L1ContextSnapshot;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.condition.ConditionFieldProviderResolver;
import com.mobileagent.app.orchestration.condition.NumericCondition;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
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
 *
 * <h3>Memory Injection (Phase 2)</h3>
 * <p>When resuming an INTERRUPTED step, injects conversation history from Memory
 * so the ReactAgent knows what was previously asked and answered.
 */
@Slf4j
@Component
public class StepPreparator {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final DomainServiceRegistry domainServiceRegistry;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final int orchMaxMessages;
    private final SubGraphProperties routingProps;

    /** P2 — StepTypeResolver: intent → StepType (L2/SKILL), replaces intentTypeCache */
    private final StepTypeResolver stepTypeResolver;
    /** 缓存 intent → skillName 映射，SKILL 类型步骤用 read_skill 加载 */
    private Map<String, String> intentSkillNameCache;
    /** domain → SkillRegistry 映射，直接读取 SKILL.md fullContent 注入 prompt */
    private final Map<String, SkillRegistry> domainSkillRegistries;
    /** P5 — ReplanMergeStrategy: replaces SKIPPED with Intent Merge for same-intent PENDING steps */
    private final ReplanMergeStrategy replanMergeStrategy;
    /** Resolves condition field → provider intent for auto-adding prerequisite query steps */
    private final ConditionFieldProviderResolver conditionFieldProviderResolver;

    public StepPreparator(DomainServiceRegistry domainServiceRegistry,
                          MemorySessionStateStoreAdapter globalSessionStore,
                          OrchestrationProperties orchestrationProperties,
                          SubGraphProperties routingProps,
                          Map<String, SkillRegistry> domainSkillRegistries,
                          StepTypeResolver stepTypeResolver,
                          ReplanMergeStrategy replanMergeStrategy,
                          ConditionFieldProviderResolver conditionFieldProviderResolver) {
        this.domainServiceRegistry = domainServiceRegistry;
        this.globalSessionStore = globalSessionStore;
        this.orchMaxMessages = orchestrationProperties.getGlobal().getOrchMaxMessages();
        this.routingProps = routingProps;
        this.domainSkillRegistries = domainSkillRegistries != null ? domainSkillRegistries : Map.of();
        this.stepTypeResolver = stepTypeResolver;
        this.replanMergeStrategy = replanMergeStrategy;
        this.conditionFieldProviderResolver = conditionFieldProviderResolver;
    }

    /** 获取 SKILL 意图对应的 skill 名（如 WEALTH_PLANNING_REPORT → WEALTH_PLANNING_REPORT）*/
    private String getSkillName(String intent) {
        if (intentSkillNameCache == null) {
            intentSkillNameCache = new HashMap<>();
            for (SubGraphProperties.SubGraphConfigProps props : routingProps.getIntents()) {
                if (props.getName() != null && props.getSkillName() != null) {
                    intentSkillNameCache.put(props.getName(), props.getSkillName());
                }
            }
        }
        return intentSkillNameCache.get(intent);
    }

    /**
     * 从 domainSkillRegistries 加载 SKILL.md 的 fullContent。
     * 优先用 getFullContent()，如果为空则调 loadFullContent() 从磁盘读取。
     */
    private String loadSkillFullContent(String domain, String skillName) {
        SkillRegistry registry = domainSkillRegistries.get(domain);
        if (registry == null) {
            log.debug("[StepPreparator] No SkillRegistry for domain={}, cannot load skill={}", domain, skillName);
            return null;
        }
        try {
            var skillOpt = registry.get(skillName);
            if (skillOpt.isEmpty()) {
                log.debug("[StepPreparator] Skill '{}' not found in registry for domain={}", skillName, domain);
                return null;
            }
            SkillMetadata meta = skillOpt.get();
            String content = meta.getFullContent();
            if (content != null && !content.isEmpty()) {
                return content;
            }
            // fullContent 为空 → 尝试从磁盘加载
            content = meta.loadFullContent();
            if (content != null && !content.isEmpty()) {
                log.info("[StepPreparator] Loaded skill fullContent from disk: domain={}, skill={}, len={}",
                    domain, skillName, content.length());
            }
            return content;
        } catch (Exception e) {
            log.warn("[StepPreparator] Failed to load skill fullContent: domain={}, skill={}, error={}",
                domain, skillName, e.getMessage());
            return null;
        }
    }

    /** 判断是否有前序步骤结果可用 */
    private boolean hasPriorStepResults(OverAllState state) {
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (stepResults.isEmpty()) return false;
        return stepResults.keySet().stream().anyMatch(k -> k.startsWith("s-") && !k.endsWith("_text"));
    }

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

        // ===== 0. REPLANNING merge: planNode just re-planned (simplified — no level, no REPLAN_* signals) =====
        if (OrchestrationStatus.REPLANNING.name().equals(orchStatus) && state.value("orch_plan").isPresent()) {
            List<OrchestrationStep> newPlannedSteps = parsePlanIntoSteps(state);
            if (newPlannedSteps != null && !newPlannedSteps.isEmpty()) {
                List<Object> merged = new ArrayList<>(stepsRaw);
                String firstNewStepId = null;
                Map<Integer, String> origIndexToNewStepId = new LinkedHashMap<>();

                // P5: Pre-assign stepIds to ALL new steps (needed for merge + remapping)
                for (int i = 0; i < newPlannedSteps.size(); i++) {
                    OrchestrationStep ps = newPlannedSteps.get(i);
                    String newStepId = "s-ins-" + Integer.toHexString((int)(System.nanoTime() & 0xFFFFFF)) + "-" + i;
                    ps.setStepId(newStepId);
                }

                // P5: Intent Merge — merge same-intent steps BEFORE processing
                ReplanMergeStrategy.MergeResult mergeResult = replanMergeStrategy.mergeSameIntentSteps(newPlannedSteps, merged);

                // Build origIndexToNewStepId mapping
                // For non-discarded steps: index → new stepId
                // For discarded steps: index → old stepId (so dependsOn remapping works correctly)
                for (int i = 0; i < newPlannedSteps.size(); i++) {
                    OrchestrationStep ps = newPlannedSteps.get(i);
                    if (mergeResult.discardedNewStepIds().contains(ps.getStepId())) {
                        // Discarded — map to the old step's stepId
                        String oldStepId = mergeResult.discardedNewStepIdToOldStepId().get(ps.getStepId());
                        origIndexToNewStepId.put(i, oldStepId);
                        log.info("[StepPreparator] Discarded merged new step: stepId={}, intent={} → mapped to old stepId={}",
                            ps.getStepId(), ps.getIntent(), oldStepId);
                    } else {
                        origIndexToNewStepId.put(i, ps.getStepId());
                    }
                }

                // Add non-discarded steps to merged list
                for (int i = 0; i < newPlannedSteps.size(); i++) {
                    OrchestrationStep ps = newPlannedSteps.get(i);
                    if (mergeResult.discardedNewStepIds().contains(ps.getStepId())) {
                        continue; // Already merged into old step, skip
                    }

                    ps.setIndex(merged.size());
                    ps.setStatus(StepStatus.PENDING);
                    if (firstNewStepId == null) firstNewStepId = ps.getStepId();

                    // Remap dependsOnStepIds from original plan index to stepId
                    String dependsOn = ps.getDependsOnStepIds();
                    if (dependsOn != null && !dependsOn.isEmpty()) {
                        String[] depParts = dependsOn.split("\\s*,\\s*");
                        List<String> remappedParts = new ArrayList<>();
                        for (String depPart : depParts) {
                            try {
                                int origDepIdx = Integer.parseInt(depPart);
                                String depStepId = origIndexToNewStepId.get(origDepIdx);
                                if (depStepId != null) {
                                    remappedParts.add(depStepId);
                                } else {
                                    remappedParts.add(depPart);
                                }
                            } catch (NumberFormatException e) {
                                remappedParts.add(depPart);
                            }
                        }
                        String remapped = String.join(",", remappedParts);
                        ps.setDependsOnStepIds(remapped);
                        log.info("[StepPreparator] Remapped dependsOnStepIds: {} → {}", dependsOn, remapped);
                    }

                    merged.add(ps);
                    log.info("[StepPreparator] Merged replan step: stepId={}, index={}, domain={}, intent={}, dependsOn={}",
                        ps.getStepId(), ps.getIndex(), ps.getDomain(), ps.getIntent(), ps.getDependsOnStepIds());
                }

                // Reassign indices to ensure contiguous sequence
                int idx = 0;
                for (OrchestrationStep s : StepFinder.stream(merged).toList()) {
                    s.setIndex(idx++);
                }

                // P5: Prepare the first step for execution
                // If first new step was discarded (merged into old step), use the old step as firstStep
                OrchestrationStep firstStep = null;
                if (!newPlannedSteps.isEmpty()) {
                    OrchestrationStep firstNewStep = newPlannedSteps.get(0);
                    if (mergeResult.discardedNewStepIds().contains(firstNewStep.getStepId())) {
                        // First new step was merged — find the old PENDING step
                        String oldStepId = mergeResult.discardedNewStepIdToOldStepId().get(firstNewStep.getStepId());
                        firstStep = StepFinder.findById(merged, oldStepId).orElse(null);
                        firstNewStepId = oldStepId;
                        log.info("[StepPreparator] First replan step was merged, using old step: stepId={}, intent={}",
                            firstStep != null ? firstStep.getStepId() : "null", firstNewStep.getIntent());
                    } else {
                        firstStep = firstNewStep;
                    }
                }

                // Fallback: if firstStep is still null, find any PENDING step
                if (firstStep == null) {
                    firstStep = StepFinder.stream(merged)
                        .filter(s -> s.getStatus() == StepStatus.PENDING)
                        .findFirst().orElse(null);
                }

                if (firstStep != null) {
                    firstStep.setStatus(StepStatus.RUNNING);
                    String rewrittenInput = firstStep.getRewrittenInput();
                    if (rewrittenInput == null || rewrittenInput.isEmpty()) {
                        rewrittenInput = firstStep.getDescription();
                    }

                    String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");
                    String enrichedInput = enrichWithL1Context(state, sessionId, firstStep.getDomain(), firstStep, rewrittenInput, updates);

                    updates.put(OrchestrationStateKeys.STEPS, merged);
                    updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, firstStep.getIndex());
                    updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
                    updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
                    updates.put("messages", List.of(new UserMessage(enrichedInput)));
                    updates.put(OrchestrationStateKeys.CURRENT_ACTION, describeStep(firstStep));
                    updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
                    updates.put(OrchestrationStateKeys.AGENT_NAME, firstStep.getDomain().toLowerCase() + "_agent");
                    updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");

                    log.info("[StepPreparator] REPLANNING prepared first step: stepId={}, index={}, domain={}, intent={}",
                        firstStep.getStepId(), firstStep.getIndex(), firstStep.getDomain(), firstStep.getIntent());
                } else {
                    log.warn("[StepPreparator] REPLANNING but no step to execute — aborting");
                    updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
                }

                return updates;
            } else {
                log.warn("[StepPreparator] REPLANNING but planNode produced no steps — aborting");
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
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
                updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
                return updates;
            }
        }

        // ===== 1.5 Process cancelled L1 intents (deferred from startOrchestration) =====
        // startOrchestration() detected cancel signals and stored cancelled L1 intents in graph state.
        // Process them here: set cancelSignal=true on matching steps (L2GraphTool will cancel the L2 subgraph
        // via _cancelSignal → cancelExecution), release L1 ActiveAgentInfo, then clear the key.
        // Steps stay PENDING (not CANCELLED) so L2GraphTool can execute the cancel flow.
        @SuppressWarnings("unchecked")
        List<Map<String, String>> cancelledL1Raw = (List<Map<String, String>>)
            state.value(OrchestrationStateKeys.CANCELLED_L1_INTENTS).orElse(null);
        if (cancelledL1Raw != null && !cancelledL1Raw.isEmpty()) {
            processCancelledL1Intents(state, cancelledL1Raw, stepsRaw, updates);
            updates.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, List.of()); // clear after processing
            if (!updates.containsKey(OrchestrationStateKeys.STEPS)) {
                updates.put(OrchestrationStateKeys.STEPS, stepsRaw);
            }
        }

        // ===== 2. Get current step =====
        int currentIndex = (int) state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX).orElse(0);
        @SuppressWarnings("unchecked")
        List<Object> stepsRawObj = (List<Object>) stepsRaw;
        OrchestrationStep step = StepFinder.findAtIndex(stepsRawObj, currentIndex).orElse(null);
        if (step == null) {
            log.warn("[StepPreparator.prepareStep] No step at index {}, cannot prepare", currentIndex);
            return Map.of(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
        }

        // ===== 2.5 Cancel signal handling — cancelSignal 步骤必须走 cancel 执行路径 =====
        // cancelSignal=true 表示用户取消该步骤，需要走专门的 cancel 路径而非 ReactAgent 自由推理。
        // L2 步骤：强制注入调 L2 工具指令 → ReactAgent 调 L2GraphTool → executeCancelStep → GES.cancelGraph()
        // SKILL 步骤：无 L2 子图，直接写 STEP_DISPLAY_CONTENT + 跳过 ReactAgent，推进 conditionCheckNode
        if (step.isCancelSignal()) {
            if (step.getStepType() == StepType.SKILL) {
                return prepareSkillCancelStep(step, state, updates);
            }
            // L2 cancelSignal — 继续走 ReactAgent，但注入强制调 L2 工具的指令（下面 3. 中处理）
            log.info("[StepPreparator] L2 cancelSignal step detected: stepId={}, intent={}, will force L2 tool call",
                step.getStepId(), step.getIntent());
        }

        // ===== 3. Inject rewrittenInput as user message =====
        // ReactAgent expects Message objects in messages, NOT HashMap
        // decomposeByIntent refactor: rewrittenInput is already the complete, enriched input
        // — no LATEST_USER_INPUT append (that was the old classifyInput pattern)
        String rewrittenInput = step.getRewrittenInput();
        if (rewrittenInput == null || rewrittenInput.isEmpty()) {
            rewrittenInput = step.getDescription(); // fallback
        }
        log.debug("[StepPreparator] Step resume debug: stepId={}, intent={}, status={}, l2ThreadId={}, waitingQuestion={}, rewrittenInput='{}'",
            step.getStepId(), step.getIntent(), step.getStatus(), step.getL2ThreadId(), step.getWaitingQuestion(), rewrittenInput);

        // ★ L2 cancelSignal：覆盖 rewrittenInput 为强制调 L2 工具的指令
        // 确保ReactAgent一定会调L2GraphTool → isCancelStep() → executeCancelStep() → GES.cancelGraph()
        if (step.isCancelSignal() && step.getStepType() == StepType.L2) {
            String domainToolName = step.getDomain().toLowerCase() + "_graph";
            rewrittenInput = "⚠️【用户已取消本步骤操作】\n" +
                "你必须立即调用 " + domainToolName + " 工具，传入任意参数（如 input=\"用户取消\"）。\n" +
                "系统会在工具内部检测到取消信号并自动处理，无需你做其他事情。\n" +
                "这是强制要求，不要直接输出文本，必须调用 " + domainToolName + " 工具。";
            log.info("[StepPreparator] L2 cancelSignal: forced L2 tool call instruction for stepId={}, tool={}",
                step.getStepId(), domainToolName);
        }

        // ★ 注入步骤边界指令 — 告诉 ReactAgent 它只是编排计划中的一个节点，完成即停
        // 关键约束：只调用与当前 intent 匹配的工具，不要调其他工具
        // cancelSignal L2 步骤：边界指令已包含在上方强制调工具指令中，跳过
        if (!step.isCancelSignal()) {
            String stepBoundary = String.format(
                "【步骤边界】你是编排计划的第 %d/%d 步（stepId=%s, intent=%s）。\n" +
                "1. 只调用与意图 %s 匹配的工具，不要调用其他工具。\n" +
                "2. 完成本步骤任务后立即输出结果，不要继续追问或执行额外操作。\n" +
                "3. 不要试图完成其他步骤的工作。本步骤完成后系统会自动调度下一步。",
                step.getIndex() + 1, stepsRaw.size(), step.getStepId(), step.getIntent(), step.getIntent());
            rewrittenInput = rewrittenInput + "\n\n" + stepBoundary;
        }

        // Enrich with context from COMPLETED steps of same intent (cross-step context inheritance)
        rewrittenInput = enrichWithCompletedStepContext(stepsRaw, step, rewrittenInput);

        // Enrich with structured summaries from prior completed steps (STEP_RESULTS)
        rewrittenInput = enrichWithPriorStepResults(state, step, rewrittenInput);

        // SKILL 意图 → 直接注入 SKILL.md fullContent 到 prompt（SkillPromptAugment 方案）
        if (step.getStepType() == StepType.SKILL) {
            String skillName = getSkillName(step.getIntent());
            if (skillName == null) {
                skillName = step.getIntent(); // 降级：intent 名即 skill 名
            }

            // 从 domainSkillRegistries 读取 SKILL.md fullContent
            String skillContent = loadSkillFullContent(step.getDomain(), skillName);

            String skillInstruction;
            if (skillContent != null && !skillContent.isEmpty()) {
                // ★ SkillPromptAugment：直接注入完整方法论 — LLM 无需调 read_skill
                skillInstruction = "\n\n🔒【SKILL执行指令】\n"
                    + "1. 本步骤的任务名是 \"" + skillName + "\"，以下是该技能的完整方法论。\n"
                    + "2. 请严格按照方法论中的步骤和分析维度执行本步骤任务，直接基于已有数据输出结果。\n"
                    + "3. 禁止使用 AskUserTool 向用户提问。数据有缺口时基于已有信息做合理推断。\n"
                    + "4. 输出规则：只输出面向客户的最终执行结果（结论、建议、数据、下一步操作），禁止输出内部推理过程、方法论解读、工具调用说明、步骤确认等中间信息。客户看到的就是最终产品，不是工作日志。\n"
                    + "\n--- " + skillName + " 技能方法论 START ---\n"
                    + skillContent
                    + "\n--- " + skillName + " 技能方法论 END ---\n";
                log.info("[StepPreparator] Injected SKILL fullContent for stepId={}, intent={}, skillName={}, contentLen={}",
                    step.getStepId(), step.getIntent(), skillName, skillContent.length());
            } else {
                // 降级：无法加载 fullContent → 回退到 read_skill 指令
                skillInstruction = "\n\n🔒【SKILL执行指令】\n"
                    + "1. 本步骤的任务名是 \"" + skillName + "\"，这与系统 Available Skills 列表中的技能名完全相同。\n"
                    + "2. 你必须优先调用 read_skill(\"" + skillName + "\") 来获取该技能的方法论，拿到方法论后严格按方法论中的步骤和分析维度执行本步骤任务。\n"
                    + "3. 只有在 read_skill 执行失败时，才可尝试其他工具（如 L2 工具）作为兜底。\n"
                    + "4. 禁止使用 AskUserTool 向用户提问。\n"
                    + "5. 输出规则：只输出面向客户的最终执行结果（结论、建议、数据、下一步操作），禁止输出内部推理过程、方法论解读、工具调用说明、步骤确认等中间信息。客户看到的就是最终产品，不是工作日志。\n";
                if (hasPriorStepResults(state)) {
                    skillInstruction += "5. 前序步骤已提供充足数据，直接基于已有数据按技能方法论分析并输出结果。数据有缺口时基于已有信息做合理推断。\n";
                } else {
                    skillInstruction += "5. 如果数据有缺口，基于已有信息做合理推断即可。\n";
                }
                log.info("[StepPreparator] SKILL fullContent not available, fallback to read_skill: stepId={}, intent={}, skillName={}",
                    step.getStepId(), step.getIntent(), skillName);
            }
            rewrittenInput = rewrittenInput + skillInstruction;
        }

        // L1上下文领养 — step执行前，collect该domain的L1上下文，传threadId实现resume
        String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");
        String enrichedInput = enrichWithL1Context(state, sessionId, step.getDomain(), step, rewrittenInput, updates);

        // 5. Resume 上下文注入 — L2 Graph 与 Skill 的架构差异决定了不同的 resume 策略
        //
        // 【L2 Graph resume】有状态：L2 subgraph 有 checkpoint，interrupt 时保存了完整对话状态。
        // resume 时 GES 通过 _latestUserInput 注入用户回答，L2 Graph 内部 node 从 checkpoint 恢复，
        // 自己知道问了什么、用户答了什么。StepPreparator 只需把 rewrittenInput（用户回答）直接传给
        // ReactAgent，ReactAgent 调 L2GraphTool 时把用户回答传给 GES，L2 Graph 正常 resume。
        // 如果对 L2 步骤也注入 waitingQuestion 上下文（如"【你问了…】用户回答: 45"），
        // ReactAgent 会把这个包装后的文本传给 L2GraphTool，导致 L2 拿到错误输入。
        //
        // 【Skill resume】无状态：Skill 跑在 ReactAgent 上，ReactAgent 每次 resume 是新的一轮推理，
        // 没有 checkpoint 保留之前的问答上下文。如果不注入 waitingQuestion，
        // ReactAgent 不知道之前问了什么，会重复提问 → 死循环。
        // 所以 Skill 步骤需要注入"你问了什么 + 用户答了什么"的上下文。
        //
        // 判断依据：step.l2ThreadId != null → L2 步骤（有 subgraph checkpoint），
        //           step.l2ThreadId == null → Skill 步骤（ReactAgent 无状态）。
        boolean resumingFromInterrupt = step.getStatus() == StepStatus.INTERRUPTED;
        boolean isL2Step = step.getStepType() == StepType.L2;
        if (resumingFromInterrupt && !isL2Step) {
            String waitingQuestion = step.getWaitingQuestion();
            if (waitingQuestion != null && !waitingQuestion.isEmpty()) {
                // Skill steps use Q&A accumulation format: "Q1 → A1\nQ2 → A2"
                if (enrichedInput.contains(" → ")) {
                    // Multi-round Skill: enrichedInput (rewrittenInput) has accumulated Q&A
                    // Extract the latest answer from the last Q&A entry
                    String latestAnswer = enrichedInput;
                    int lastNewline = enrichedInput.lastIndexOf('\n');
                    if (lastNewline >= 0) {
                        String lastLine = enrichedInput.substring(lastNewline + 1);
                        int arrowIdx = lastLine.indexOf(" → ");
                        if (arrowIdx >= 0) {
                            latestAnswer = lastLine.substring(arrowIdx + 3);
                        }
                    }
                    enrichedInput = "【当前问题: " + waitingQuestion + "】\n用户回答: " + latestAnswer
                        + "\n\n【已收集信息】\n" + enrichedInput;
                    log.info("[StepPreparator] Injected multi-round Q&A context for Skill resume: stepId={}, question={}, entries={}",
                        step.getStepId(), waitingQuestion, enrichedInput.split("\n").length);
                } else {
                    // First round: simple single Q&A pair
                    enrichedInput = "【之前你问了用户: " + waitingQuestion + "】\n用户回答: " + enrichedInput;
                    log.info("[StepPreparator] Injected waitingQuestion context for Skill resume: stepId={}, question={}",
                        step.getStepId(), waitingQuestion);
                }
            }
            enrichedInput = enrichWithMemoryHistory(sessionId, enrichedInput);
        }

        updates.put("messages", List.of(new UserMessage(enrichedInput)));
        // ★ 打印 ReactAgent 收到的完整任务（调试必备）— 全文不截断
        log.info("[StepPreparator] ========== ReactAgent TASK for stepId={} intent={} ==========", step.getStepId(), step.getIntent());
        log.info("[StepPreparator]   agent={}  step {}/{}", step.getDomain().toLowerCase() + "_agent", step.getIndex() + 1, stepsRaw.size());
        log.debug("[StepPreparator]   enrichedInput ({} chars):\n{}", enrichedInput.length(), enrichedInput);
        log.info("[StepPreparator] ========== END TASK ==========");

        // ===== 4. Update observability fields =====
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, step.getIndex());
        updates.put(OrchestrationStateKeys.CURRENT_ACTION, describeStep(step));
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
        updates.put(OrchestrationStateKeys.AGENT_NAME, step.getDomain().toLowerCase() + "_agent");
        updates.put(OrchestrationStateKeys.AGENT_PHASE, "REASONING");
        updates.put(OrchestrationStateKeys.NEXT_ACTION, describeNextStep(stepsRaw, step));
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());

        // 5. Mark step as RUNNING
        step.setStatus(StepStatus.RUNNING);

        log.info("[StepPreparator.prepareStep] Prepared step {}/{}: domain={} intent={} action={}",
            step.getIndex(), stepsRaw.size(), step.getDomain(), step.getIntent(),
            describeStep(step));

        return updates;
    }

    // ==================== SKILL Cancel Step ====================

    /**
     * SKILL cancelSignal 步骤处理 — 跳过 ReactAgent 推理，直接推进 conditionCheckNode。
     *
     * <p>SKILL 步骤没有 L2 子图，不需要调 GES.cancelGraph()。
     * 直接写 STEP_DISPLAY_CONTENT = "操作已取消"，标记步骤 RUNNING，
     * 让 conditionCheckNode 检测 cancelSignal → 标记 CANCELLED。
     *
     * <p>跳过 ReactAgent 的好处：
     * <ul>
     *   <li>不浪费 LLM 调用（cancel 不需要推理）</li>
     *   <li>STEP_DISPLAY_CONTENT 不受残留内容污染</li>
     *   <li>不会产生错误的 outputKey 残留（如 transfer_result）</li>
     * </ul>
     */
    private Map<String, Object> prepareSkillCancelStep(OrchestrationStep step, OverAllState state,
                                                         Map<String, Object> updates) {
        log.info("[StepPreparator] SKILL cancelSignal: skipping ReactAgent, writing STEP_DISPLAY_CONTENT directly. stepId={}, intent={}",
            step.getStepId(), step.getIntent());

        // 写入 STEP_DISPLAY_CONTENT — conditionCheckNode 对 CANCELLED 步骤读此字段
        updates.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, "操作已取消");

        // 清理 WAITING 状态
        updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");
        updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");
        updates.put(OrchestrationStateKeys.INTERRUPTION_REASON, "");

        // 清理 L2_STEP_THREAD_MAP 中该步骤的 entry（如果有）
        @SuppressWarnings("unchecked")
        Map<String, String> stepThreadMap = (Map<String, String>) state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP)
            .orElse(new LinkedHashMap<>());
        if (stepThreadMap.containsKey(step.getStepId())) {
            Map<String, String> mutable = new LinkedHashMap<>(stepThreadMap);
            mutable.remove(step.getStepId());
            updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, mutable);
            log.info("[StepPreparator] SKILL cancelSignal: removed stepId={} from L2_STEP_THREAD_MAP", step.getStepId());
        }

        // ReactAgent 需要一个 user message，否则 graph 节点会报错
        // 注入一个极简的 cancel 消息，ReactAgent 应该直接输出而不再调工具
        String cancelMessage = "用户已取消该操作。请直接输出\"操作已取消\"，不要调用任何工具。";
        updates.put("messages", List.of(new UserMessage(cancelMessage)));

        // 标记步骤 RUNNING（conditionCheckNode 会检测 cancelSignal → CANCELLED）
        step.setStatus(StepStatus.RUNNING);
        updates.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, step.getIndex());
        updates.put(OrchestrationStateKeys.CURRENT_ACTION, describeStep(step));
        updates.put(OrchestrationStateKeys.STEP_STATUS, StepStatus.RUNNING.name());
        updates.put(OrchestrationStateKeys.AGENT_NAME, step.getDomain().toLowerCase() + "_agent");
        updates.put(OrchestrationStateKeys.AGENT_PHASE, "CANCELING");
        updates.put(OrchestrationStateKeys.NEXT_ACTION, describeNextStep(
            (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of()), step));
        updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.EXECUTING.name());
        updates.put(OrchestrationStateKeys.LATEST_USER_INPUT, "用户取消该操作");

        log.info("[StepPreparator] SKILL cancelSignal: stepId={} prepared for cancel (skipped ReactAgent reasoning)",
            step.getStepId());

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
                step.setStatus(StepStatus.PENDING);

                // Phase 2A: Generate stable stepId (s-0, s-1, s-2...)
                step.setStepId("s-" + step.getIndex());

                // P2: Resolve StepType (L2/SKILL) from intent name
                step.setStepType(stepTypeResolver.resolve(step.getIntent()));

                // Phase 2A: Parse dependsOnStepIds (Planner may output it)
                // ★ Normalize numeric indices to stepId format: "0" → "s-0", "1,2" → "s-1,s-2"
                // Planner outputs numeric indices, but findStepById() expects stepId format ("s-0")
                JsonNode dependsNode = stepNode.get("dependsOnStepIds");
                String dependsOnRaw = (dependsNode == null || dependsNode.isNull() || dependsNode.asText("").isEmpty())
                    ? null : dependsNode.asText();
                step.setDependsOnStepIds(normalizeDependsOnStepIds(dependsOnRaw));

                steps.add(step);

                log.info("[StepPreparator] Parsed step: index={} stepId={} domain={} intent={} condition={} dependsOn={}",
                    step.getIndex(), step.getStepId(), step.getDomain(), step.getIntent(),
                    step.getCondition(), step.getDependsOnStepIds());
            }

            // ★ 打印完整 PlannerAgent 计划（调试必备）— rewrittenInput 全文，不截断
            log.info("[StepPreparator] ========== PlannerAgent PLAN ({} steps) ==========", steps.size());
            for (OrchestrationStep s : steps) {
                log.info("[StepPreparator]   ── Step s-{} ──", s.getIndex());
                log.info("[StepPreparator]     domain={}  intent={}  condition={}  dependsOn={}",
                    s.getDomain(), s.getIntent(), s.getCondition(), s.getDependsOnStepIds());
                log.info("[StepPreparator]     desc='{}'", s.getDescription());
                log.debug("[StepPreparator]     rewrittenInput='{}'", s.getRewrittenInput());
            }
            log.info("[StepPreparator] ========== END PLAN ==========");

            // Auto-add prerequisite query steps for condition fields not provided by any existing step.
            // Runs after steps are parsed from Planner JSON, before returning to caller.
            addPrerequisiteStepsForConditions(steps);

            return steps;
        } catch (Exception e) {
            log.error("[StepPreparator] Failed to parse orch_plan into steps", e);
            return null;
        }
    }

    /**
     * Auto-add prerequisite query steps for condition fields not provided by any existing step.
     *
     * <p>Simpler variant of {@link DecomposeOperationExecutor#addPrerequisiteStepsForConditions} —
     * operates directly on a step list (no DecomposeContext). For each step with a non-null condition:
     * <ol>
     *   <li>Parse fieldName from condition via {@link NumericCondition#parse(String)}</li>
     *   <li>Resolve provider intent via {@link ConditionFieldProviderResolver#resolveProviderIntent(String)}</li>
     *   <li>Check if a step with that intent already exists in the list — skip if so (no duplicates)</li>
     *   <li>If not → create a new OrchestrationStep, insert before the conditional step</li>
     * </ol>
     *
     * <p>After adding, re-indexes all steps to maintain contiguous indices.
     */
    private void addPrerequisiteStepsForConditions(List<OrchestrationStep> steps) {
        if (steps == null || steps.isEmpty()) return;

        // Snapshot of original steps to avoid ConcurrentModificationException while inserting
        List<OrchestrationStep> snapshot = new ArrayList<>(steps);
        boolean addedAny = false;

        for (OrchestrationStep step : snapshot) {
            String condition = step.getCondition();
            if (condition == null || condition.isEmpty()) continue;

            NumericCondition parsed = NumericCondition.parse(condition);
            if (parsed == null) continue; // SEMANTIC condition — handled later by LLM

            String fieldName = parsed.fieldName();
            var providerOpt = conditionFieldProviderResolver.resolveProviderIntent(fieldName);
            if (providerOpt.isEmpty()) continue; // no mapping for this field

            String providerIntent = providerOpt.get();

            // Check if a step with that intent already exists in the list — skip if so (no duplicates)
            boolean alreadyExists = steps.stream()
                .anyMatch(s -> providerIntent.equals(s.getIntent())
                    && s.getStatus() != StepStatus.CANCELLED);
            if (alreadyExists) continue;

            // Create a new prerequisite step
            SubGraphProperties.SubGraphConfigProps intentConfig = null;
            for (SubGraphProperties.SubGraphConfigProps props : routingProps.getIntents()) {
                if (providerIntent.equals(props.getName())) {
                    intentConfig = props;
                    break;
                }
            }
            if (intentConfig == null) {
                log.warn("[StepPreparator] Provider intent not found in routing.intents: {}", providerIntent);
                continue;
            }

            OrchestrationStep newStep = new OrchestrationStep();
            newStep.setStepId("s-ins-" + Integer.toHexString((int)(System.nanoTime() & 0xFFFFFF)));
            newStep.setDomain(intentConfig.getDomain());
            newStep.setIntent(intentConfig.getName());
            newStep.setDescription(intentConfig.getDescription());
            newStep.setRewrittenInput("查询" + fieldName);
            newStep.setStatus(StepStatus.PENDING);
            newStep.setStepType(stepTypeResolver.resolve(intentConfig.getName()));

            // Insert before the conditional step
            int insertIdx = steps.indexOf(step);
            if (insertIdx < 0) insertIdx = steps.size();
            steps.add(insertIdx, newStep);
            addedAny = true;
            log.info("[StepPreparator] Auto-added prerequisite step: stepId={}, intent={}, field={}, condition='{}'",
                newStep.getStepId(), providerIntent, fieldName, condition);

            // Wire the new prerequisite step as a dependency of the conditional step(s)
            String newStepId = newStep.getStepId();
            for (OrchestrationStep s : steps) {
                if (s.getStepId().equals(newStepId)) continue; // skip self
                if (condition.equals(s.getCondition())) {
                    String existingDeps = s.getDependsOnStepIds();
                    if (existingDeps == null || existingDeps.isEmpty()) {
                        s.setDependsOnStepIds(newStepId);
                    } else if (!existingDeps.contains(newStepId)) {
                        s.setDependsOnStepIds(existingDeps + "," + newStepId);
                    }
                    log.info("[StepPreparator] Wired dependency: conditional stepId={} now dependsOn={}",
                        s.getStepId(), s.getDependsOnStepIds());
                }
            }
        }

        // Re-index all steps to maintain contiguous indices
        if (addedAny) {
            for (int i = 0; i < steps.size(); i++) {
                steps.get(i).setIndex(i);
            }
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

    /**
     * Normalize dependsOnStepIds from planner output to stepId format.
     * Planner may output numeric indices ("0", "1") or stepId format ("s-0", "s-1").
     * Always normalize to stepId format so findStepById() can match.
     *
     * Examples: "0" → "s-0", "1,2" → "s-1,s-2", "s-0,s-1" → "s-0,s-1" (idempotent)
     */
    private String normalizeDependsOnStepIds(String dependsOn) {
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

    // ==================== L1 Context Adoption (Step-Level) ====================

    /**
     * Step级L1上下文领养 — step执行前，collect该domain的L1上下文，传递L1 threadId实现resume
     *
     * <p>核心设计：L2 不感知调用者是 L1 还是 L2GraphTool，所以 L1 的 checkpoint 可以被 L2GraphTool resume。
     *
     * <p>三件事：
     * <ol>
     *   <li>enrichedInput: 将L1上下文拼入rewrittenInput（保留原有逻辑）</li>
     *   <li>threadId传递: 将L1的threadId设置到step.l2ThreadId + L2_STEP_THREAD_MAP，让L2GraphTool resume而非new</li>
     *   <li>不abort checkpoint: 不调releaseL1Resources()，保留L2 checkpoint供resume。L1的activeAgent自然过期，编排期间L1不会被调用</li>
     * </ol>
     *
     * @param state           当前OverAllState
     * @param sessionId       session ID
     * @param stepDomain      当前step的domain（如"WEALTH"）
     * @param step            当前OrchestrationStep（需要设置l2ThreadId）
     * @param rewrittenInput  PlannerAgent生成的初步rewrittenInput
     * @param updates         状态更新Map（需要写入L2_STEP_THREAD_MAP）
     * @return enriched rewrittenInput（可能等于原rewrittenInput）
     */
    private String enrichWithL1Context(OverAllState state, String sessionId, String stepDomain,
                                        OrchestrationStep step, String rewrittenInput,
                                        Map<String, Object> updates) {
        if (sessionId == null || sessionId.isEmpty() || stepDomain == null || stepDomain.isEmpty()) {
            return rewrittenInput;
        }

        // L1上下文领养（如有）
        try {
            DomainHandler handler = domainServiceRegistry.getHandler(stepDomain);
            if (handler != null) {
                L1ContextSnapshot snapshot = handler.collectL1Context(sessionId);
                if (snapshot != null && !snapshot.isEmpty()) {
                    // === 1. enrichedInput: 保留原有的文本拼装逻辑 ===
                    StringBuilder enriched = new StringBuilder(rewrittenInput);
                    enriched.append("\n\n【L1上下文 — 请将以下信息与上方任务合并改写后再执行】");

                    String l1ThreadId = null; // 只领养与step intent匹配的threadId

                    for (L1ContextSnapshot.ActiveContext ac : snapshot.activeContexts()) {
                        enriched.append("\n- 域: ").append(ac.domain())
                                .append(", 意图: ").append(ac.intent());
                        // 用户交互历史
                        if (ac.userMessages() != null && !ac.userMessages().isEmpty()) {
                            enriched.append(", 用户输入: ");
                            for (String msg : ac.userMessages()) {
                                enriched.append("\"").append(msg).append("\" ");
                            }
                        }
                        // 中断时的提问
                        if (ac.lastQuestion() != null && !ac.lastQuestion().isEmpty()) {
                            enriched.append(", 中断提问: \"").append(ac.lastQuestion()).append("\"");
                        }
                        // 只领养与step intent匹配的threadId — 不同intent的checkpoint属于不同子图，不能cross-resume
                        if (l1ThreadId == null && ac.threadId() != null && !ac.threadId().isEmpty()
                                && ac.intent() != null && ac.intent().equals(step.getIntent())) {
                            l1ThreadId = ac.threadId();
                        }
                    }
                    for (L1ContextSnapshot.SuspendedContext sc : snapshot.suspendedContexts()) {
                        enriched.append("\n- 域: ").append(sc.domain())
                                .append(", 挂起意图: ").append(sc.intent());
                    }

                    // === 2. threadId传递: 设置step.l2ThreadId + L2_STEP_THREAD_MAP ===
                    if (l1ThreadId != null && step != null) {
                        step.setL2ThreadId(l1ThreadId);
                        log.info("[StepPreparator] L1 threadId inherited: stepId={}, l2ThreadId={}", step.getStepId(), l1ThreadId);

                        // 写入L2_STEP_THREAD_MAP，让L2GraphTool能通过stepThreadMap找到threadId
                        @SuppressWarnings("unchecked")
                        Map<String, String> stepThreadMap = (Map<String, String>) updates.getOrDefault(
                            OrchestrationStateKeys.L2_STEP_THREAD_MAP,
                            state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(new LinkedHashMap<>()));
                        if (!(stepThreadMap instanceof LinkedHashMap)) {
                            // 防止不可变map
                            Map<String, String> mutable = new LinkedHashMap<>(stepThreadMap);
                            stepThreadMap = mutable;
                        }
                        stepThreadMap.put(step.getStepId(), l1ThreadId);
                        updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                        log.info("[StepPreparator] L1 threadId written to L2_STEP_THREAD_MAP: stepId={} → threadId={}", step.getStepId(), l1ThreadId);
                    }

                    // === 3. Release L1 ownership — clear ActiveAgentInfo so domain no longer claims ownership ===
                    // L2 checkpoint is preserved so L2GraphTool can resume it.
                    // For cancel scenarios, L2GraphTool will set _cancelSignal to let L2 subgraph cancel cleanly,
                    // then GES auto-clears checkpoint on completion.
                    List<String> adoptedIntents = snapshot.activeContexts().stream()
                        .map(L1ContextSnapshot.ActiveContext::intent)
                        .toList();
                    handler.releaseL1Resources(sessionId, adoptedIntents);

                    log.info("[StepPreparator] L1 context adopted (resume mode): domain={}, adoptedIntents={}, l1ThreadId={}, ActiveAgentInfo released (checkpoint preserved)",
                        stepDomain, adoptedIntents, l1ThreadId);
                    log.debug("[StepPreparator] enrichWithL1Context: domain={}, rewrittenInput=[{}], enrichedResult=[{}]", stepDomain, rewrittenInput, enriched);

                    return enriched.toString();
                }
            }
        } catch (Exception e) {
            log.warn("[StepPreparator] L1 context adoption failed for domain={}: {}", stepDomain, e.getMessage());
        }

        return rewrittenInput;
    }

    // ==================== Cancel L1 Intent Processing ====================

    /**
     * Process cancelled L1 intents — set cancelSignal=true on matching steps + release L1 ActiveAgentInfo.
     *
     * <p>Called once from prepareStep() after plan parsing. Clears CANCELLED_L1_INTENTS from state
     * after processing to ensure idempotency.
     *
     * <p>Design: steps with cancelSignal=true stay PENDING (not CANCELLED), so L2GraphTool
     * can execute the cancel flow: detect cancelSignal → call GES.cancelGraph() →
     * inject _cancelSignal=true into L2 subgraph → subgraph's cancelAwareExtractParams/cancelAwareAsk
     * detects it → routes to cancelExecution → clean termination → GES auto-clears checkpoint.
     *
     * <p>Unified operation: same releaseL1Resources for both cancel and answer scenarios —
     * clear ActiveAgentInfo, preserve L2 checkpoint (GES handles cleanup).
     */
    private void processCancelledL1Intents(OverAllState state, List<Map<String, String>> cancelledL1Raw,
                                            List<?> stepsRaw, Map<String, Object> updates) {
        String sessionId = state.value(OrchestrationStateKeys.SESSION_ID, "");

        // Collect cancelled intent names and group by domain
        List<String> cancelledIntentNames = new ArrayList<>();
        Map<String, List<String>> domainToCancelledIntents = new LinkedHashMap<>();

        for (Map<String, String> ci : cancelledL1Raw) {
            String intent = ci.get("intent");
            String domain = ci.get("domain");
            String threadId = ci.get("threadId");
            if (intent != null && !intent.isEmpty()) {
                cancelledIntentNames.add(intent);
                domainToCancelledIntents.computeIfAbsent(domain, k -> new ArrayList<>()).add(intent);
            }
        }

        // 1. Set cancelSignal=true on matching steps + set l2ThreadId from cancelled L1 data
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) stepsRaw;
        for (OrchestrationStep step : StepFinder.stream(stepsObj).toList()) {
            if (cancelledIntentNames.contains(step.getIntent())
                    && step.getStatus() != StepStatus.COMPLETED
                    && step.getStatus() != StepStatus.SKIPPED) {
                step.setCancelSignal(true);
                step.setRewrittenInput("用户取消该操作");
                // Set l2ThreadId from cancelled L1 data so L2GraphTool can find the checkpoint to cancel
                for (Map<String, String> ci : cancelledL1Raw) {
                    if (step.getIntent().equals(ci.get("intent")) && ci.get("threadId") != null) {
                        step.setL2ThreadId(ci.get("threadId"));
                        // Also write to L2_STEP_THREAD_MAP
                        @SuppressWarnings("unchecked")
                        Map<String, String> stepThreadMap = (Map<String, String>) updates.getOrDefault(
                            OrchestrationStateKeys.L2_STEP_THREAD_MAP,
                            state.value(OrchestrationStateKeys.L2_STEP_THREAD_MAP).orElse(new LinkedHashMap<>()));
                        if (!(stepThreadMap instanceof LinkedHashMap)) {
                            stepThreadMap = new LinkedHashMap<>(stepThreadMap);
                        }
                        stepThreadMap.put(step.getStepId(), ci.get("threadId"));
                        updates.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, stepThreadMap);
                        break;
                    }
                }
                log.info("[StepPreparator] Set cancelSignal on step: stepId={}, intent={}, l2ThreadId={}",
                    step.getStepId(), step.getIntent(), step.getL2ThreadId());
            }
        }

        // 2. Release L1 ActiveAgentInfo for cancelled intents (clear info, preserve checkpoint)
        for (Map.Entry<String, List<String>> entry : domainToCancelledIntents.entrySet()) {
            String domain = entry.getKey();
            List<String> intents = entry.getValue();
            try {
                DomainHandler handler = domainServiceRegistry.getHandler(domain);
                if (handler != null) {
                    handler.releaseL1Resources(sessionId, intents);
                    log.info("[StepPreparator] Released L1 ActiveAgentInfo for cancelled intents: domain={}, intents={}",
                        domain, intents);
                }
            } catch (Exception e) {
                log.warn("[StepPreparator] Failed to release L1 resources for domain={}: {}", domain, e.getMessage());
            }
        }

        log.info("[StepPreparator] Processed {} cancelled L1 intents (cancelSignal set, ActiveAgentInfo released)",
            cancelledL1Raw.size());
    }

    // ==================== Helpers ====================

    private String describeStep(OrchestrationStep step) {
        return step.getIntent() + "→" + step.getDescription();
    }

    /**
     * Inject conversation history from Memory for interrupted step resume.
     * When a step was INTERRUPTED (asked user a question), and now resumes with
     * the user's answer, the ReactAgent needs to see what was previously asked
     * so it doesn't repeat the same question.
     *
     * Uses MemorySessionStateStoreAdapter.formatRecentItems() which includes
     * user messages, assistant messages, agent responses, and agent_summary records.
     */
    private String enrichWithMemoryHistory(String sessionId, String input) {
        if (sessionId == null || sessionId.isEmpty()) return input;
        try {
            String conversationHistory = globalSessionStore.formatRecentItems(sessionId, orchMaxMessages);
            if (conversationHistory != null && !conversationHistory.isEmpty()
                    && !"(无历史对话)".equals(conversationHistory)) {
                StringBuilder enriched = new StringBuilder(input);
                enriched.append("\n\n【对话历史摘要 — 请基于以下历史继续执行，不要重复已问过的问题】\n");
                enriched.append(conversationHistory);
                log.info("[StepPreparator] enrichWithMemoryHistory: sessionId={}, historyLen={}",
                    sessionId, conversationHistory.length());
                return enriched.toString();
            }
        } catch (Exception e) {
            log.warn("[StepPreparator] Memory history injection failed for sessionId={}: {}", sessionId, e.getMessage());
        }
        return input;
    }

    private String describeNextStep(List<?> steps, OrchestrationStep current) {
        int nextIdx = current.getIndex() + 1;
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) steps;
        OrchestrationStep next = StepFinder.findAtIndex(stepsObj, nextIdx).orElse(null);
        if (next != null) {
            return next.getIntent() + "→" + next.getDescription();
        }
        return "无（最后一步）";
    }

    /**
     * Enrich rewrittenInput with structured summaries from completed prior steps.
     * Uses STEP_RESULTS (written by conditionCheckNode from STEP_SUMMARIES) to provide
     * clean, structured context for the current step's ReactAgent.
     * Only includes stepId-keyed summaries — not outputKey duplicates used for condition evaluation.
     */
    private String enrichWithPriorStepResults(OverAllState state, OrchestrationStep currentStep, String rewrittenInput) {
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (stepResults.isEmpty()) return rewrittenInput;

        List<String> priorSummaries = new ArrayList<>();
        for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
            String key = entry.getKey();
            // Skip _text variants (condition evaluation duplicates) and non-stepId keys
            if (key.endsWith("_text")) continue;
            Object val = entry.getValue();
            if (val == null) continue;
            String summaryText = val instanceof String s ? s : val.toString();
            if (summaryText.isEmpty()) continue;
            // Only include stepId-keyed entries (structured summaries from STEP_SUMMARIES)
            if (key.startsWith("s-")) {
                priorSummaries.add(key + ": " + summaryText);
            }
        }

        if (priorSummaries.isEmpty()) return rewrittenInput;

        StringBuilder enriched = new StringBuilder(rewrittenInput);
        if (currentStep.getStepType() == StepType.SKILL) {
            enriched.append("\n\n【前序步骤已完成的数据 — ⚠️ 请直接使用以下数据分析，禁止调用任何L2工具重复查询相同数据】");
        } else {
            enriched.append("\n\n【前序步骤结果 — 当前步骤的输入可能引用了以下结果中的数据（如'余额的一半'引用'可用余额'，'剩余的钱'引用'可用余额'等），你必须根据以下结果将输入中的指代解析为具体数值后再调用工具】");
        }
        for (String s : priorSummaries) {
            enriched.append("\n- ").append(s);
        }
        log.info("[StepPreparator] enrichWithPriorStepResults: stepId={}, priorSummaries={}, isSkill={}",
            currentStep.getStepId(), priorSummaries.size(), currentStep.getStepType() == StepType.SKILL);
        return enriched.toString();
    }

    /**
     * Enrich rewrittenInput with context from COMPLETED steps of the same intent.
     * When a new INSERT step's content references a previous step ("再转1000"),
     * the L2 agent needs to see the full context from the completed step
     * (e.g., "我妈" as the recipient).
     *
     * Only appends context if the current step is not COMPLETED and has a
     * matching COMPLETED step in the step list.
     */
    private String enrichWithCompletedStepContext(List<?> steps, OrchestrationStep currentStep, String rewrittenInput) {
        if (steps == null || currentStep == null || currentStep.getIntent() == null) {
            return rewrittenInput;
        }
        if (currentStep.getStatus() == StepStatus.COMPLETED) {
            return rewrittenInput;
        }

        // Find COMPLETED steps with same intent
        List<String> completedInputs = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Object> stepsObj = (List<Object>) steps;
        for (OrchestrationStep s : StepFinder.stream(stepsObj).toList()) {
            if (s.getStepId().equals(currentStep.getStepId())) continue; // skip self
            if (currentStep.getIntent().equals(s.getIntent())
                    && s.getStatus() == StepStatus.COMPLETED
                    && s.getRewrittenInput() != null && !s.getRewrittenInput().isEmpty()) {
                completedInputs.add(s.getRewrittenInput());
            }
        }

        if (completedInputs.isEmpty()) {
            return rewrittenInput;
        }

        StringBuilder enriched = new StringBuilder(rewrittenInput);
        enriched.append("\n\n【同意图已完成步骤上下文 — 请结合以下信息消除歧义后执行】");
        for (int i = 0; i < completedInputs.size(); i++) {
            enriched.append("\n- 已完成步骤").append(i + 1).append(": ").append(completedInputs.get(i));
        }
        log.debug("[StepPreparator] enrichWithCompletedStepContext: intent={}, rewrittenInput=[{}], completedSteps={}",
            currentStep.getIntent(), rewrittenInput, completedInputs.size());
        return enriched.toString();
    }
}
