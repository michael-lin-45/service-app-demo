package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.OrchestrationStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 编排Agent — 多意图编排的入口点。
 *
 * <p>实现 {@link DomainHandler}，作为L0域路由的目标之一。
 * 精简后的职责仅限于：读取编排状态 → 按状态路由到对应的处理组件。
 * <ul>
 *   <li>EXECUTING → 丢弃输入，提示等待</li>
 *   <li>WAITING_USER → 委派 {@link WaitingUserDecomposer} 拆解输入并恢复图</li>
 *   <li>无状态 → 委派 {@link GraphRunner} 启动新编排</li>
 * </ul>
 *
 * <p>ORCH_STATUS 直接从图状态 OverAllState 读取（单一真源），不再使用外部状态缓存。
 * graphThreadId 从 SessionStateStore 读取（D1-persist: 吸收原 OrchestrationStateService）。
 */
@Slf4j
@Component
public class OrchestrationAgent implements DomainHandler {

    private final WaitingUserDecomposer waitingUserDecomposer;
    private final GraphRunner graphRunner;
    private final CompiledGraph orchestrationGraph;
    private final MemorySessionStateStoreAdapter globalSessionStore;

    public OrchestrationAgent(WaitingUserDecomposer waitingUserDecomposer,
                               GraphRunner graphRunner,
                               CompiledGraph orchestrationGraph,
                               MemorySessionStateStoreAdapter globalSessionStore) {
        this.waitingUserDecomposer = waitingUserDecomposer;
        this.graphRunner = graphRunner;
        this.orchestrationGraph = orchestrationGraph;
        this.globalSessionStore = globalSessionStore;
    }

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        String graphThreadId = globalSessionStore.getGraphThreadId(sessionId);

        // Read ORCH_STATUS from graph state (single source of truth)
        String orchStatus = globalSessionStore.readOrchStatus(sessionId, orchestrationGraph);

        if (OrchestrationStatus.EXECUTING.name().equals(orchStatus)) {
            log.info("[OrchestrationAgent.handle] Session={} EXECUTING, input dropped", sessionId);
            return Flux.just(StreamChunk.chunk("ORCHESTRATION", "当前步骤执行中，请稍候..."));
        }

        if (OrchestrationStatus.WAITING_USER.name().equals(orchStatus)) {
            log.info("[OrchestrationAgent.handle] Session={} WAITING_USER, decomposing input", sessionId);
            return waitingUserDecomposer.handle(sessionId, userInput, graphThreadId);
        }

        // No state or other status → start new orchestration
        return graphRunner.startOrchestration(sessionId, userInput);
    }

    @Override
    public String getDomainName() {
        return "编排";
    }
}
