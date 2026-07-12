package com.mobileagent.app.memory;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * KeyStrategyFactory 配置 — 将 factory 作为独立 Bean
 *
 * D8: DomainState keys 不再注册到 OverAllState (已迁移到 MemorySessionState.params)
 * 仅保留 L2 子图框架所需的公共 keys。
 */
@Slf4j
@Configuration
public class KeyStrategyFactoryConfig {

    @Bean
    public KeyStrategyFactory globalKeyStrategyFactory() {
        log.info("[KeyStrategyFactory] Created (D8: domain state keys removed, managed by MemorySessionState.params)");
        return createKeyStrategyFactory();
    }

    private KeyStrategyFactory createKeyStrategyFactory() {
        return () -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();

            // 公共 keys (L2 子图框架所需)
            strategies.put("messages", new AppendStrategy());
            strategies.put("_lastDomain", new ReplaceStrategy());
            strategies.put("_latestUserInput", new ReplaceStrategy());
            strategies.put("_question", new ReplaceStrategy());
            strategies.put("_paramName", new ReplaceStrategy());
            strategies.put("_outputContent", new ReplaceStrategy());
            strategies.put("_outputType", new ReplaceStrategy());
            strategies.put("_isFinal", new ReplaceStrategy());
            strategies.put("_cancelSignal", new ReplaceStrategy());
            strategies.put("_sessionId", new ReplaceStrategy());
            strategies.put("_summaryContent", new ReplaceStrategy());

            // Orchestration keys
            strategies.put(OrchestrationStateKeys.STEP_L2_STATUS, new ReplaceStrategy());

            // D8: DomainState keys 不再注册到 OverAllState — 已迁移到 MemorySessionState.params

            return strategies;
        };
    }
}
