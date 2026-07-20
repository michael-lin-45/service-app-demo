package com.mobileagent.app.orchestration;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.domain.DomainHandler;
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
 *   <li>SUSPENDED / 无状态 → 委派 {@link GraphRunner} 启动新编排</li>
 * </ul>
 */
@Slf4j
@Component
public class OrchestrationAgent implements DomainHandler {

    private final OrchestrationStateService stateService;
    private final WaitingUserDecomposer waitingUserDecomposer;
    private final GraphRunner graphRunner;

    public OrchestrationAgent(OrchestrationStateService stateService,
                               WaitingUserDecomposer waitingUserDecomposer,
                               GraphRunner graphRunner) {
        this.stateService = stateService;
        this.waitingUserDecomposer = waitingUserDecomposer;
        this.graphRunner = graphRunner;
    }

    @Override
    public Flux<StreamChunk> handle(String sessionId, String userInput) {
        OrchestrationStateService.OrchestrationState state = stateService.getOrCheckExpired(sessionId);

        if (state != null && state.getStatus() == OrchestrationStatus.EXECUTING) {
            log.info("[OrchestrationAgent.handle] Session={} EXECUTING, input dropped", sessionId);
            return Flux.just(StreamChunk.chunk("ORCHESTRATION", "当前步骤执行中，请稍候..."));
        }

        if (state != null && state.getStatus() == OrchestrationStatus.WAITING_USER) {
            log.info("[OrchestrationAgent.handle] Session={} WAITING_USER, decomposing input", sessionId);
            return waitingUserDecomposer.handle(sessionId, userInput, state);
        }

        // SUSPENDED or no state → start new orchestration
        if (state != null && state.getStatus() == OrchestrationStatus.SUSPENDED) {
            log.info("[OrchestrationAgent.handle] Session={} SUSPENDED, starting new orchestration", sessionId);
        }
        return graphRunner.startOrchestration(sessionId, userInput);
    }

    @Override
    public String getDomainName() {
        return "编排";
    }
}
