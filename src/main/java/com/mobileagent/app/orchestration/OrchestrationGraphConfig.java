package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.orchestration.listener.OrchestrationLifecycleListener;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.node.OrchestrationCondition;
import com.mobileagent.app.orchestration.node.OrchestrationSummary;
import com.mobileagent.app.orchestration.node.StepPreparator;
import com.mobileagent.app.orchestration.model.StepFinder;
import com.mobileagent.app.orchestration.model.StepStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.*;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 编排图配置 — 动态构建 StateGraph，零hardcode
 *
 * <h3>核心设计：yaml驱动，新增域零Java代码变更</h3>
 * <pre>
 * 新增域只需：
 * 1. 在 application.yml 的 orchestration.agents 添加 Agent 定义
 * 2. 在 application.yml 的 orchestration.routing.intents 添加路由映射
 * 3. 创建 XxxGraphConfig Bean（L2子图）
 * 4. 创建 OrchAgentConfig Bean（ReactAgent 注册）
 *
 * 本文件无需任何修改！
 * </pre>
 *
 * <h3>图结构</h3>
 * <pre>
 * START → planNode → executeStepNode → [domain_agent] → conditionCheckNode → ...
 *              ↓                              ↑                ↓
 *             END                    (dynamic from yaml)    replan → planNode
 *                                                          complete → summarizeNode → END
 *                                                          nextStep → executeStepNode
 * </pre>
 *
 * <h3>动态节点注册</h3>
 * <ul>
 *   <li>域Agent节点：遍历 {@code Map<String, ReactAgent> domainAgents}，每个entry注册一个节点</li>
 *   <li>意图路由映射：从 {@code domainToAgentMap} Bean 自动推导（orchestration.agents[].domain + .name）</li>
 *   <li>所有域Agent节点执行后统一流向 conditionCheckNode</li>
 * </ul>
 */
@Slf4j
@Configuration
public class OrchestrationGraphConfig {

    /**
     * 构建编排图 — 动态注册域Agent节点和路由映射
     *
     * @param stepPreparator     步骤准备器
     * @param condition          条件检查器
     * @param summary            摘要生成器
     * @param props              yaml配置属性
     * @param plannerAgent       规划Agent（@Qualifier指定）
     * @param summaryAgent       摘要Agent（@Qualifier指定）
     * @param domainAgents       域Agent映射 — key=agentName(来自yaml), value=ReactAgent实例
     * @param domainToAgentMap   domain→agentName路由映射 — 从 orchestration.agents[].domain 自动推导
     * @param lifecycleListener  生命周期监听器
     * @return 编译后的编排图
     */
    @Bean
    public CompiledGraph orchestrationGraph(
            StepPreparator stepPreparator,
            OrchestrationCondition condition,
            OrchestrationSummary summary,
            OrchestrationProperties props,
            @Qualifier("plannerAgent") ReactAgent plannerAgent,
            @Qualifier("summaryAgent") ReactAgent summaryAgent,
            Map<String, ReactAgent> domainAgents,
            Map<String, String> domainToAgentMap,
            OrchestrationLifecycleListener lifecycleListener,
            java.util.concurrent.atomic.AtomicReference<CompiledGraph> orchestrationGraphRef,
            @Qualifier("orchestrationCheckpointSaver") BaseCheckpointSaver checkpointSaver) throws GraphStateException {

        log.info("[OrchestrationGraphConfig] Starting graph construction with {} domain agents, {} domain routes",
            domainAgents != null ? domainAgents.size() : 0,
            domainToAgentMap != null ? domainToAgentMap.size() : 0);

        // ===== 1. KeyStrategy Factory =====
        KeyStrategyFactory keyStrategyFactory = createKeyStrategyFactory(props);

        StateGraph graph = new StateGraph("orchestration", keyStrategyFactory);

        // ===== 2. 固定控制节点 =====
        graph.addNode("planNode", plannerAgent.asNode(true, false));
        graph.addNode("planFailureNode", node_async(state -> {
            List<?> steps = (List<?>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            String source = (steps == null || steps.isEmpty()) ? "planNode (no plan)" : "executeStepNode (empty/invalid steps)";
            log.warn("[planFailureNode] Plan failure reached via: {}", source);
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.DONE.name());
            updates.put(OrchestrationStateKeys.ORCH_PLAN_FAILED, true);
            updates.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT, "抱歉，无法理解您的请求，请重新描述您的需求。");
            return updates;
        }));
        graph.addNode("executeStepNode", node_async(stepPreparator::prepareStep));
        graph.addNode("conditionCheckNode", node_async(condition::checkAndRoute));
        graph.addNode("waitUserNode", node_async(state -> Map.of())); // 等待用户输入的中断点
        graph.addNode("summarizeNode", summaryAgent.asNode(true, false));
        graph.addNode("prepareSummary", node_async(state -> {
            log.info("[prepareSummary] Preparing summary prompt with step results");

            // 从 STEP_RESULTS 收集步骤结果供诊断 — 不使用 _result 命名惯例扫描
            @SuppressWarnings("unchecked")
            Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
            for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith("s-") && !key.endsWith("_display")) {
                    String valStr = entry.getValue() != null ? entry.getValue().toString() : "null";
                    if (valStr.length() > 200) valStr = valStr.substring(0, 200) + "...";
                    log.debug("[prepareSummary] Step result {}: {}", key, valStr);
                }
            }

            // 调用 buildSummaryPrompt 生成包含步骤结果的 messages
            Map<String, Object> summaryUpdates = summary.buildSummaryPrompt(state);
            log.info("[prepareSummary] Injected summary prompt into messages ({} chars)",
                summaryUpdates.containsKey("messages") ? summaryUpdates.get("messages").toString().length() : 0);

            return summaryUpdates;
        }));

        // ===== 3. 动态域Agent节点 — 从 yaml 配置动态注册 =====
        Map<String, String> intentToAgentMap = new LinkedHashMap<>();

        if (domainAgents != null && !domainAgents.isEmpty()) {
            for (Map.Entry<String, ReactAgent> entry : domainAgents.entrySet()) {
                String agentName = entry.getKey();
                ReactAgent agent = entry.getValue();
                graph.addNode(agentName, agent.asNode(true, false));
                graph.addEdge(agentName, "conditionCheckNode");
                log.info("[OrchestrationGraphConfig] Registered dynamic agent node: {}", agentName);
            }
        } else {
            log.warn("[OrchestrationGraphConfig] No domain agents found! Graph will have no domain nodes.");
        }

        // ===== 4. 构建 domain→agent 路由映射 — 从 orchestration.agents[].domain 自动推导 =====
        if (domainToAgentMap != null && !domainToAgentMap.isEmpty()) {
            for (Map.Entry<String, String> entry : domainToAgentMap.entrySet()) {
                String domain = entry.getKey();      // e.g. "TRANSFER"
                String agentName = entry.getValue();  // e.g. "transfer_agent"
                if (domainAgents != null && domainAgents.containsKey(agentName)) {
                    intentToAgentMap.put(domain, agentName);
                    log.info("[OrchestrationGraphConfig] Registered domain routing: {} → {}", domain, agentName);
                } else {
                    log.warn("[OrchestrationGraphConfig] Domain '{}' maps to agent '{}' which is not in domainAgents! Skipping.",
                        domain, agentName);
                }
            }
        } else {
            log.warn("[OrchestrationGraphConfig] No domain→agent mapping! Domain routing will be empty.");
        }

        // ===== 5. 边定义 =====
        // START: REPLANNING → planNode (replan fallback), 有步骤→executeStepNode, 无步骤→planNode
        graph.addConditionalEdges(START,
            edge_async(state -> {
                String status = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
                if (OrchestrationStatus.REPLANNING.name().equals(status)) {
                    log.info("[OrchestrationGraphConfig] START routing: REPLANNING → planNode");
                    return "plan";
                }
                List<?> steps = state.value(OrchestrationStateKeys.STEPS, List.of());
                boolean hasSteps = steps != null && !steps.isEmpty();
                return hasSteps ? "execute" : "plan";
            }),
            Map.of("plan", "planNode", "execute", "executeStepNode"));

        graph.addConditionalEdges("planNode",
            edge_async(state -> {
                // Debug: 打印 orch_plan 的实际类型和内容
                Object planObj = state.value(OrchestrationStateKeys.ORCH_PLAN).orElse(null);
                String planText = extractPlanText(planObj);
                log.info("[OrchestrationGraphConfig] planNode routing: orch_plan type={}, textLen={}",
                    planObj != null ? planObj.getClass().getSimpleName() : "null",
                    planText != null ? planText.length() : 0);
                if (planText != null && planText.length() > 0) {
                    log.info("[OrchestrationGraphConfig] Planner output (first 2000): {}", truncate(planText, 2000));
                }

                // 检查 orch_plan（Planner 输出）—— STEPS 由 StepPreparator 在 executeStepNode 中从 orch_plan 解析
                boolean hasPlan = planText != null && !planText.isEmpty();
                log.info("[OrchestrationGraphConfig] planNode routing: hasPlan={} → {}",
                    hasPlan, hasPlan ? "execute" : "planFailure");
                return hasPlan ? "execute" : "planFailure";
            }),
            Map.of("execute", "executeStepNode", "planFailure", "planFailureNode"));

        graph.addEdge("planFailureNode", END);

        if (!intentToAgentMap.isEmpty()) {
            // 加入 planFailure 映射，防止 routeByIntent 返回空字符串时图崩溃
            Map<String, String> routingMap = new LinkedHashMap<>(intentToAgentMap);
            routingMap.put("planFailure", "planFailureNode");
            routingMap.put("rejectedStep", "conditionCheckNode");
            graph.addConditionalEdges("executeStepNode",
                edge_async(this::routeByIntent),
                routingMap);
        } else {
            log.warn("[OrchestrationGraphConfig] No domain routing available, executeStepNode → conditionCheckNode directly");
            graph.addEdge("executeStepNode", "conditionCheckNode");
        }

        graph.addConditionalEdges("conditionCheckNode",
            edge_async(this::routeAfterCondition),
            Map.of("nextStep", "executeStepNode",
                   "replan", "planNode",
                   "waitUser", "waitUserNode",
                   "complete", "prepareSummary",
                   "completeRejected", END));

        // waitUserNode → 条件路由: 简化为2路径 (decomposeByIntent refactor)
        //   answer → executeStepNode (恢复当前步骤)
        //   cancel → conditionCheckNode (CANCELLED步骤被跳过，找下一个)
        graph.addConditionalEdges("waitUserNode",
            edge_async(this::routeAfterWaitUser),
            Map.of("answer", "executeStepNode",
                   "cancel", "conditionCheckNode"));

        // prepareSummary → summarizeNode → END
        graph.addEdge("prepareSummary", "summarizeNode");
        graph.addEdge("summarizeNode", END);

        // ===== 6. 编译图 =====
        int recursionLimit = props != null && props.getGlobal() != null
            ? props.getGlobal().getRecursionLimit() : 50;

        GraphDefinitionRegistry.register(graph.getName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(CompileConfig.builder()
            .saverConfig(SaverConfig.builder().register(checkpointSaver).build())
            .withLifecycleListener(lifecycleListener)
            .withLifecycleListener(GraphTraceLifecycleListener.usingGlobalTelemetry(
                    graph.getName() != null ? graph.getName() : "orchestration"))
            .recursionLimit(recursionLimit)
            .interruptBefore("waitUserNode") // 暂停等待用户输入
            .build());

        log.info("[OrchestrationGraphConfig] CheckpointSaver type: {}", checkpointSaver.getClass().getSimpleName());
        log.info("[OrchestrationGraphConfig] Compiled orchestration graph: {} dynamic agent nodes, {} domain routes",
            domainAgents != null ? domainAgents.size() : 0,
            intentToAgentMap.size());

        // 设置共享引用 — L2GraphTool 可通过此引用读取编排图 state
        orchestrationGraphRef.set(compiled);

        return compiled;
    }

    // ==================== 路由函数 ====================

    private static String truncate(String s, int maxLen) {
        if (s == null) return "null";
        return s.length() > maxLen ? s.substring(0, maxLen) + "..." : s;
    }

    /** Extract text from orch_plan value — ReactAgent outputKey writes AssistantMessage, not String */
    private static String extractPlanText(Object planObj) {
        if (planObj == null) return null;
        if (planObj instanceof Message msg) return msg.getText();
        return planObj.toString();
    }

    /**
     * waitUserNode后的路由 — 简化为2路径 (decomposeByIntent refactor)
     *
     * <p>decomposeByIntent 在 OrchestrationAgent 中直接操作步骤状态（ANSWER/MERGE/INSERT/CANCEL等），
     * 图恢复时只需两条路径：
     * <ul>
     *   <li>answer → executeStepNode（恢复当前步骤执行）</li>
     *   <li>cancel → conditionCheckNode（CANCELLED步骤被findNextPendingStep跳过，找下一个）</li>
     * </ul>
     *
     * <p>NEW_INTENT 不再走 planNode 重规划 — decomposeByIntent 直接 INSERT 新步骤。
     * REPLAN 也在 OrchestrationAgent 中处理（设 ORCH_STATUS=REPLANNING → START边路由到planNode）。
     */
    private String routeAfterWaitUser(OverAllState state) {
        // Check if any non-COMPLETED steps were CANCELLED by decomposeByIntent
        // If CANCELLED steps exist → route to conditionCheckNode to find next step
        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
        boolean hasCancelled = !StepFinder.filterByStatus(steps, StepStatus.CANCELLED).isEmpty();

        if (hasCancelled) {
            log.info("[OrchestrationGraphConfig.routeAfterWaitUser] Cancelled steps detected → conditionCheckNode");
            return "cancel";
        }

        // Default: answer — resume current step execution
        log.info("[OrchestrationGraphConfig.routeAfterWaitUser] → answer (resume step execution)");
        return "answer";
    }

    /**
     * 按意图路由 — 动态，从当前步骤的 domain 字段读取
     *
     * <p>返回 domain 字符串（如 "TRANSFER"），通过 intentToAgentMap 映射到对应的 agent 节点名。
     * 这是动态路由的核心：不hardcode任何域名称，完全由 yaml 配置驱动。
     *
     * @param state 当前 OverAllState
     * @return 意图字符串，映射到 intentToAgentMap 中的 agent 节点名
     */
    private String routeByIntent(OverAllState state) {
        int currentIndex = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, 0);
        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS, List.of());

        if (currentIndex >= 0 && currentIndex < steps.size()) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, currentIndex).orElse(null);
            if (step != null) {
                if (step.getStatus() == StepStatus.REJECTED) {
                    return "rejectedStep";
                }
                String domain = step.getDomain(); // e.g. "TRANSFER" — maps via intentToAgentMap
                log.info("[OrchestrationGraphConfig.routeByIntent] Step index={}, domain={}", currentIndex, domain);
                return domain;
            }
        }

        // Fallback: 无法确定路由 — STEPS 为空或步骤索引越界
        // 这种情况在 PlannerAgent 输出无效 JSON / 空 steps 数组时出现
        log.warn("[OrchestrationGraphConfig.routeByIntent] Cannot determine route — no step at index {} (steps size={}), routing to planFailureNode",
            currentIndex, steps.size());
        return "planFailure";
    }

    /**
     * 条件检查后路由 — 决定下一步走向
     *
     * <p>路由逻辑（优先级从高到低）：
     * <ol>
     *   <li>WAITING_USER → waitUserNode（步骤中断等待用户输入）</li>
     *   <li>ORCH_STATUS=DONE → completeNode（所有步骤完成）</li>
     *   <li>AUTO_RESUME 信号或 INTERRUPTED 步骤 → nextStep（条件性回答自动恢复）</li>
     *   <li>还有 PENDING 步骤 → nextStep（继续执行）</li>
     *   <li>否则 → completeNode（无待执行步骤）</li>
     * </ol>
     *
     * @param state 当前 OverAllState
     * @return 路由目标：nextStep / waitUser / complete
     */
    private String routeAfterCondition(OverAllState state) {
        // 0. L2 子图 interrupt → 暂停等待用户输入
        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
        if (OrchestrationStatus.WAITING_USER.name().equals(orchStatus)) {
            log.info("[OrchestrationGraphConfig.routeAfterCondition] WAITING_USER → waitUserNode (interrupt)");
            return "waitUser";
        }

        // 0.5 REPLANNING → replan (CLARIFY 完成后触发 replan)
        if (OrchestrationStatus.REPLANNING.name().equals(orchStatus)) {
            log.info("[OrchestrationGraphConfig.routeAfterCondition] REPLANNING → planNode (CLARIFY replan)");
            return "replan";
        }

        // 1. DONE check — MUST be before AUTO_RESUME, because AUTO_RESUME_STEP_ID
        //    is never cleared and would cause stale routing to nextStep even when
        //    all steps are completed.
        if (OrchestrationStatus.DONE.name().equals(orchStatus)) {
            log.info("[OrchestrationGraphConfig.routeAfterCondition] Orchestration DONE → complete");
            return GraphRunner.hasRejectedBalanceStep(state) ? "completeRejected" : "complete";
        }

        // 1.5 Phase 2D: AUTO_RESUME — 条件性回答评估通过，自动恢复步骤（不暂停）
        String autoResumeStepId = state.value(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, "");
        if (autoResumeStepId != null && !autoResumeStepId.isEmpty()) {
            log.info("[OrchestrationGraphConfig.routeAfterCondition] AUTO_RESUME stepId={} → nextStep (auto-resume)", autoResumeStepId);
            return "nextStep";
        }

        // 2. Check pending steps
        @SuppressWarnings("unchecked")
        List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS, List.of());

        // 3.5 Resume INTERRUPTED step — conditionCheckNode popped an INTERRUPTED step and set EXECUTING.
        // Route to executeStepNode to resume it with the user's latest input.
        // L2GraphTool will resume the L2 subgraph — if input has the answer, step completes; if not, L2 interrupts again.
        int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
        if (currentIdx >= 0 && currentIdx < steps.size()) {
            OrchestrationStep step = StepFinder.findAtIndex(steps, currentIdx).orElse(null);
            if (step != null && step.getStatus() == StepStatus.INTERRUPTED) {
                log.info("[OrchestrationGraphConfig.routeAfterCondition] Current step INTERRUPTED → nextStep (resume with user input)");
                return "nextStep";
            }
        }

        // 4. Check pending steps
        boolean hasPending = StepFinder.stream(steps)
            .anyMatch(step -> step.getStatus() == StepStatus.PENDING || step.getStatus() == null);

        if (hasPending) {
            log.info("[OrchestrationGraphConfig.routeAfterCondition] Has pending steps → nextStep");
            return "nextStep";
        }

        log.info("[OrchestrationGraphConfig.routeAfterCondition] No pending steps → complete");
        return GraphRunner.hasRejectedBalanceStep(state) ? "completeRejected" : "complete";
    }

    // ==================== KeyStrategy Factory ====================

    /**
     * 创建 KeyStrategy 工厂 — 注册所有 OverAllState key 的合并策略
     *
     * <p>策略说明：
     * <ul>
     *   <li>ReplaceStrategy: messages — 每步设当前输入（单元素 List），不累积历史。历史上下文通过 enrichWithMemoryHistory 注入到输入文本</li>
     *   <li>ReplaceStrategy: 所有其他key — 新值覆盖旧值</li>
     * </ul>
     */
    private KeyStrategyFactory createKeyStrategyFactory(OrchestrationProperties props) {
        return () -> {
            Map<String, KeyStrategy> strategies = new LinkedHashMap<>();

            // 消息替换策略 — 11 个写入点全部写 List.of(new UserMessage(...)) 单元素列表，
            // 意图是"设置当前步骤输入"而非"追加历史"。ReplaceStrategy 对齐写入者意图。
            // 步骤结果存在 STEP_RESULTS/orch_plan 等专用 key，不依赖 messages 累积。
            strategies.put("messages", new ReplaceStrategy());

            // Session identity
            strategies.put(OrchestrationStateKeys.SESSION_ID, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.TURN_LOCALE, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.TURN_ID, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.PRODUCT_CODE, new ReplaceStrategy());

            // 核心编排状态
            strategies.put(OrchestrationStateKeys.STEPS, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.CURRENT_STEP_INDEX, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.STEP_RESULTS, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.STEP_PUBLIC_RESULTS, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.ORIGINAL_REQUEST, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.RAW_TURN_INPUT, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.REJECTED_BALANCE_TOOL_STEP, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.LATEST_USER_INPUT, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.ORCH_STATUS, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.WAITING_QUESTION, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.INTERRUPTION_REASON, new ReplaceStrategy());

            // 可观测性字段
            strategies.put(OrchestrationStateKeys.CURRENT_ACTION, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.NEXT_ACTION, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.STEP_STATUS, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.AGENT_PHASE, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.AGENT_NAME, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.CURRENT_TOOL_CALLS, new ReplaceStrategy());

            // L2 execution status
            strategies.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.LAST_BUSINESS_TYPE, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE, new ReplaceStrategy());

            // stepId → threadId 映射 + 续答归属 + 步骤级等待 + 图线程ID
            strategies.put(OrchestrationStateKeys.L2_STEP_THREAD_MAP, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.L2_STEP_RESUME_BINDING, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.WAITING_STEP_ID, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.GRAPH_THREAD_ID, new ReplaceStrategy());

            // 步骤级结构化摘要 (L2GraphTool writes, StepLifecycleManager reads)
            strategies.put(OrchestrationStateKeys.STEP_SUMMARIES, new ReplaceStrategy());

            // Phase 2D: 条件性回答自动恢复信号
            strategies.put(OrchestrationStateKeys.AUTO_RESUME_STEP_ID, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.AUTO_RESUME_ANSWER, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.CANCELLED_L1_INTENTS, new ReplaceStrategy());

            // ReactAgent outputKey — 必须注册否则 output 写入丢失
            strategies.put(OrchestrationStateKeys.ORCH_PLAN, new ReplaceStrategy());
            strategies.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT, new ReplaceStrategy());

            // chatAgent outputKey (clarify_result) — 必须注册否则 CLARIFY 步骤输出丢失
            strategies.put("clarify_result", new ReplaceStrategy());

            // 规划失败标记
            strategies.put(OrchestrationStateKeys.ORCH_PLAN_FAILED, new ReplaceStrategy());

            // 域 Agent output-key（wealth_result / transfer_result / bill_result / …）
            // 必须进 KeyStrategy，否则 ReactAgent 写入会被图丢掉，节点 after() 看起来和 before() 一样。
            if (props != null && props.getAgents() != null) {
                for (OrchestrationProperties.AgentDefinition def : props.getAgents()) {
                    if (def == null || def.getOutputKey() == null || def.getOutputKey().isBlank()) {
                        continue;
                    }
                    strategies.put(def.getOutputKey(), new ReplaceStrategy());
                }
            }

            GraphTraceLifecycleListener.registerGraphIoKeys(strategies.keySet());
            return strategies;
        };
    }
}
