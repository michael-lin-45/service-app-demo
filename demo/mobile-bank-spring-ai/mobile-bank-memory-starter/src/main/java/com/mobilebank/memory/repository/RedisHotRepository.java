package com.mobilebank.memory.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.MemoryRepository;
import com.mobilebank.memory.config.StorageType;
import com.mobilebank.memory.message.MemoryRecord;

import org.redisson.api.RList;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Redis 实现的热存储库 - 适用于生产环境和分布式部署
 * D18: Optional — activated by memory.storage.hot=REDIS + Redisson on classpath
 */
public class RedisHotRepository implements MemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisHotRepository.class);

    private static final String REDIS_MESSAGE_KEY_PREFIX = "memory:hot:messages:";
    private static final String REDIS_PARAMS_KEY_PREFIX = "memory:hot:params:";
    private static final int DEFAULT_TTL_DAYS = 1;

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;
    private final int maxCapacity;

    public RedisHotRepository(RedissonClient redissonClient) {
        this(redissonClient, null, 100);
    }

    public RedisHotRepository(RedissonClient redissonClient, ObjectMapper objectMapper, int maxCapacity) {
        this.redissonClient = redissonClient;
        this.maxCapacity = maxCapacity;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        log.info("[RedisHotRepository] initialized with maxCapacity={}", maxCapacity);
    }

    @Override
    public void saveMessageSync(MemoryRecord record) { saveToRedis(record); }

    @Override
    public void saveMessage(MemoryRecord record) { saveToRedis(record); }

    private void saveToRedis(MemoryRecord record) {
        String userId = record.getUserId();
        try {
            RList<String> messageList = redissonClient.getList(REDIS_MESSAGE_KEY_PREFIX + userId);
            String messageJson = objectMapper.writeValueAsString(record);
            messageList.add(messageJson);
            while (messageList.size() > maxCapacity) { messageList.remove(0); }
            redissonClient.getBucket(REDIS_MESSAGE_KEY_PREFIX + userId).expire(DEFAULT_TTL_DAYS, TimeUnit.DAYS);
            log.debug("[RedisHotRepository] saved message: userId={}, msgType={}", userId, record.getMsgType());
        } catch (JsonProcessingException e) {
            log.error("[RedisHotRepository] JSON serialization failed: userId={}", userId, e);
            throw new RuntimeException("JSON serialization failed", e);
        } catch (Exception e) {
            log.error("[RedisHotRepository] save failed: userId={}", userId, e);
            throw new RuntimeException("Redis save failed", e);
        }
    }

    @Override
    public List<MemoryRecord> loadRecentMessages(String userId, int limit) {
        return loadFromRedis(userId, limit, null);
    }

    @Override
    public List<MemoryRecord> loadMessagesByDomain(String userId, String domain, int limit) {
        return loadFromRedis(userId, limit, domain);
    }

    @Override
    public List<MemoryRecord> loadMessagesBySessionId(String sessionId, int limit) {
        try {
            List<MemoryRecord> result = new ArrayList<>();
            Iterator<String> keysIterator = redissonClient.getKeys().getKeysByPattern(REDIS_MESSAGE_KEY_PREFIX + "*", 100).iterator();
            while (keysIterator.hasNext() && (limit <= 0 || result.size() < limit)) {
                String key = keysIterator.next();
                RList<String> messageList = redissonClient.getList(key);
                for (String json : messageList) {
                    MemoryRecord msg = objectMapper.readValue(json, MemoryRecord.class);
                    if (sessionId.equals(msg.getSessionId())) {
                        result.add(msg);
                        if (limit > 0 && result.size() >= limit) { break; }
                    }
                }
            }
            return result.stream()
                    .sorted(Comparator.comparing(MemoryRecord::getTimestamp))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("[RedisHotRepository] load by sessionId failed: sessionId={}", sessionId, e);
            return Collections.emptyList();
        }
    }

    private List<MemoryRecord> loadFromRedis(String userId, int limit, String domain) {
        try {
            RList<String> messageList = redissonClient.getList(REDIS_MESSAGE_KEY_PREFIX + userId);
            List<MemoryRecord> result = new ArrayList<>();
            for (String json : messageList) {
                MemoryRecord msg = objectMapper.readValue(json, MemoryRecord.class);
                if (domain == null || domain.equals(msg.getDomain())) { result.add(msg); }
            }
            List<MemoryRecord> sorted = result.stream()
                    .sorted(Comparator.comparing(MemoryRecord::getTimestamp))
                    .collect(Collectors.toList());
            return sorted.stream()
                    .skip(Math.max(0, sorted.size() - limit))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("[RedisHotRepository] load failed: userId={}", userId, e);
            return Collections.emptyList();
        }
    }

    @Override
    public void saveParamsSync(String userId, IntentKey key, Map<String, Object> paramsMap) { saveParamsToRedis(userId, key, paramsMap); }

    @Override
    public void saveParams(String userId, IntentKey key, Map<String, Object> paramsMap) { saveParamsToRedis(userId, key, paramsMap); }

    private void saveParamsToRedis(String userId, IntentKey key, Map<String, Object> paramsMap) {
        try {
            String wrapperKey = key.getDomain() + ":" + key.getIntent();
            String paramsJson = objectMapper.writeValueAsString(paramsMap);
            RMap<String, String> paramsMapRedis = redissonClient.getMap(REDIS_PARAMS_KEY_PREFIX + userId);
            paramsMapRedis.put(wrapperKey, paramsJson);
            redissonClient.getBucket(REDIS_PARAMS_KEY_PREFIX + userId).expire(DEFAULT_TTL_DAYS, TimeUnit.DAYS);
            log.debug("[RedisHotRepository] saved params: userId={}, key={}", userId, key);
        } catch (JsonProcessingException e) {
            log.error("[RedisHotRepository] params JSON serialization failed: userId={}", userId, e);
            throw new RuntimeException("JSON serialization failed", e);
        } catch (Exception e) {
            log.error("[RedisHotRepository] save params failed: userId={}", userId, e);
            throw new RuntimeException("Redis save params failed", e);
        }
    }

    @Override
    public Map<IntentKey, Map<String, Object>> loadParams(String userId) {
        Map<IntentKey, Map<String, Object>> result = new HashMap<>();
        try {
            RMap<String, String> paramsMap = redissonClient.getMap(REDIS_PARAMS_KEY_PREFIX + userId);
            for (Map.Entry<String, String> entry : paramsMap.entrySet()) {
                String[] parts = entry.getKey().split(":");
                if (parts.length != 2) continue;
                IntentKey key = IntentKey.of(parts[0], parts[1]);
                @SuppressWarnings("unchecked")
                Map<String, Object> params = objectMapper.readValue(entry.getValue(), Map.class);
                result.put(key, params);
            }
        } catch (Exception e) {
            log.error("[RedisHotRepository] load params failed: userId={}", userId, e);
        }
        return result;
    }

    @Override
    public void deleteMessagesBySession(String sessionId) {
        try {
            int totalDeleted = 0;
            Iterator<String> keysIterator = redissonClient.getKeys().getKeysByPattern(REDIS_MESSAGE_KEY_PREFIX + "*", 100).iterator();
            while (keysIterator.hasNext()) {
                String key = keysIterator.next();
                RList<String> messageList = redissonClient.getList(key);
                List<String> toRemove = new ArrayList<>();
                for (String json : messageList) {
                    try {
                        MemoryRecord msg = objectMapper.readValue(json, MemoryRecord.class);
                        if (sessionId.equals(msg.getSessionId())) { toRemove.add(json); }
                    } catch (Exception e) {
                        log.warn("[RedisHotRepository] Failed to parse message JSON: {}", e.getMessage());
                    }
                }
                if (!toRemove.isEmpty()) {
                    messageList.removeAll(toRemove);
                    totalDeleted += toRemove.size();
                }
            }
            log.info("[RedisHotRepository] deleted {} messages for session: {}", totalDeleted, sessionId);
        } catch (Exception e) {
            log.error("[RedisHotRepository] delete failed: sessionId={}", sessionId, e);
        }
    }

    @Override
    public void clearMessagesByUserId(String userId) {
        try {
            redissonClient.getList(REDIS_MESSAGE_KEY_PREFIX + userId).delete();
            redissonClient.getMap(REDIS_PARAMS_KEY_PREFIX + userId).delete();
            log.debug("[RedisHotRepository] cleared messages for userId: {}", userId);
        } catch (Exception e) {
            log.error("[RedisHotRepository] clear failed: userId={}", userId, e);
        }
    }

    @Override
    public String getStorageType() { return StorageType.REDIS.getCode(); }
}
