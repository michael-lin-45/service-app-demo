package com.mobileagent.app.orchestration.hook;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * WaitingUserHook — ReactAgent 在 ORCH_STATUS=WAITING_USER 时强制终止循环
 *
 * <h3>解决的问题</h3>
 * <p>L2 步骤 INTERRUPT 后，ReactAgent 不知道该停下来，继续调 ask_user / 重调 L2 工具，形成死循环。
 * 本 hook 在 beforeModel 检测 WAITING_USER 状态，设置 jump_to=end 强制终止。
 *
 * <h3>路由机制（基于 ReactAgent.java 源码确认）</h3>
 * <pre>
 * TOOLS 执行 (L2GraphTool/AskUserTool 写 ORCH_STATUS=WAITING_USER)
 *   → makeToolsToModelEdge → 回到 loopEntryNode (= 第一个 beforeModel hook 节点)
 *   → beforeModel hook (本 hook) → 检测到 WAITING_USER → 设 jump_to=end
 *   → addHookEdge 路由: resolveJump(JumpTo.end, modelDestination=loopEntryNode,
 *     endDestination=exitNode, defaultDestination=_AGENT_MODEL_)
 *     → 返回 exitNode (= AFTER_AGENT hooks → __END__)
 *   → ReactAgent 终止（不多跑 MODEL，hook 节点直接路由到 exitNode）
 * </pre>
 *
 * <h3>为什么选 ModelHook + BEFORE_MODEL</h3>
 * <ul>
 *   <li>beforeModel 在每轮 MODEL 调用前执行，能检测到上一轮工具写入的 WAITING_USER</li>
 *   <li>canJumpTo() 返回 [JumpTo.end]，使 addHookEdge 生成条件边（检查 jump_to）</li>
 *   <li>当 hook 设 jump_to=JumpTo.end 时，条件边路由到 exitNode，不经过 _AGENT_MODEL_</li>
 * </ul>
 */
@Slf4j
@HookPositions({HookPosition.BEFORE_MODEL})
public class WaitingUserHook extends ModelHook {

    @Override
    public String getName() {
        return "WAITING_USER_CHECK";
    }

    @Override
    public List<JumpTo> canJumpTo() {
        return List.of(JumpTo.end);
    }

    @Override
    public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
        if (OrchestrationStatus.WAITING_USER.name().equals(orchStatus)) {
            String agentName = this.getAgentName();
            log.info("[WaitingUserHook] Agent='{}' detected ORCH_STATUS=WAITING_USER, setting jump_to=END to terminate ReactAgent loop", agentName);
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
