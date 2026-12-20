package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.impl.RedisSubGraphCheckpointSaver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 编排图CheckpointSaver配置 — 单例Bean，由 memory.storage.hot 控制存储后端
 *
 * <p>与 SubGraphCheckpointSaverConfig 的区别：
 * <ul>
 *   <li>本配置提供单例Bean — 编排图全局只有一个实例</li>
 *   <li>SubGraphCheckpointSaverConfig 提供工厂Bean — 每个L2子图需要独立实例</li>
 * </ul>
 *
 * <p>默认 IN_MEMORY (单实例开发)，改 memory.storage.hot=REDIS 重启即可切换到Redis (多实例/持久化)
 */
@Slf4j
@Configuration
public class OrchestrationCheckpointSaverConfig {

    @Bean("orchestrationCheckpointSaver")
    @ConditionalOnProperty(name = "memory.storage.hot", havingValue = "IN_MEMORY", matchIfMissing = true)
    public BaseCheckpointSaver inMemoryOrchestrationCheckpointSaver() {
        log.info("[OrchestrationCheckpointSaver] Using InMemory implementation (MemorySaver)");
        return new MemorySaver();
    }

    @Bean("orchestrationCheckpointSaver")
    @ConditionalOnProperty(name = "memory.storage.hot", havingValue = "REDIS")
    public BaseCheckpointSaver redisOrchestrationCheckpointSaver(RedisConnectionFactory connectionFactory,
                                                                  ObjectMapper objectMapper) {
        log.info("[OrchestrationCheckpointSaver] Using Redis implementation (RedisSubGraphCheckpointSaver)");
        StringRedisTemplate redisTemplate = new StringRedisTemplate();
        redisTemplate.setConnectionFactory(connectionFactory);
        redisTemplate.afterPropertiesSet();
        return new RedisSubGraphCheckpointSaver(redisTemplate, objectMapper);
    }
}
