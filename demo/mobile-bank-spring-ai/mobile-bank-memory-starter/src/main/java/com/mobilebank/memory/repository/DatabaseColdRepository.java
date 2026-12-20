package com.mobilebank.memory.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.MemoryRepository;
import com.mobilebank.memory.config.StorageType;
import com.mobilebank.memory.message.MemoryRecord;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据库冷存储库 — 通过 JdbcTemplate 访问关系型数据库，提供持久化冷存储
 *
 * <p>当 memory.storage.cold=SQLITE (或未来 MYSQL/POSTGRESQL) 时由 MemoryAutoConfiguration 条件创建。
 * 使用 JdbcTemplate 访问数据库，支持自动建表和迁移。</p>
 *
 * <p>当前 SQL 语法适配 SQLite (sqlite_master / INSERT OR REPLACE)，
 * 未来支持其他数据库时需抽象 SQL 方言。</p>
 */
public class DatabaseColdRepository implements MemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(DatabaseColdRepository.class);
    private static final DateTimeFormatter DT_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public DatabaseColdRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        initSchema();
        log.info("[DatabaseColdRepository] initialized");
    }

    // ==================== Schema ====================

    private void initSchema() {
        try {
            // memory_message 表
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='memory_message'", Integer.class);
            if (count != null && count > 0) {
                // 迁移: 检查 extensions 列是否存在
                String tableSql = jdbcTemplate.queryForObject(
                        "SELECT sql FROM sqlite_master WHERE type='table' AND name='memory_message'", String.class);
                if (tableSql != null && !tableSql.contains("extensions")) {
                    log.info("[DatabaseColdRepository] Migrating: adding 'extensions' column");
                    jdbcTemplate.execute("ALTER TABLE memory_message ADD COLUMN extensions TEXT DEFAULT '{}'");
                }
            } else {
                jdbcTemplate.execute("CREATE TABLE memory_message (" +
                        "uuid VARCHAR(36) PRIMARY KEY, " +
                        "session_id VARCHAR(64) NOT NULL, " +
                        "user_id VARCHAR(64), " +
                        "msg_type VARCHAR(32) NOT NULL, " +
                        "content TEXT, " +
                        "domain VARCHAR(32), " +
                        "agent VARCHAR(32), " +
                        "agent_level VARCHAR(8), " +
                        "agent_id VARCHAR(64), " +
                        "timestamp TEXT NOT NULL, " +
                        "extensions TEXT DEFAULT '{}'" +
                        ")");
                log.info("[DatabaseColdRepository] memory_message table created");
            }

            createIndexIfNotExists("idx_user_time", "memory_message(user_id, timestamp)");
            createIndexIfNotExists("idx_session", "memory_message(session_id)");
            createIndexIfNotExists("idx_domain", "memory_message(user_id, domain)");

            // user_recent_params 表
            Integer paramsCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='user_recent_params'", Integer.class);
            if (paramsCount == null || paramsCount == 0) {
                jdbcTemplate.execute("CREATE TABLE user_recent_params (" +
                        "user_id VARCHAR(64) NOT NULL, " +
                        "domain VARCHAR(32) NOT NULL, " +
                        "agent VARCHAR(32) NOT NULL, " +
                        "params_json TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, " +
                        "PRIMARY KEY (user_id, domain, agent)" +
                        ")");
                log.info("[DatabaseColdRepository] user_recent_params table created");
            }
        } catch (Exception e) {
            log.error("[DatabaseColdRepository] Schema init failed: {}", e.getMessage(), e);
        }
    }

    private void createIndexIfNotExists(String indexName, String indexDefinition) {
        try {
            Integer indexCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name=?", Integer.class, indexName);
            if (indexCount == null || indexCount == 0) {
                jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS " + indexName + " ON " + indexDefinition);
            }
        } catch (Exception e) {
            log.error("[DatabaseColdRepository] Failed to create index {}: {}", indexName, e.getMessage());
        }
    }

    // ==================== Save ====================

    @Override
    public void saveMessage(MemoryRecord record) { archiveToSqlite(record); }

    @Override
    public void saveMessageSync(MemoryRecord record) { archiveToSqlite(record); }

    private void archiveToSqlite(MemoryRecord record) {
        String extensionsJson;
        try {
            extensionsJson = record.getExtensions() != null ? objectMapper.writeValueAsString(record.getExtensions()) : "{}";
        } catch (JsonProcessingException e) {
            log.warn("[DatabaseColdRepository] Failed to serialize extensions: {}", e.getMessage());
            extensionsJson = "{}";
        }
        jdbcTemplate.update(
                "INSERT INTO memory_message (uuid, session_id, user_id, msg_type, content, domain, agent, agent_level, agent_id, timestamp, extensions) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                record.getUuid(), record.getSessionId(), record.getUserId(), record.getMsgType(), record.getContent(),
                record.getDomain(), record.getAgent(), record.getAgentLevel(), record.getAgentId(),
                record.getTimestamp() != null ? record.getTimestamp().format(DT_FORMATTER) : LocalDateTime.now().format(DT_FORMATTER),
                extensionsJson
        );
    }

    // ==================== Load ====================

    @Override
    public List<MemoryRecord> loadRecentMessages(String userId, int limit) {
        return loadFromSqlite(userId, limit, null);
    }

    @Override
    public List<MemoryRecord> loadMessagesBySessionId(String sessionId, int limit) {
        try {
            String sql = "SELECT uuid, session_id, user_id, msg_type, content, domain, agent, agent_level, agent_id, timestamp, extensions " +
                    "FROM memory_message WHERE session_id = ? ORDER BY timestamp ASC LIMIT ?";
            return jdbcTemplate.query(sql, new Object[]{sessionId, limit}, this::mapRow);
        } catch (Exception e) {
            log.error("[DatabaseColdRepository] loadMessagesBySessionId failed: {}", e.getMessage(), e);
            return Collections.emptyList();
        }
    }

    @Override
    public List<MemoryRecord> loadMessagesByDomain(String userId, String domain, int limit) {
        return loadFromSqlite(userId, limit, domain);
    }

    private List<MemoryRecord> loadFromSqlite(String userId, int limit, String domain) {
        try {
            String sql = "SELECT uuid, session_id, user_id, msg_type, content, domain, agent, agent_level, agent_id, timestamp, extensions " +
                    "FROM memory_message WHERE user_id = ?";
            Object[] params;
            if (domain != null) {
                sql += " AND domain = ?";
                params = new Object[]{userId, domain, limit};
            } else {
                params = new Object[]{userId, limit};
            }
            sql += " ORDER BY timestamp ASC LIMIT ?";
            return jdbcTemplate.query(sql, this::mapRow, params);
        } catch (Exception e) {
            log.error("[DatabaseColdRepository] loadFromSqlite failed: userId={}", userId, e);
            return Collections.emptyList();
        }
    }

    private MemoryRecord mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        MemoryRecord msg = new MemoryRecord();
        msg.setUuid(rs.getString("uuid"));
        msg.setSessionId(rs.getString("session_id"));
        msg.setUserId(rs.getString("user_id"));
        msg.setMsgType(rs.getString("msg_type"));
        msg.setContent(rs.getString("content"));
        msg.setDomain(rs.getString("domain"));
        msg.setAgent(rs.getString("agent"));
        msg.setAgentLevel(rs.getString("agent_level"));
        msg.setAgentId(rs.getString("agent_id"));
        String ts = rs.getString("timestamp");
        if (ts != null) {
            try {
                msg.setTimestamp(LocalDateTime.parse(ts.contains("T") ? ts : ts.replace(" ", "T"), DT_FORMATTER));
            } catch (Exception e) {
                log.warn("[DatabaseColdRepository] Failed to parse timestamp: {}", ts);
            }
        }
        String extensionsJson = rs.getString("extensions");
        if (extensionsJson != null && !extensionsJson.isEmpty() && !"{}".equals(extensionsJson)) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> extMap = objectMapper.readValue(extensionsJson, Map.class);
                msg.setExtensions(extMap);
            } catch (Exception e) {
                log.warn("[DatabaseColdRepository] Failed to parse extensions: {}", e.getMessage());
            }
        }
        return msg;
    }

    // ==================== Params ====================

    @Override
    public void saveParams(String userId, IntentKey key, Map<String, Object> paramsMap) {
        archiveParamsToSqlite(userId, key, paramsMap);
    }

    @Override
    public void saveParamsSync(String userId, IntentKey key, Map<String, Object> paramsMap) {
        archiveParamsToSqlite(userId, key, paramsMap);
    }

    private void archiveParamsToSqlite(String userId, IntentKey key, Map<String, Object> paramsMap) {
        try {
            String paramsJson = objectMapper.writeValueAsString(paramsMap);
            jdbcTemplate.update(
                    "INSERT OR REPLACE INTO user_recent_params (user_id, domain, agent, params_json, updated_at) VALUES (?,?,?,?,?)",
                    userId, key.getDomain(), key.getIntent(), paramsJson,
                    LocalDateTime.now().format(DT_FORMATTER)
            );
        } catch (JsonProcessingException e) {
            log.error("[DatabaseColdRepository] params JSON serialization failed: userId={}", userId, e);
            throw new RuntimeException("JSON serialization failed", e);
        }
    }

    @Override
    public Map<IntentKey, Map<String, Object>> loadParams(String userId) {
        Map<IntentKey, Map<String, Object>> result = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT domain, agent, params_json FROM user_recent_params WHERE user_id = ?", userId
            );
            for (Map<String, Object> row : rows) {
                IntentKey key = IntentKey.of((String) row.get("domain"), (String) row.get("agent"));
                @SuppressWarnings("unchecked")
                Map<String, Object> params = objectMapper.readValue((String) row.get("params_json"), Map.class);
                result.put(key, params);
            }
        } catch (Exception e) {
            log.error("[DatabaseColdRepository] loadParams failed: userId={}", userId, e);
        }
        return result;
    }

    // ==================== Delete ====================

    @Override
    public void deleteMessagesBySession(String sessionId) {
        jdbcTemplate.update("DELETE FROM memory_message WHERE session_id = ?", sessionId);
        log.debug("[DatabaseColdRepository] deleted messages for session: {}", sessionId);
    }

    @Override
    public void clearMessagesByUserId(String userId) {
        jdbcTemplate.update("DELETE FROM memory_message WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM user_recent_params WHERE user_id = ?", userId);
        log.debug("[DatabaseColdRepository] cleared messages for userId: {}", userId);
    }

    @Override
    public String getStorageType() { return StorageType.SQLITE.getCode(); }
}
