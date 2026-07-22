package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.domain.L1ContextSnapshot;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;

import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import com.mobileagent.app.orchestration.model.StepType;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Step input enrichment — extracted from {@link StepPreparator}.
 *
 * <p>Responsible for augmenting a step's rewrittenInput with contextual information
 * before it is handed to the ReactAgent:
 * <ul>
 *   <li>L1 context adoption (threadId transfer + L2_STEP_THREAD_MAP write)</li>
 *   <li>Memory conversation history injection for interrupted step resume</li>
 *   <li>Structured summaries from completed prior steps (STEP_RESULTS)</li>
 *   <li>Same-intent completed step context (cross-step context inheritance)</li>
 *   <li>SKILL.md fullContent prompt augmentation (SkillPromptAugment)</li>
 * </ul>
 *
 * <p>All methods preserve EXACT same logic as the original StepPreparator implementation —
 * zero behavioral changes. Only the log prefix changed from {@code [StepPreparator]} to
 * {@code [StepInputEnricher]}.
 *
 * <h3>Side Effects</h3>
 * <p>{@link #enrichWithL1Context} writes to the passed-in {@code updates} Map
 * (L2_STEP_THREAD_MAP). This is intentional and consistent with the original design —
 * the enricher mutates the updates map for threadId transfer.
 */
@Slf4j
@Component
public class StepInputEnricher {

    private final DomainServiceRegistry domainServiceRegistry;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final int orchMaxMessages;
    private final SubGraphProperties routingProps;
    private final Map<String, SkillRegistry> domainSkillRegistries;

    /** 缓存 intent → skillName 映射，SKILL 类型步骤用 read_skill 加载。
     *  final + 构造器初始化 — 线程安全（Spring 单例安全发布后只读）。 */
    private final Map<String, String> intentSkillNameCache;

    public StepInputEnricher(DomainServiceRegistry domainServiceRegistry,
                             MemorySessionStateStoreAdapter globalSessionStore,
                             OrchestrationProperties orchestrationProperties,
                             SubGraphProperties routingProps,
                             Map<String, SkillRegistry> domainSkillRegistries) {
        this.domainServiceRegistry = domainServiceRegistry;
        this.globalSessionStore = globalSessionStore;
        this.orchMaxMessages = orchestrationProperties.getGlobal().getOrchMaxMessages();
        this.routingProps = routingProps;
        this.domainSkillRegistries = domainSkillRegistries != null ? domainSkillRegistries : Map.of();

        // Eagerly initialize intentSkillNameCache from routingProps — thread-safe (final, never mutated)
        Map<String, String> cache = new HashMap<>();
        for (SubGraphProperties.SubGraphConfigProps props : routingProps.getIntents()) {
            if (props.getName() != null && props.getSkillName() != null) {
                cache.put(props.getName(), props.getSkillName());
            }
        }
        this.intentSkillNameCache = cache;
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
     * <p><b>Side effect:</b> writes {@code L2_STEP_THREAD_MAP} into the passed-in {@code updates} Map.
     *
     * @param state           当前OverAllState
     * @param sessionId       session ID
     * @param stepDomain      当前step的domain（如"WEALTH"）
     * @param step            当前OrchestrationStep（需要设置l2ThreadId）
     * @param rewrittenInput  PlannerAgent生成的初步rewrittenInput
     * @param updates         状态更新Map（需要写入L2_STEP_THREAD_MAP）
     * @return enriched rewrittenInput（可能等于原rewrittenInput）
     */
    public String enrichWithL1Context(OverAllState state, String sessionId, String stepDomain,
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
                    if (l1ThreadId != null) {
                        step.setL2ThreadId(l1ThreadId);
                        log.info("[StepInputEnricher] L1 threadId inherited: stepId={}, l2ThreadId={}", step.getStepId(), l1ThreadId);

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
                        log.info("[StepInputEnricher] L1 threadId written to L2_STEP_THREAD_MAP: stepId={} → threadId={}", step.getStepId(), l1ThreadId);
                    }

                    // === 3. Release L1 ownership — clear ActiveAgentInfo so domain no longer claims ownership ===
                    // L2 checkpoint is preserved so L2GraphTool can resume it.
                    // For cancel scenarios, L2GraphTool will set _cancelSignal to let L2 subgraph cancel cleanly,
                    // then GES auto-clears checkpoint on completion.
                    List<String> adoptedIntents = snapshot.activeContexts().stream()
                        .map(L1ContextSnapshot.ActiveContext::intent)
                        .toList();
                    handler.releaseL1Resources(sessionId, adoptedIntents);

                    log.info("[StepInputEnricher] L1 context adopted (resume mode): domain={}, adoptedIntents={}, l1ThreadId={}, ActiveAgentInfo released (checkpoint preserved)",
                        stepDomain, adoptedIntents, l1ThreadId);
                    log.debug("[StepInputEnricher] enrichWithL1Context: domain={}, rewrittenInput=[{}], enrichedResult=[{}]", stepDomain, rewrittenInput, enriched);

                    return enriched.toString();
                }
            }
        } catch (Exception e) {
            log.warn("[StepInputEnricher] L1 context adoption failed for domain={}: {}", stepDomain, e.getMessage());
        }

        return rewrittenInput;
    }

    // ==================== Memory History Injection ====================

    /**
     * Inject conversation history from Memory for interrupted step resume.
     * When a step was INTERRUPTED (asked user a question), and now resumes with
     * the user's answer, the ReactAgent needs to see what was previously asked
     * so it doesn't repeat the same question.
     *
     * Uses MemorySessionStateStoreAdapter.formatRecentItems() which includes
     * user messages, assistant messages, agent responses, and agent_summary records.
     */
    public String enrichWithMemoryHistory(String sessionId, String input) {
        if (sessionId == null || sessionId.isEmpty()) return input;
        try {
            String conversationHistory = globalSessionStore.formatRecentItems(sessionId, orchMaxMessages);
            if (conversationHistory != null && !conversationHistory.isEmpty()
                    && !"(无历史对话)".equals(conversationHistory)) {
                StringBuilder enriched = new StringBuilder(input);
                enriched.append("\n\n【对话历史摘要 — 请基于以下历史继续执行，不要重复已问过的问题】\n");
                enriched.append(conversationHistory);
                log.info("[StepInputEnricher] enrichWithMemoryHistory: sessionId={}, historyLen={}",
                    sessionId, conversationHistory.length());
                return enriched.toString();
            }
        } catch (Exception e) {
            log.warn("[StepInputEnricher] Memory history injection failed for sessionId={}: {}", sessionId, e.getMessage());
        }
        return input;
    }

    // ==================== Prior Step Results ====================

    /**
     * Enrich rewrittenInput with structured summaries from completed prior steps.
     * Uses STEP_RESULTS (written by conditionCheckNode from STEP_SUMMARIES) to provide
     * clean, structured context for the current step's ReactAgent.
     * Only includes stepId-keyed summaries — not outputKey duplicates used for condition evaluation.
     */
    public String enrichWithPriorStepResults(OverAllState state, OrchestrationStep currentStep, String rewrittenInput) {
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (stepResults.isEmpty()) return rewrittenInput;

        List<String> priorSummaries = new ArrayList<>();
        for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
            String key = entry.getKey();
            // Skip _display variants (natural language) and non-stepId keys
            if (key.endsWith("_display")) continue;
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
        log.info("[StepInputEnricher] enrichWithPriorStepResults: stepId={}, priorSummaries={}, isSkill={}",
            currentStep.getStepId(), priorSummaries.size(), currentStep.getStepType() == StepType.SKILL);
        return enriched.toString();
    }

    // ==================== Completed Step Context ====================

    /**
     * Enrich rewrittenInput with context from COMPLETED steps of the same intent.
     * When a new INSERT step's content references a previous step ("再转1000"),
     * the L2 agent needs to see the full context from the completed step
     * (e.g., "我妈" as the recipient).
     *
     * Only appends context if the current step is not COMPLETED and has a
     * matching COMPLETED step in the step list.
     */
    public String enrichWithCompletedStepContext(List<?> steps, OrchestrationStep currentStep, String rewrittenInput) {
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
        for (OrchestrationStep s : com.mobileagent.app.orchestration.model.StepFinder.stream(stepsObj).toList()) {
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
        log.debug("[StepInputEnricher] enrichWithCompletedStepContext: intent={}, rewrittenInput=[{}], completedSteps={}",
            currentStep.getIntent(), rewrittenInput, completedInputs.size());
        return enriched.toString();
    }

    // ==================== SKILL Instruction Building ====================

    /**
     * Build SKILL prompt augmentation for a step.
     *
     * <p>Encapsulates the SkillPromptAugment logic:
     * <ul>
     *   <li>If SKILL.md fullContent is available → inject the full methodology directly
     *       (LLM does not need to call read_skill).</li>
     *   <li>Otherwise → fall back to read_skill instruction.</li>
     * </ul>
     *
     * @param state current OverAllState (used for hasPriorStepResults check in fallback path)
     * @param step  current OrchestrationStep
     * @return the skill instruction string to append to rewrittenInput,
     *         or {@code null} if the step is not a SKILL step (no augmentation needed)
     */
    public String buildSkillInstruction(OverAllState state, OrchestrationStep step) {
        if (step.getStepType() != StepType.SKILL) {
            return null;
        }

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
            log.info("[StepInputEnricher] Injected SKILL fullContent for stepId={}, intent={}, skillName={}, contentLen={}",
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
            log.info("[StepInputEnricher] SKILL fullContent not available, fallback to read_skill: stepId={}, intent={}, skillName={}",
                step.getStepId(), step.getIntent(), skillName);
        }
        return skillInstruction;
    }

    // ==================== Internal Helpers ====================

    /** 获取 SKILL 意图对应的 skill 名（如 WEALTH_PLANNING_REPORT → WEALTH_PLANNING_REPORT）*/
    String getSkillName(String intent) {
        return intentSkillNameCache.get(intent);
    }

    /**
     * 从 domainSkillRegistries 加载 SKILL.md 的 fullContent。
     * 优先用 getFullContent()，如果为空则调 loadFullContent() 从磁盘读取。
     */
    String loadSkillFullContent(String domain, String skillName) {
        SkillRegistry registry = domainSkillRegistries.get(domain);
        if (registry == null) {
            log.debug("[StepInputEnricher] No SkillRegistry for domain={}, cannot load skill={}", domain, skillName);
            return null;
        }
        try {
            var skillOpt = registry.get(skillName);
            if (skillOpt.isEmpty()) {
                log.debug("[StepInputEnricher] Skill '{}' not found in registry for domain={}", skillName, domain);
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
                log.info("[StepInputEnricher] Loaded skill fullContent from disk: domain={}, skill={}, len={}",
                    domain, skillName, content.length());
            }
            return content;
        } catch (Exception e) {
            log.warn("[StepInputEnricher] Failed to load skill fullContent: domain={}, skill={}, error={}",
                domain, skillName, e.getMessage());
            return null;
        }
    }

    /** 判断是否有前序步骤结果可用 */
    boolean hasPriorStepResults(OverAllState state) {
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (stepResults.isEmpty()) return false;
        return stepResults.keySet().stream().anyMatch(k -> k.startsWith("s-") && !k.endsWith("_display"));
    }

    // ==================== Enrichment Pipeline ====================

    /**
     * Build step boundary instruction — tells the LLM which step it's executing and constrains its behavior.
     */
    private String buildStepBoundary(OrchestrationStep step, int totalSteps) {
        return String.format(
            "\n\n【步骤边界】你是编排计划的第 %d/%d 步（stepId=%s, intent=%s）。\n" +
            "1. 只调用与意图 %s 匹配的工具，不要调用其他工具。\n" +
            "2. 完成本步骤任务后立即输出结果，不要继续追问或执行额外操作。\n" +
            "3. 不要试图完成其他步骤的工作。本步骤完成后系统会自动调度下一步。",
            step.getIndex() + 1, totalSteps, step.getStepId(), step.getIntent(), step.getIntent());
    }

    /**
     * Execute the standard enrichment pipeline for a step's rewritten input.
     * This is the shared sequence between normal step preparation and replan first-step preparation.
     *
     * <p>Pipeline: rewrittenInput fallback → step boundary (optional) → completed-step context →
     *           prior-step results → skill instruction → L1 context
     *
     * @param steps raw step list from state
     * @param step the step to enrich
     * @param initialInput pre-resolved rewrittenInput (caller resolves fallback + cancel override)
     * @param state current OverAllState
     * @param sessionId current session ID
     * @param updates mutable state updates map (for L1 context writes)
     * @param skipBoundary true to skip step boundary instruction (e.g., for cancel steps)
     * @return the fully enriched input string ready for agent consumption
     */
    public String executeEnrichmentPipeline(List<?> steps, OrchestrationStep step,
                                             String initialInput, OverAllState state, String sessionId,
                                             Map<String, Object> updates, boolean skipBoundary) {
        // 1. rewrittenInput with fallback to description
        String rewrittenInput = initialInput;
        if (rewrittenInput == null || rewrittenInput.isEmpty()) {
            rewrittenInput = step.getDescription();
        }

        // 2. Step boundary instruction (skip for cancel steps)
        if (!skipBoundary) {
            rewrittenInput = rewrittenInput + buildStepBoundary(step, steps.size());
        }

        // 3. Enrich with context from COMPLETED steps of same intent
        rewrittenInput = enrichWithCompletedStepContext(steps, step, rewrittenInput);

        // 4. Enrich with structured summaries from prior completed steps
        rewrittenInput = enrichWithPriorStepResults(state, step, rewrittenInput);

        // 5. SKILL intent → inject SKILL.md fullContent
        String skillInstruction = buildSkillInstruction(state, step);
        if (skillInstruction != null) {
            rewrittenInput = rewrittenInput + skillInstruction;
        }

        // 6. L1 context adoption
        return enrichWithL1Context(state, sessionId, step.getDomain(), step, rewrittenInput, updates);
    }
}
