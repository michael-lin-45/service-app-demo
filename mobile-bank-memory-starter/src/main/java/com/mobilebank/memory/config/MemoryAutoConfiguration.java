package com.mobilebank.memory.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.memory.MemoryRepository;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.compress.MessageCompressionStrategy;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.repository.InMemoryColdRepository;
import com.mobilebank.memory.repository.InMemoryHotRepository;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.session.SessionStateProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

@Configuration
@EnableConfigurationProperties(MemoryProperties.class)
public class MemoryAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MemoryAutoConfiguration.class);

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    // ==================== InMemory 热/冷存储 ====================

    @Bean("hotRepository")
    @ConditionalOnMissingBean(name = "hotRepository")
    @ConditionalOnProperty(prefix = "memory.storage", name = "hot", havingValue = "IN_MEMORY", matchIfMissing = true)
    public MemoryRepository inMemoryHotRepository(MemoryProperties properties) {
        log.info("[MemoryAutoConfiguration] Creating InMemoryHotRepository");
        return new InMemoryHotRepository(200);
    }

    @Bean("coldRepository")
    @ConditionalOnMissingBean(name = "coldRepository")
    public MemoryRepository coldRepository(MemoryProperties properties) {
        StorageType storageType = properties.getStorage().getCold();
        log.info("[MemoryAutoConfiguration] Creating ColdRepository with type: {}", storageType);
        // D6: SQLite cold storage removed — cold defaults to InMemory
        return new InMemoryColdRepository();
    }

    @Bean
    public MemoryStoreService memoryStoreService(@Qualifier("hotRepository") MemoryRepository hotRepository,
                                                   @Qualifier("coldRepository") MemoryRepository coldRepository) {
        log.info("[MemoryAutoConfiguration] Creating MemoryStoreService");
        return new MemoryStoreService(hotRepository, coldRepository);
    }

    @Bean
    @ConditionalOnMissingBean
    public SessionStateProvider<SessionStateInterface> defaultSessionStateProvider() {
        log.info("[MemoryAutoConfiguration] Creating default SessionStateProvider");
        return sessionId -> new MemorySessionState(sessionId);
    }

    @Bean
    @ConditionalOnMissingBean
    public MessageCompressionStrategy bankingCompressionStrategy(MemoryProperties properties) {
        String businessAgentLevel = properties.getCompression().getBusinessAgentLevel();
        log.info("[MemoryAutoConfiguration] Creating BankingCompressionStrategy, businessAgentLevel={}", businessAgentLevel);
        return new com.mobilebank.memory.compress.BankingCompressionStrategy(businessAgentLevel);
    }

    @Bean
    public MemorySessionManager<SessionStateInterface> memorySessionManager(
            MemoryStoreService memoryStoreService,
            MemoryProperties properties,
            SessionStateProvider<SessionStateInterface> sessionStateProvider,
            MessageCompressionStrategy messageCompressionStrategy) {
        log.info("[MemoryAutoConfiguration] Creating MemorySessionManager");
        return new MemorySessionManager<>(memoryStoreService, properties, messageCompressionStrategy, sessionStateProvider);
    }

    @Bean
    @ConditionalOnMissingBean(name = "levelPolicies")
    public Map<String, LevelSavePolicy> levelPolicies(MemoryProperties properties) {
        log.info("[MemoryAutoConfiguration] Creating LevelPolicies from configuration");
        return LevelSavePolicyFactory.createPolicies(properties);
    }

    // D6: ChatClientPersistAdvisor bean removed from auto-configuration
    // It will be created by the main project's configuration (ChatClientPersistAdvisor in Phase 2)
    // D13: SpringAiMemoryAdvisor + ChatMemoryAdvisor merged into ChatClientPersistAdvisor

    // ==================== Redis 热存储 (隔离 — Redisson 不在 classpath 时不加载) ====================

    /**
     * Redis 热存储配置 — 独立嵌套 @Configuration + @ConditionalOnClass
     *
     * 必须用嵌套类隔离: 如果 Redisson 不在 classpath,
     * Spring 不会加载此类, 避免 NoClassDefFoundError: org/redisson/api/RedissonClient
     */
    @Configuration
    @org.springframework.boot.autoconfigure.condition.ConditionalOnClass(name = "org.redisson.api.RedissonClient")
    public static class RedisHotRepositoryConfig {

        private static final Logger log = LoggerFactory.getLogger(RedisHotRepositoryConfig.class);

        @Autowired(required = false)
        private ObjectMapper objectMapper;

        @Bean("hotRepository")
        @ConditionalOnProperty(prefix = "memory.storage", name = "hot", havingValue = "REDIS")
        public MemoryRepository redisHotRepository(MemoryProperties properties,
                                                   org.redisson.api.RedissonClient redissonClient) {
            log.info("[MemoryAutoConfiguration] Creating RedisHotRepository");
            return new com.mobilebank.memory.repository.RedisHotRepository(
                    redissonClient, objectMapper != null ? objectMapper : new ObjectMapper(), 200);
        }
    }
}
