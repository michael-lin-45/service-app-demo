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

import java.io.IOException;
import java.nio.file.Path;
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
    @ConditionalOnProperty(prefix = "memory.storage", name = "cold", havingValue = "IN_MEMORY", matchIfMissing = true)
    public MemoryRepository inMemoryColdRepository(MemoryProperties properties) {
        log.info("[MemoryAutoConfiguration] Creating InMemoryColdRepository");
        return new InMemoryColdRepository();
    }

    @Bean
    public MemoryStoreService memoryStoreService(@Qualifier("hotRepository") MemoryRepository hotRepository,
                                                    @Qualifier("coldRepository") MemoryRepository coldRepository,
                                                    Map<String, LevelSavePolicy> levelPolicies,
                                                    MemoryProperties properties) {
        // cold 存储是否有持久化能力：由 storage.cold 配置决定
        StorageType coldType = properties.getStorage().getCold();
        boolean coldPersistent = coldType != null && coldType.isPersistent();
        log.info("[MemoryAutoConfiguration] Creating MemoryStoreService, coldPersistent={}", coldPersistent);
        return new MemoryStoreService(hotRepository, coldRepository, levelPolicies, coldPersistent);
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

    // ==================== Advisor 模式 (memory.strategy.active=advisor 时激活) ====================

    /**
     * MemoryAutoSaveAdvisor — 拦截 ChatClient 调用自动保存 system/user/assistant
     *
     * <p>与 explicit 模式互斥:
     * - explicit (默认): 不创建此 bean，业务代码手动调 Adapter 保存
     * - advisor: 创建此 bean，注册到 ChatClient defaultAdvisors 自动拦截
     */
    @Bean
    @ConditionalOnProperty(prefix = "memory.strategy", name = "active", havingValue = "advisor")
    public com.mobilebank.memory.advisor.MemoryAutoSaveAdvisor chatClientPersistAdvisor(MemoryStoreService storeService) {
        log.info("[MemoryAutoConfiguration] Creating MemoryAutoSaveAdvisor (advisor mode)");
        return new com.mobilebank.memory.advisor.MemoryAutoSaveAdvisor(storeService);
    }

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

    // ==================== SQLite 冷存储 (隔离 — JDBC/SQLite 不在 classpath 时不加载) ====================

    /**
     * SQLite 冷存储配置 — 独立嵌套 @Configuration + @ConditionalOnClass
     *
     * 必须用嵌套类隔离: 如果 spring-boot-starter-jdbc 或 sqlite-jdbc 不在 classpath,
     * Spring 不会加载此类, 避免 NoClassDefFoundError
     *
     * 启用条件: memory.storage.cold=SQLITE
     */
    @Configuration
    @org.springframework.boot.autoconfigure.condition.ConditionalOnClass(name = {
            "org.springframework.jdbc.core.JdbcTemplate",
            "org.sqlite.JDBC"
    })
    public static class DatabaseColdRepositoryConfig {

        private static final Logger log = LoggerFactory.getLogger(DatabaseColdRepositoryConfig.class);

        @Autowired(required = false)
        private ObjectMapper objectMapper;

        @Bean
        @ConditionalOnProperty(prefix = "memory.storage", name = "cold", havingValue = "SQLITE")
        public javax.sql.DataSource memorySqliteDataSource(MemoryProperties properties) {
            String url = properties.getSqlite().getUrl();
            ensureSqliteParentDirectory(url);
            log.info("[DatabaseColdRepositoryConfig] Creating SQLite DataSource: {}", url);
            org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl(url);
            return ds;
        }

        private static void ensureSqliteParentDirectory(String url) {
            if (url == null || !url.startsWith("jdbc:sqlite:")) {
                return;
            }
            String databasePath = url.substring("jdbc:sqlite:".length());
            int options = databasePath.indexOf('?');
            if (options >= 0) {
                databasePath = databasePath.substring(0, options);
            }
            if (databasePath.isBlank() || databasePath.startsWith(":") || databasePath.startsWith("file:")) {
                return;
            }
            Path parent = Path.of(databasePath).toAbsolutePath().normalize().getParent();
            if (parent == null) {
                return;
            }
            try {
                java.nio.file.Files.createDirectories(parent);
            } catch (IOException exception) {
                throw new IllegalStateException("Cannot create SQLite database parent directory", exception);
            }
        }

        @Bean
        @ConditionalOnProperty(prefix = "memory.storage", name = "cold", havingValue = "SQLITE")
        public org.springframework.jdbc.core.JdbcTemplate memoryJdbcTemplate(javax.sql.DataSource memorySqliteDataSource) {
            log.info("[DatabaseColdRepositoryConfig] Creating JdbcTemplate for SQLite");
            return new org.springframework.jdbc.core.JdbcTemplate(memorySqliteDataSource);
        }

        @Bean("coldRepository")
        @ConditionalOnProperty(prefix = "memory.storage", name = "cold", havingValue = "SQLITE")
        public MemoryRepository databaseColdRepository(org.springframework.jdbc.core.JdbcTemplate memoryJdbcTemplate) {
            log.info("[MemoryAutoConfiguration] Creating DatabaseColdRepository");
            return new com.mobilebank.memory.repository.DatabaseColdRepository(
                    memoryJdbcTemplate, objectMapper != null ? objectMapper : new ObjectMapper());
        }
    }
}
