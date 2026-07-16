package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.orchestration.StepResultSinkRegistry;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AskUserTool — Skill 步骤向用户提问的工具 (StateAwareToolCallback)
 *
 * <p>当 Skill 执行过程中需要用户输入（如"您的投资经验？"），
 * ReactAgent 调用此工具 → 写 WAITING_QUESTION 到编排图状态
 * → conditionCheckNode 检测到 → 标记步骤 INTERRUPTED → 等待用户回答
 *
 * <h3>与 L2GraphTool 的中断机制完全一致</h3>
 * <ul>
 *   <li>L2GraphTool: L2 子图 ask 节点 → 返回 INTERRUPTED → L2GraphTool.processOutput() 写 WAITING_QUESTION</li>
 *   <li>AskUserTool: ReactAgent 直接调用 → 写 WAITING_QUESTION</li>
 *   <li>conditionCheckNode 统一处理两种来源，不区分</li>
 * </ul>
 *
 * <h3>状态写入机制</h3>
 * <p>与 L2GraphTool 相同，通过 {@link ToolContextHelper#getStateForUpdate} 写入 WAITING_QUESTION。
 * L2GraphTool 已验证此机制能正确传播到编排图 OverAllState，conditionCheckNode 可读取。
 *
 * <h3>中断缓存</h3>
 * <p>防止 ReactAgent 在同一步骤上重复调用 ask_user 导致无限循环。
 * 与 L2GraphTool 的 interruptCache 机制一致：同步骤+同问题 → 返回缓存结果。
 *
 * <h3>恢复流程</h3>
 * <p>用户回答后，步骤从 INTERRUPTED 恢复为 RUNNING，
 * StepPreparator 的 enrichWithMemoryHistory() + waitingQuestion 注入对话历史摘要，
 * 确保 ReactAgent 知道之前问了什么，不会重复提问。
 */
@Slf4j
public class AskUserTool implements StateAwareToolCallback {

    private static final String DEFAULT_INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "question": {
              "type": "string",
              "description": "向用户提问的问题"
            }
          },
          "required": ["question"]
        }
        """;

    private static final String TOOL_NAME = "ask_user";
    private static final String TOOL_DESCRIPTION = "向用户提问以获取必要信息。当你需要用户输入才能继续执行时调用此工具。";

    private final ToolDefinition toolDefinition;
    private final AtomicReference<CompiledGraph> orchestrationGraphRef;
    private final StepResultSinkRegistry sinkRegistry;

    /** Cache: traceId:stepId → question, prevents ReactAgent infinite loop on INTERRUPTED steps.
     *  Input-aware: only hits when the SAME question is repeated (ReactAgent loop).
     *  Different question clears cache and executes normally. */
    private final ConcurrentHashMap<String, String> interruptCache = new ConcurrentHashMap<>();
    /** Cache: traceId:stepId → input that caused the interrupt, for input-aware cache hit */
    private final ConcurrentHashMap<String, String> interruptInputCache = new ConcurrentHashMap<>();

    public AskUserTool(AtomicReference<CompiledGraph> orchestrationGraphRef,
                       StepResultSinkRegistry sinkRegistry) {
        this.orchestrationGraphRef = orchestrationGraphRef;
        this.sinkRegistry = sinkRegistry;
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description(TOOL_DESCRIPTION)
            .inputSchema(DEFAULT_INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 1. Parse question from input
        String question = parseQuestion(toolInput);
        if (question == null || question.isEmpty()) {
            question = "请提供更多信息以继续操作";
        }

        String traceId = extractTraceId(toolContext);
        String currentStepId = readCurrentStepId(toolContext);
        log.info("[AskUserTool] Asking user: question={}, stepId={}, traceId={}", question, currentStepId, traceId);

        // 2. Interrupt cache check — same as L2GraphTool: prevent ReactAgent infinite loop
        String cacheKey = traceId + ":" + currentStepId;
        if (currentStepId != null && !currentStepId.isEmpty() && interruptCache.containsKey(cacheKey)) {
            String cachedInput = interruptInputCache.get(cacheKey);
            if (question.equals(cachedInput)) {
                // Same question — ReactAgent loop, return cached result without re-writing
                String cachedQuestion = interruptCache.get(cacheKey);
                log.info("[AskUserTool] Step already INTERRUPTED (same question, cached): stepId={}, question={}",
                    currentStepId, cachedQuestion);
                Map<String, Object> cachedExtraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
                if (cachedExtraState != null) {
                    cachedExtraState.put(OrchestrationStateKeys.WAITING_QUESTION, cachedQuestion);
                    cachedExtraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "SKILL_INTERRUPT");
                    cachedExtraState.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");
                    if (currentStepId != null && !currentStepId.isEmpty()) {
                        cachedExtraState.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStepId);
                    }
                }
                return "";
            } else {
                // Different question — clear cache and proceed normally
                log.info("[AskUserTool] Question changed for cached step, clearing cache: stepId={} cached='{}' new='{}'",
                    currentStepId, cachedInput, question);
                interruptCache.remove(cacheKey);
                interruptInputCache.remove(cacheKey);
            }
        }

        // 3. Write WAITING_QUESTION to orchestration graph state — same mechanism as L2GraphTool.processOutput()
        Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
        if (extraState != null) {
            extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);
            extraState.put(OrchestrationStateKeys.INTERRUPTION_REASON, "SKILL_INTERRUPT");
            extraState.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");

            // Write WAITING_STEP_ID — same as L2GraphTool, needed by conditionCheckNode
            if (currentStepId != null && !currentStepId.isEmpty()) {
                extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStepId);
            }

            log.info("[AskUserTool] Wrote WAITING_QUESTION to state: question={}, reason=SKILL_INTERRUPT, stepId={}",
                question, currentStepId);
        } else {
            log.warn("[AskUserTool] No extraState available — WAITING_QUESTION not written. Tool context may not support state updates.");
        }

        // 4. Update interrupt cache
        if (currentStepId != null && !currentStepId.isEmpty()) {
            interruptCache.put(cacheKey, question);
            interruptInputCache.put(cacheKey, question);
            log.info("[AskUserTool] Cached interrupt: key={}, question={}", cacheKey, question);
        }

        // 5. Return explicit stop signal for ReactAgent — tells the LLM to stop and wait
        return "INTERRUPT: 需要用户回答问题后才能继续。问题: " + question + "\n请停止当前执行，等待用户回答。";
    }

    // ==================== Helper Methods (same pattern as L2GraphTool) ====================

    /**
     * Read current stepId from orchestration graph state.
     * First tries WAITING_STEP_ID (set on interrupt), then falls back to
     * finding the step at CURRENT_STEP_INDEX.
     */
    private String readCurrentStepId(ToolContext toolContext) {
        if (orchestrationGraphRef == null || orchestrationGraphRef.get() == null) return null;
        try {
            String threadId = ToolContextHelper.getConfig(toolContext).flatMap(RunnableConfig::threadId).orElse(null);
            if (threadId == null || threadId.isEmpty()) return null;
            var snapshot = orchestrationGraphRef.get().getState(RunnableConfig.builder().threadId(threadId).build());
            if (snapshot == null || snapshot.state() == null) return null;
            var state = snapshot.state();

            // Priority 1: WAITING_STEP_ID (set when step interrupts)
            String waitingStepId = state.value(OrchestrationStateKeys.WAITING_STEP_ID, "");
            if (waitingStepId != null && !waitingStepId.isEmpty()) {
                // Cache cleanup: if the step is no longer INTERRUPTED (e.g., COMPLETED),
                // clear the interrupt cache entry for this step
                String cacheKey = threadId + ":" + waitingStepId;
                if (interruptCache.containsKey(cacheKey)) {
                    List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
                    StepStatus stepStatus = findStepStatus(steps, waitingStepId);
                    if (stepStatus == StepStatus.COMPLETED || stepStatus == StepStatus.CANCELLED
                            || stepStatus == StepStatus.SKIPPED) {
                        interruptCache.remove(cacheKey);
                        interruptInputCache.remove(cacheKey);
                        log.info("[AskUserTool] Cleared interrupt cache for completed step: key={}, status={}",
                            cacheKey, stepStatus);
                    }
                }
                return waitingStepId;
            }

            // Priority 2: Find step at CURRENT_STEP_INDEX
            int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
            if (currentIdx >= 0) {
                List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
                if (steps != null && currentIdx < steps.size()) {
                    Object stepObj = steps.get(currentIdx);
                    if (stepObj instanceof OrchestrationStep step) {
                        // Cache cleanup for CURRENT_STEP_INDEX path too
                        String cacheKey = threadId + ":" + step.getStepId();
                        if (interruptCache.containsKey(cacheKey)
                                && (step.getStatus() == StepStatus.COMPLETED
                                    || step.getStatus() == StepStatus.CANCELLED
                                    || step.getStatus() == StepStatus.SKIPPED)) {
                            interruptCache.remove(cacheKey);
                            interruptInputCache.remove(cacheKey);
                            log.info("[AskUserTool] Cleared interrupt cache for completed step: key={}, status={}",
                                cacheKey, step.getStatus());
                        }
                        return step.getStepId();
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[AskUserTool] Failed to read current stepId: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Find a step's status by stepId in the steps list.
     */
    private StepStatus findStepStatus(List<?> steps, String stepId) {
        if (steps == null || stepId == null) return null;
        for (Object obj : steps) {
            if (obj instanceof OrchestrationStep step && stepId.equals(step.getStepId())) {
                return step.getStatus();
            }
        }
        return null;
    }

    /**
     * Extract traceId (orchestration graph threadId) from ToolContext.
     * Same as L2GraphTool.extractTraceId().
     */
    private String extractTraceId(ToolContext toolContext) {
        if (toolContext == null) return "unknown";
        return ToolContextHelper.getConfig(toolContext).flatMap(RunnableConfig::threadId).orElse("no-thread");
    }

    private String parseQuestion(String toolInput) {
        if (toolInput == null || toolInput.isEmpty()) return null;

        // Try JSON parse
        if (toolInput.startsWith("{")) {
            try {
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                Map<String, Object> parsed = mapper.readValue(toolInput,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                Object question = parsed.get("question");
                if (question != null) return question.toString();
            } catch (Exception e) {
                log.debug("[AskUserTool] Non-JSON input, using as-is");
            }
        }

        // Fallback: use entire input as question
        return toolInput;
    }

    @Override
    public String toString() { return "AskUserTool{name='ask_user'}"; }
}
