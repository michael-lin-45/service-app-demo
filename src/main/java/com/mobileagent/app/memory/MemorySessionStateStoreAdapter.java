package com.mobileagent.app.memory;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobileagent.app.memory.model.DomainState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * MemorySessionStateStoreAdapter — Facade 委托层 (D1/D2/D9/D14/D1-persist)
 *
 * <p>唯一门面——所有消费者（L0 DomainRouter、L1 DomainService、编排层 OrchestrationAgent/GraphRunner）
 * 只调用它，API 签名不变。
 *
 * <p>内部委托：
 * <ul>
 *   <li>消息操作 → MemorySessionManager + MemoryStoreService</li>
 *   <li>DomainState/lastDomain/graphThreadId → SessionStateStore（统一存储后端）</li>
 * </ul>
 *
 * <p>D1-persist: lastDomain/DomainState/graphThreadId 全部委托到 SessionStateStore，
 * 由 memory.storage.hot 统一切换 InMemory/Redis 后端。
 * sessionData ConcurrentHashMap 已删除，LastDomainEntry record 已删除。
 */
@Slf4j
@Component
public class MemorySessionStateStoreAdapter {

    private final MemorySessionManager<SessionStateInterface> memorySessionManager;
    private final MemoryStoreService memoryStoreService;
    private final SessionStateStore sessionStore; // D1-persist — 统一存储后端

    public MemorySessionStateStoreAdapter(
            MemorySessionManager<SessionStateInterface> memorySessionManager,
            MemoryStoreService memoryStoreService,
            SessionStateStore sessionStore) {
        this.memorySessionManager = memorySessionManager;
        this.memoryStoreService = memoryStoreService;
        this.sessionStore = sessionStore;
        log.info("[MemorySessionStateStoreAdapter] Initialized as Facade with SessionStateStore delegation (D1-persist)");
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

    /**
     * 获取最近对话历史作为 Spring AI Message 对象列表（保留角色语义）。
     *
     * <p>用于 ChatClient 的 {@code .messages()} API，替代 {@code formatRecentMessages()} 的扁平文本。
     * L0 DomainRouter 使用此方法，对话历史以正确的 User/Assistant 角色传递给模型，
     * 而不是塞进 system prompt 的纯文本段落。
     *
     * @param sessionId 会话ID
     * @param maxPairs 最大对话轮数（1 pair = 1 user + 1 assistant）
     * @return 按时间排序的 Message 列表，空会话返回空列表
     */
    public List<Message> formatChatHistoryAsMessages(String sessionId, int maxPairs) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return Collections.emptyList();

        List<MemoryRecord> records = new ArrayList<>(state.getMessageQueue());
        if (records.isEmpty()) return Collections.emptyList();

        // 默认: 只保留 user/assistant（编排层历史对 L0 路由无帮助，反而干扰）
        List<MemoryRecord> filtered = records.stream()
                .filter(r -> "user".equals(r.getMsgType()) || "assistant".equals(r.getMsgType()))
                .toList();

        if (filtered.isEmpty()) return Collections.emptyList();

        int maxItems = maxPairs * 2;
        int start = Math.max(0, filtered.size() - maxItems);
        List<MemoryRecord> recent = filtered.subList(start, filtered.size());

        List<Message> messages = new ArrayList<>();
        for (MemoryRecord record : recent) {
            switch (record.getMsgType()) {
                case "user" -> messages.add(new UserMessage(record.getContent()));
                case "assistant" -> messages.add(new AssistantMessage(record.getContent()));
            }
        }
        return messages;
    }

    // ==================== lastDomain（委托到 SessionStateStore） ====================

    /** 设置最近路由领域 */
    public void setLastDomain(String sessionId, String domain, long expireAt) {
        sessionStore.setLastDomain(sessionId, domain, expireAt);
    }

    /** 获取最近路由领域（已过期返回 null） */
    public String getLastDomain(String sessionId) {
        return sessionStore.getLastDomain(sessionId);
    }

    /** 清除最近路由领域 */
    public void clearLastDomain(String sessionId) {
        sessionStore.clearLastDomain(sessionId);
    }

    // ==================== DomainState（委托到 SessionStateStore） ====================

    /** 读取 DomainState — 委托到 SessionStateStore */
    public DomainState getDomainState(String sessionId, String stateKey) {
        return sessionStore.getDomainState(sessionId, stateKey);
    }

    /** 更新 DomainState — read-modify-write 封装，委托到 SessionStateStore */
    public synchronized void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier) {
        sessionStore.updateDomainState(sessionId, stateKey, modifier);
    }

    // ==================== graphThreadId（吸收 OrchestrationStateService） ====================

    /** 获取编排图 threadId */
    public String getGraphThreadId(String sessionId) {
        return sessionStore.getGraphThreadId(sessionId);
    }

    /** 保存编排图 threadId */
    public void saveGraphThreadId(String sessionId, String threadId) {
        sessionStore.saveGraphThreadId(sessionId, threadId);
    }

    /** 删除编排图 threadId — 编排完成后清理，下次进入直接走 startOrchestration */
    public void removeGraphThreadId(String sessionId) {
        sessionStore.removeGraphThreadId(sessionId);
    }

    /** 刷新会话活跃时间 */
    public void touchSession(String sessionId) {
        sessionStore.touchSession(sessionId);
    }

    // ==================== ORCH_STATUS（Facade 组合） ====================

    /** 从编排图的 CheckpointSaver 读取 ORCH_STATUS */
    public String readOrchStatus(String sessionId, CompiledGraph graph) {
        String threadId = sessionStore.getGraphThreadId(sessionId);
        if (threadId == null || threadId.isEmpty()) return null;
        return sessionStore.readOrchStatus(threadId, graph);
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

    // ==================== Session 生命周期（协调两个后端） ====================

    /** 清理 session — 协调 SessionStateStore + MemorySessionManager 两个后端 */
    public void clearSession(String sessionId) {
        List<String> errors = new ArrayList<>();
        try {
            sessionStore.clearSession(sessionId);  // DomainState/lastDomain/graphThreadId
        } catch (Exception e) {
            errors.add("session-state: " + e.getMessage());
            log.error("[Adapter] clearSession: session state failed for {}", sessionId, e);
        }
        try {
            memorySessionManager.updateSession(sessionId, s -> {
                if (s instanceof MemorySessionState mss) mss.getMessageQueue().clear();
            });
            memoryStoreService.deleteMessagesBySession(sessionId);
        } catch (Exception e) {
            errors.add("messages: " + e.getMessage());
            log.error("[Adapter] clearSession: messages failed for {}", sessionId, e);
        }
        if (!errors.isEmpty()) {
            log.warn("[Adapter] clearSession partially failed for {}: {}", sessionId, String.join("; ", errors));
        } else {
            log.info("[Adapter] Cleared session: sessionId={}", sessionId);
        }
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
}
