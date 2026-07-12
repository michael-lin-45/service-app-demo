package com.mobileagent.app.memory;

import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobilebank.memory.IntentKey;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobileagent.app.memory.model.DomainState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * MemorySessionStateStoreAdapter — Aggregate Root (D1)
 *
 * 替代 GlobalSessionStateStore，统一管理:
 * 1. OverAllState (L2 子图框架 keys) — 走 KeyStrategyFactory 注册
 * 2. MemorySessionManager (消息持久化 + DomainState) — 走 memory-starter
 *
 * D11: GlobalSessionRepository 已删除，session 存储内化为 ConcurrentHashMap
 *
 * 写穿透 (write-through):
 * - addUserMessage / addAssistantMessage → 同时写 OverAllState.messages + MemorySessionManager
 * - formatRecentMessages → 优先从 MemorySessionManager 读取（D17: 可按 MessageType 过滤）
 * - domainState 操作 → 走 MemorySessionState.params (D8: DomainState 迁移出 OverAllState)
 */
@Slf4j
@Component
public class MemorySessionStateStoreAdapter {

    private final KeyStrategyFactory keyStrategyFactory;
    private final MemorySessionManager<SessionStateInterface> memorySessionManager;
    private final MemoryStoreService memoryStoreService;
    private final int maxStoredPairs;

    /** D11: 内化 session 存储 — 替代 GlobalSessionRepository */
    private final ConcurrentHashMap<String, GlobalSessionContext> sessionStore = new ConcurrentHashMap<>();

    public MemorySessionStateStoreAdapter(
            @Qualifier("globalKeyStrategyFactory") KeyStrategyFactory keyStrategyFactory,
            MemorySessionManager<SessionStateInterface> memorySessionManager,
            MemoryStoreService memoryStoreService,
            @Value("${routing.history.max-stored-pairs:20}") int maxStoredPairs) {
        this.keyStrategyFactory = keyStrategyFactory;
        this.memorySessionManager = memorySessionManager;
        this.memoryStoreService = memoryStoreService;
        this.maxStoredPairs = maxStoredPairs;
        log.info("[MemorySessionStateStoreAdapter] Initialized, memorySessionManager={}, maxStoredPairs={}",
                memorySessionManager.getClass().getSimpleName(), maxStoredPairs);
    }

    // ==================== GlobalSessionContext 管理 ====================

    /** 获取或创建 session 的 GlobalSessionContext */
    public GlobalSessionContext getOrCreate(String sessionId) {
        GlobalSessionContext ctx = sessionStore.get(sessionId);
        if (ctx != null) return ctx;
        return createAndStore(sessionId);
    }

    private GlobalSessionContext createAndStore(String sessionId) {
        log.info("[MemorySessionStateStoreAdapter] Creating new GlobalSessionContext for sessionId={}", sessionId);

        OverAllState state = new OverAllState();
        state.registerKeyAndStrategy(keyStrategyFactory.apply());

        // D1: 同时创建 MemorySessionManager 中的 session（消息持久化通道）
        SessionStateInterface memoryState = memorySessionManager.getOrCreateSession(sessionId);

        GlobalSessionContext ctx = new MemoryAwareGlobalSessionContext(
                sessionId, state, maxStoredPairs, memoryState, memoryStoreService);
        sessionStore.put(sessionId, ctx);
        return ctx;
    }

    // ==================== Session-level API (sessionId 作为第一个参数) ====================

    /** 写穿透: 用户消息 */
    public void addUserMessage(String sessionId, String content) {
        getOrCreate(sessionId).addUserMessage(content);
    }

    /** 写穿透: 助手消息 */
    public void addAssistantMessage(String sessionId, String content) {
        getOrCreate(sessionId).addAssistantMessage(content);
    }

    /** 格式化最近对话历史 */
    public String formatRecentMessages(String sessionId, int maxPairs) {
        return getOrCreate(sessionId).formatRecentMessages(maxPairs);
    }

    /** 格式化最近N条消息 */
    public String formatRecentItems(String sessionId, int maxItems) {
        return getOrCreate(sessionId).formatRecentItems(maxItems);
    }

    /** 获取格式化聊天历史 (D17: 按 MessageType 过滤) */
    public String getFormattedChatHistory(String sessionId, int maxPairs, java.util.Set<MessageType> msgTypes) {
        GlobalSessionContext ctx = getOrCreate(sessionId);
        if (ctx instanceof MemoryAwareGlobalSessionContext mactx) {
            return mactx.getFormattedChatHistory(maxPairs, msgTypes);
        }
        return ctx.formatRecentMessages(maxPairs);
    }

    /** 设置最近路由领域 */
    public void setLastDomain(String sessionId, String domain, long expireAt) {
        getOrCreate(sessionId).setLastDomain(domain, expireAt);
    }

    /** 获取最近路由领域 */
    public String getLastDomain(String sessionId) {
        return getOrCreate(sessionId).getLastDomain();
    }

    /** 清除最近路由领域 */
    public void clearLastDomain(String sessionId) {
        getOrCreate(sessionId).clearLastDomain();
    }

    /** 读取 DomainState */
    public DomainState getDomainState(String sessionId, String stateKey) {
        return getOrCreate(sessionId).getDomainState(stateKey);
    }

    /** 更新 DomainState */
    public void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier) {
        getOrCreate(sessionId).updateDomainState(stateKey, modifier);
    }

    /** 标记业务完成 (D16) */
    public void markBusinessCompleted(String sessionId, String domain, String agent, String agentId, String agentLevel, String summary) {
        GlobalSessionContext ctx = getOrCreate(sessionId);
        if (ctx instanceof MemoryAwareGlobalSessionContext mactx) {
            mactx.markBusinessCompleted(domain, agent, agentId, agentLevel, summary);
        }
    }

    // ==================== Session 生命周期 ====================

    /** 清理 session (BankController.clearSession 时调用) */
    public void clearSession(String sessionId) {
        sessionStore.remove(sessionId);
        memoryStoreService.deleteMessagesBySession(sessionId);
        log.info("[MemorySessionStateStoreAdapter] Cleared session: sessionId={}", sessionId);
    }

    /**
     * MemoryAwareGlobalSessionContext — 扩展 GlobalSessionContext，添加写穿透
     *
     * D1: 消息写入时同时写入 MemorySessionManager (持久化通道)
     * D8: DomainState 迁移到 MemorySessionState.params (不再走 OverAllState)
     * D16: markBusinessCompleted → 写 AGENT_SUMMARY 到 MemorySessionState
     */
    public static class MemoryAwareGlobalSessionContext extends GlobalSessionContext {

        private static final String DOMAIN_STATE_KEY = "domainState";

        private final SessionStateInterface memoryState;
        private final MemoryStoreService storeService;

        public MemoryAwareGlobalSessionContext(String sessionId, OverAllState state,
                                                int maxStoredPairs,
                                                SessionStateInterface memoryState,
                                                MemoryStoreService storeService) {
            super(sessionId, state, maxStoredPairs);
            this.memoryState = memoryState;
            this.storeService = storeService;
        }

        /**
         * D1: 写穿透 — 用户消息同时写入 OverAllState.messages + MemorySessionManager
         *
         * BankController 调用时 domain=null, level="L0", agent=null（路由前未知）
         */
        @Override
        public void addUserMessage(String content) {
            // 原有通道: OverAllState
            super.addUserMessage(content);
            // 新通道: MemorySessionManager (持久化)
            writeToMemory(MessageType.USER, content, null, "L0", null, null);
        }

        /**
         * D1: 写穿透 — 助手消息同时写入 OverAllState.messages + MemorySessionManager
         */
        @Override
        public void addAssistantMessage(String content) {
            // 原有通道: OverAllState
            super.addAssistantMessage(content);
            // 新通道: MemorySessionManager (持久化)
            writeToMemory(MessageType.ASSISTANT, content, null, "L0", null, null);
        }

        // ==================== D8: DomainState 迁移到 MemorySessionState.params ====================

        /**
         * D8: 读取 DomainState — 从 MemorySessionState.params 读取 (不再走 OverAllState)
         *
         * 存储结构: params[IntentKey.of(domain, "_state")]["domainState"] = DomainState POJO
         * POJO by reference, 零序列化开销
         */
        @Override
        public DomainState getDomainState(String stateKey) {
            String domain = domainKeyFromStateKey(stateKey);
            Map<String, Object> domainParams = memoryState.getParams()
                    .get(IntentKey.of(domain, "_state"));
            if (domainParams == null) return null;
            Object obj = domainParams.get(DOMAIN_STATE_KEY);
            if (obj instanceof DomainState ds) return ds;
            return null;
        }

        /**
         * D8: 更新 DomainState — read-modify-write 封装 (不再走 OverAllState)
         *
         * 与原 GlobalSessionContext.updateDomainState() 签名完全一致，
         * 所有 20+ 调用点无需修改。
         *
         * DomainState 是 mutable POJO，modifier 就地修改，
         * computeIfAbsent 保证首次访问时自动创建。
         */
        @Override
        public synchronized void updateDomainState(String stateKey, Consumer<DomainState> modifier) {
            String domain = domainKeyFromStateKey(stateKey);
            Map<String, Object> domainParams = memoryState.getParams()
                    .computeIfAbsent(IntentKey.of(domain, "_state"), k -> new java.util.HashMap<>());
            DomainState ds = (DomainState) domainParams.computeIfAbsent(
                    DOMAIN_STATE_KEY, k -> new DomainState(domain));
            modifier.accept(ds);
            log.trace("[MemoryAwareGlobalSessionContext] updateDomainState: domain={}", domain);
        }

        /** 从 stateKey 反推 domain 名: "_transferState" → "TRANSFER" */
        private static String domainKeyFromStateKey(String stateKey) {
            if (stateKey.startsWith("_") && stateKey.endsWith("State")) {
                return stateKey.substring(1, stateKey.length() - 5).toUpperCase();
            }
            return stateKey;
        }

        /**
         * D16: 标记业务完成 — 写 AGENT_SUMMARY 到 MemorySessionState
         *
         * @param domain    域名, 如 "TRANSFER"
         * @param agent     智能体名
         * @param agentId   智能体ID
         * @param agentLevel 层级, 如 "L2"
         * @param summary   摘要内容
         */
        public void markBusinessCompleted(String domain, String agent, String agentId,
                                           String agentLevel, String summary) {
            memoryState.markBusinessCompleted(domain, agent, agentId, agentLevel, summary);
            log.debug("[MemoryAwareGlobalSessionContext] markBusinessCompleted: domain={}, agent={}", domain, agent);
        }

        /**
         * D17: 从 MemorySessionManager 获取格式化的聊天历史
         *
         * @param maxPairs  最大对话对数
         * @param msgTypes  消息类型过滤 (如 EnumSet.of(USER, AGENT))
         * @return 格式化的聊天历史字符串
         */
        public String getFormattedChatHistory(int maxPairs, java.util.Set<MessageType> msgTypes) {
            List<MemoryRecord> records = memoryState.getCompressedMessages(null);
            // 按 msgTypes 过滤
            List<MemoryRecord> filtered = records.stream()
                    .filter(r -> {
                        if (msgTypes == null || msgTypes.isEmpty()) return true;
                        return msgTypes.stream().anyMatch(mt -> mt.getValue().equals(r.getMsgType()));
                    })
                    .toList();

            if (filtered.isEmpty()) return "(无历史对话)";

            // 格式化为 "用户: xxx\n助手: xxx" 的对话对
            StringBuilder sb = new StringBuilder();
            int pairCount = 0;
            for (MemoryRecord record : filtered) {
                if (pairCount >= maxPairs) break;
                String prefix = switch (record.getMsgType()) {
                    case "user" -> "用户";
                    case "assistant" -> "助手";
                    case "agent" -> "智能体";
                    case "agent_summary" -> "摘要";
                    case "system" -> "系统";
                    default -> record.getMsgType();
                };
                sb.append(prefix).append(": ").append(record.getContent()).append("\n");
                if ("user".equals(record.getMsgType()) || "assistant".equals(record.getMsgType())) {
                    // 完整的一问一答算一对
                    // 简化处理: 每个 user 或 assistant 消息后都可能是一个对话的结束
                }
            }

            // 简化: 返回最近 maxPairs*2 条过滤后的消息
            int maxItems = maxPairs * 2;
            List<MemoryRecord> recent = filtered.size() > maxItems
                    ? filtered.subList(filtered.size() - maxItems, filtered.size())
                    : filtered;

            StringBuilder result = new StringBuilder();
            for (MemoryRecord record : recent) {
                String prefix = switch (record.getMsgType()) {
                    case "user" -> "用户";
                    case "assistant" -> "助手";
                    case "agent" -> "智能体";
                    case "agent_summary" -> "摘要";
                    case "system" -> "系统";
                    default -> record.getMsgType();
                };
                result.append(prefix).append(": ").append(record.getContent()).append("\n");
            }
            return result.toString().trim();
        }

        private void writeToMemory(MessageType msgType, String content,
                                    String domain, String level, String agent, String agentId) {
            try {
                MemorySessionState state = new MemorySessionState(getSessionId());
                state.setUserId(memoryState.getUserId());
                storeService.saveToHotOnlySync(state, msgType.getValue(), content,
                        level, domain, agent, agentId);
                log.debug("[MemoryAwareGlobalSessionContext] writeToMemory: msgType={}, sessionId={}", msgType, getSessionId());
            } catch (Exception e) {
                log.warn("[MemoryAwareGlobalSessionContext] writeToMemory failed: {}", e.getMessage());
                // 不阻断主流程 — 持久化失败不应影响业务
            }
        }
    }
}
