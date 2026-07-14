package com.mobileagent.app.memory;

import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobileagent.app.memory.model.DomainState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * MemorySessionStateStoreAdapter — 纯委托层 (D1/D2/D9/D14)
 *
 * 所有操作委托到 MemorySessionManager + MemoryStoreService。
 * 不持有 OverAllState，不持有 GlobalSessionContext（已删除）。
 *
 * D1: MemorySessionManager is Aggregate Root
 * D2: 编排状态(messages/lastDomain/domainState) 全部迁入 MemorySessionState
 * D9: globalKeyStrategyFactory 中 session 级 key 注册已删除
 * D14: data()/value() 已随 GlobalSessionContext 删除
 */
@Slf4j
@Component
public class MemorySessionStateStoreAdapter {

    private final MemorySessionManager<SessionStateInterface> memorySessionManager;
    private final MemoryStoreService memoryStoreService;

    /** D2: lastDomain 存储 — 迁移自 OverAllState._lastDomain，与 Memory 分支一致 */
    private final ConcurrentHashMap<String, Map<String, Object>> sessionData = new ConcurrentHashMap<>();

    /** D2: lastDomain record — 迁移自 GlobalSessionContext.LastDomainEntry */
    public record LastDomainEntry(String domain, long expireAt) {
        boolean isExpired() {
            return System.currentTimeMillis() > expireAt;
        }
    }

    public MemorySessionStateStoreAdapter(
            MemorySessionManager<SessionStateInterface> memorySessionManager,
            MemoryStoreService memoryStoreService) {
        this.memorySessionManager = memorySessionManager;
        this.memoryStoreService = memoryStoreService;
        log.info("[MemorySessionStateStoreAdapter] Initialized as pure delegation layer (D1/D2/D9/D14)");
    }

    // ==================== 消息写入 (D1: 委托到 MemorySessionManager) ====================

    /** 写穿透: 用户消息 — 写 MemorySessionState + 持久化 */
    public void addUserMessage(String sessionId, String content) {
        MemorySessionState state = ensureSession(sessionId);
        ensureUserId(state, sessionId);
        MemoryRecord record = new MemoryRecord("user", content, "L0", null, null, null, LocalDateTime.now());
        record.setSessionId(sessionId);
        record.setUserId(state.getUserId());
        state.addMessage(record);
        persist(state, record);
        log.debug("[Adapter] addUserMessage: sessionId={}", sessionId);
    }

    /** 写穿透: 助手消息 — 写 MemorySessionState + 持久化 */
    public void addAssistantMessage(String sessionId, String content) {
        MemorySessionState state = ensureSession(sessionId);
        ensureUserId(state, sessionId);
        MemoryRecord record = new MemoryRecord("assistant", content, "L0", null, null, null, LocalDateTime.now());
        record.setSessionId(sessionId);
        record.setUserId(state.getUserId());
        state.addMessage(record);
        persist(state, record);
        log.debug("[Adapter] addAssistantMessage: sessionId={}", sessionId);
    }

    // ==================== 消息读取 (D2: 从 MemorySessionState 读取，不走 OverAllState) ====================

    /** 格式化最近对话历史 — 从 MemorySessionState.getCompressedMessages() 读取 */
    public String formatRecentMessages(String sessionId, int maxPairs) {
        return formatHistory(sessionId, maxPairs, null);
    }

    /** 格式化最近N条消息 — 直接读 messageQueue */
    public String formatRecentItems(String sessionId, int maxItems) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return "(无历史对话)";

        List<MemoryRecord> records = new ArrayList<>(state.getMessageQueue());
        if (records.isEmpty()) return "(无历史对话)";

        int start = Math.max(0, records.size() - maxItems);
        List<MemoryRecord> recent = records.subList(start, records.size());
        return formatRecords(recent);
    }

    /** 获取格式化聊天历史 (D17: 按 MessageType 过滤) */
    public String getFormattedChatHistory(String sessionId, int maxPairs, Set<MessageType> msgTypes) {
        return formatHistory(sessionId, maxPairs, msgTypes);
    }

    // ==================== lastDomain 管理 (D2: 迁移自 OverAllState._lastDomain) ====================

    /** 设置最近路由领域 */
    public void setLastDomain(String sessionId, String domain, long expireAt) {
        Map<String, Object> data = sessionData.computeIfAbsent(sessionId, k -> new ConcurrentHashMap<>());
        data.put("_lastDomain", new LastDomainEntry(domain, expireAt));
    }

    /** 获取最近路由领域 */
    public String getLastDomain(String sessionId) {
        Map<String, Object> data = sessionData.get(sessionId);
        if (data == null) return null;
        Object obj = data.get("_lastDomain");
        LastDomainEntry entry = obj instanceof LastDomainEntry e ? e : null;
        if (entry == null || entry.isExpired()) return null;
        return entry.domain();
    }

    /** 清除最近路由领域 */
    public void clearLastDomain(String sessionId) {
        Map<String, Object> data = sessionData.get(sessionId);
        if (data != null) {
            data.remove("_lastDomain");
        }
    }

    // ==================== DomainState 读写 (D8: 走 MemorySessionState.params) ====================

    private static final String DOMAIN_STATE_KEY = "domainState";

    /** 读取 DomainState — 从 MemorySessionState.params 读取 (D8) */
    public DomainState getDomainState(String sessionId, String stateKey) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return null;
        String domain = domainKeyFromStateKey(stateKey);
        Map<String, Object> domainParams = state.getParams().get(IntentKey.of(domain, "_state"));
        if (domainParams == null) return null;
        Object obj = domainParams.get(DOMAIN_STATE_KEY);
        if (obj instanceof DomainState ds) return ds;
        return null;
    }

    /** 更新 DomainState — read-modify-write 封装 (D8) */
    public synchronized void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier) {
        MemorySessionState state = ensureSession(sessionId);
        String domain = domainKeyFromStateKey(stateKey);
        Map<String, Object> domainParams = state.getParams()
                .computeIfAbsent(IntentKey.of(domain, "_state"), k -> new java.util.HashMap<>());
        DomainState ds = (DomainState) domainParams.computeIfAbsent(
                DOMAIN_STATE_KEY, k -> new DomainState(domain));
        modifier.accept(ds);
        log.trace("[Adapter] updateDomainState: domain={}", domain);
    }

    // ==================== D16: 业务完成标记 ====================

    /** 标记业务完成 — 写 AGENT_SUMMARY 到 MemorySessionState + 持久化 */
    public void markBusinessCompleted(String sessionId, String domain, String agent, String agentId, String agentLevel, String summary) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return;
        state.markBusinessCompleted(domain, agent, agentId, agentLevel, summary);
        // markBusinessCompleted 在内存中添加了 agent_summary record，需要持久化
        // 取最新的一条 agent_summary（刚添加的）进行 persist
        List<MemoryRecord> queue = state.getMessageQueue();
        if (!queue.isEmpty()) {
            MemoryRecord last = queue.get(queue.size() - 1);
            if ("agent_summary".equals(last.getMsgType())) {
                persist(state, last);
            }
        }
        log.debug("[Adapter] markBusinessCompleted: domain={}, agent={}", domain, agent);
    }

    // ==================== Session 生命周期 ====================

    /** 清理 session */
    public void clearSession(String sessionId) {
        memorySessionManager.updateSession(sessionId, s -> {
            if (s instanceof MemorySessionState mss) {
                mss.getMessageQueue().clear();
            }
        });
        sessionData.remove(sessionId);
        memoryStoreService.deleteMessagesBySession(sessionId);
        log.info("[Adapter] Cleared session: sessionId={}", sessionId);
    }

    // ==================== 内部方法 ====================

    /** 获取或创建 MemorySessionState */
    private MemorySessionState ensureSession(String sessionId) {
        SessionStateInterface state = memorySessionManager.getOrCreateSession(sessionId);
        if (state instanceof MemorySessionState mss) {
            return mss;
        }
        // fallback: 不应该发生，但防御性处理
        log.warn("[Adapter] Session is not MemorySessionState: sessionId={}, type={}", sessionId, state.getClass().getSimpleName());
        return null;
    }

    /** 获取已有 MemorySessionState (不创建) */
    private MemorySessionState getSession(String sessionId) {
        SessionStateInterface state = memorySessionManager.getSession(sessionId);
        if (state instanceof MemorySessionState mss) {
            return mss;
        }
        return null;
    }

    /** 确保 userId 不为空 — 持久化需要 userId */
    private void ensureUserId(MemorySessionState state, String sessionId) {
        if (state.getUserId() == null || state.getUserId().isEmpty()) {
            String userId = "user_" + sessionId.replace("-", "_");
            state.setUserId(userId);
        }
    }

    /** 持久化消息 — 内部由 MemoryStoreService.save() 根据 LevelSavePolicy 决定写 hot-only 或 hot+cold */
    private void persist(MemorySessionState state, MemoryRecord record) {
        try {
            memoryStoreService.save(state, record.getMsgType(), record.getContent(),
                    record.getAgentLevel(), record.getDomain(), record.getAgent(), record.getAgentId());
        } catch (Exception e) {
            log.warn("[Adapter] persist failed: {}", e.getMessage());
            // 不阻断主流程 — 持久化失败不应影响业务
        }
    }

    /** 格式化聊天历史 (公共逻辑) — 直接读 messageQueue，不走 getCompressedMessages 的缓存层 */
    private String formatHistory(String sessionId, int maxPairs, Set<MessageType> msgTypes) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return "(无历史对话)";

        // D2 fix: 直接读 messageQueue（短期记忆），不走 getCompressedMessages（有缓存，addMessage 后不失效）
        List<MemoryRecord> records = new ArrayList<>(state.getMessageQueue());
        if (records.isEmpty()) return "(无历史对话)";

        // 按 msgTypes 过滤
        List<MemoryRecord> filtered;
        if (msgTypes == null || msgTypes.isEmpty()) {
            // 默认: 只保留 user/assistant/agent/agent_summary
            filtered = records.stream()
                    .filter(r -> {
                        String type = r.getMsgType();
                        return "user".equals(type) || "assistant".equals(type)
                                || "agent".equals(type) || "agent_summary".equals(type);
                    })
                    .toList();
        } else {
            filtered = records.stream()
                    .filter(r -> msgTypes.stream().anyMatch(mt -> mt.getValue().equals(r.getMsgType())))
                    .toList();
        }

        if (filtered.isEmpty()) return "(无历史对话)";

        int maxItems = maxPairs * 2;
        int start = Math.max(0, filtered.size() - maxItems);
        List<MemoryRecord> recent = filtered.subList(start, filtered.size());
        return formatRecords(recent);
    }

    /** 格式化记录列表为 "角色: 内容\n" 格式 */
    private String formatRecords(List<MemoryRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (MemoryRecord record : records) {
            String prefix = switch (record.getMsgType()) {
                case "user" -> "用户";
                case "assistant" -> "助手";
                case "agent" -> "智能体";
                case "agent_summary" -> "摘要";
                case "system" -> "系统";
                default -> record.getMsgType();
            };
            sb.append(prefix).append(": ").append(record.getContent()).append("\n");
        }
        return sb.toString().trim();
    }

    /** 从 stateKey 反推 domain 名: "_transferState" → "TRANSFER" */
    private static String domainKeyFromStateKey(String stateKey) {
        if (stateKey.startsWith("_") && stateKey.endsWith("State")) {
            return stateKey.substring(1, stateKey.length() - 5).toUpperCase();
        }
        return stateKey;
    }
}
