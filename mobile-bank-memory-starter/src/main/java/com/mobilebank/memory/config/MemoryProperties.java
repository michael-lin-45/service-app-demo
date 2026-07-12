package com.mobilebank.memory.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆组件配置属性
 * D6 pruned: removed Sqlite, VectorStore, Embedding inner classes
 */
@ConfigurationProperties(prefix = "memory")
public class MemoryProperties {

    private Storage storage = new Storage();
    private Session session = new Session();
    private Map<String, LevelPolicyConfig> levelPolicies = new HashMap<>();
    private Compression compression = new Compression();

    public Storage getStorage() { return storage; }
    public void setStorage(Storage storage) { this.storage = storage; }
    public Session getSession() { return session; }
    public void setSession(Session session) { this.session = session; }
    public Map<String, LevelPolicyConfig> getLevelPolicies() { return levelPolicies; }
    public void setLevelPolicies(Map<String, LevelPolicyConfig> levelPolicies) { this.levelPolicies = levelPolicies; }
    public Compression getCompression() { return compression; }
    public void setCompression(Compression compression) { this.compression = compression; }

    public static class Storage {
        private StorageType hot;
        private StorageType cold;
        public StorageType getHot() { return hot; }
        public void setHot(StorageType hot) { this.hot = hot; }
        public StorageType getCold() { return cold; }
        public void setCold(StorageType cold) { this.cold = cold; }
    }

    public static class Session {
        private long idleThresholdMs = 30 * 60 * 1000;       // 30min
        private long evictIntervalMs = 5 * 60 * 1000;        // 5min
        private long maxContextChars = 50000;
        public long getIdleThresholdMs() { return idleThresholdMs; }
        public void setIdleThresholdMs(long idleThresholdMs) { this.idleThresholdMs = idleThresholdMs; }
        public long getEvictIntervalMs() { return evictIntervalMs; }
        public void setEvictIntervalMs(long evictIntervalMs) { this.evictIntervalMs = evictIntervalMs; }
        public long getMaxContextChars() { return maxContextChars; }
        public void setMaxContextChars(long maxContextChars) { this.maxContextChars = maxContextChars; }
    }

    public static class Compression {
        private String businessAgentLevel;
        public String getBusinessAgentLevel() { return businessAgentLevel; }
        public void setBusinessAgentLevel(String businessAgentLevel) { this.businessAgentLevel = businessAgentLevel; }
    }

    public static class LevelPolicyConfig {
        private String strategy;
        private List<String> hotTypes;
        private List<String> coldTypes;
        public String getStrategy() { return strategy; }
        public void setStrategy(String strategy) { this.strategy = strategy; }
        public List<String> getHotTypes() { return hotTypes; }
        public void setHotTypes(List<String> hotTypes) { this.hotTypes = hotTypes; }
        public List<String> getColdTypes() { return coldTypes; }
        public void setColdTypes(List<String> coldTypes) { this.coldTypes = coldTypes; }
    }
}
