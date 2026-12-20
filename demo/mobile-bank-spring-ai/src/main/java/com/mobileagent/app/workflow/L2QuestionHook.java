package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * L2QuestionHook — L2 子图内 ReactAgent 在 _question 非空时强制终止循环
 *
 * <h3>解决的问题</h3>
 * <p>当 L2 子图内的 ReactAgent 调用 {@link L2AskUserTool} 后，{@code _question} 被写入 L2 子图状态。
 * 但 ReactAgent 不知道该停下来，会继续调 {@code l2_ask_user} 或其他工具，形成死循环。
 * 本 hook 在 beforeModel 检测 {@code _question} 非空，设置 {@code jump_to=end} 强制终止。
 *
 * <h3>与编排层 WaitingUserHook 的区别</h3>
 * <ul>
 *   <li><b>WaitingUserHook</b>：检测编排层 {@code ORCH_STATUS=WAITING_USER}，终止编排层 ReactAgent 循环</li>
 *   <li><b>L2QuestionHook</b>：检测 L2 子图层 {@code _question} 非空，终止 L2 子图内 ReactAgent 循环</li>
 * </ul>
 * 两者在不同层（编排层 / L2 子图层）独立工作，互不干扰。
 *
 * <h3>路由机制（基于 ReactAgent.java 源码确认）</h3>
 * <pre>
 * TOOLS 执行 (L2AskUserTool 写 _question 到 L2 子图状态)
 *   → makeToolsToModelEdge → 回到 loopEntryNode (= 第一个 beforeModel hook 节点)
 *   → beforeModel hook (本 hook) → 检测到 _question 非空 → 设 jump_to=end
 *   → addHookEdge 路由: resolveJump(JumpTo.end, modelDestination=loopEntryNode,
 *     endDestination=exitNode, defaultDestination=_AGENT_MODEL_)
 *     → 返回 exitNode (= AFTER_AGENT hooks → __END__)
 *   → ReactAgent 终止（不多跑 MODEL，hook 节点直接路由到 exitNode）
 * </pre>
 *
 * <h3>为什么选 ModelHook + BEFORE_MODEL</h3>
 * <ul>
 *   <li>beforeModel 在每轮 MODEL 调用前执行，能检测到上一轮工具写入的 _question</li>
 *   <li>canJumpTo() 返回 [JumpTo.end]，使 addHookEdge 生成条件边（检查 jump_to）</li>
 *   <li>当 hook 设 jump_to=JumpTo.end 时，条件边路由到 exitNode，不经过 _AGENT_MODEL_</li>
 * </ul>
 *
 * <h3>中断传播</h3>
 * <p>ReactAgent 被 hook 终止后，L2 子图节点执行完毕。L2GraphTool.processOutput() 读取 L2 输出的
 * {@code _question}，转换为编排层 {@code WAITING_QUESTION}，conditionCheckNode 标记步骤 INTERRUPTED。
 * 本 hook 只负责终止 ReactAgent 循环，不参与编排层状态写入。
 */
@Slf4j
@HookPositions({HookPosition.BEFORE_MODEL})
public class L2QuestionHook extends ModelHook {

    private static final String QUESTION_KEY = "_question";
    private final String completionStateKey;

    public L2QuestionHook() { this(null); }

    /** Optional structured tool outcome; a successful completed phase must not ask the model to repeat it. */
    public L2QuestionHook(String completionStateKey) { this.completionStateKey = completionStateKey; }

    @Override
    public String getName() {
        return "L2_QUESTION_CHECK";
    }

    @Override
    public List<JumpTo> canJumpTo() {
        return List.of(JumpTo.end);
    }

    @Override
    public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
        if (completionStateKey != null && Boolean.TRUE.equals(state.value(completionStateKey).orElse(null))) {
            return CompletableFuture.completedFuture(Map.of("jump_to", JumpTo.end));
        }
        String question = state.value(QUESTION_KEY, "");
        if (question != null && !question.isEmpty()) {
            String agentName = this.getAgentName();
            log.info("[L2QuestionHook] Agent='{}' detected _question non-empty, " +
                "setting jump_to=END to terminate ReactAgent loop", agentName);
            return CompletableFuture.completedFuture(Map.of(
                "jump_to", JumpTo.end
            ));
        }
        return CompletableFuture.completedFuture(Map.of());
    }

    @Override
    public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
        return CompletableFuture.completedFuture(Map.of());
    }
}
