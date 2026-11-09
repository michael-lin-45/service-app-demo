package com.mobileagent.app.memory;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobileagent.app.config.BankingCustomerProperties;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.StepFinder;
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

    /** 空历史占位文案（中文逐字保留，英文按请求级 locale） */
    private static final String NO_HISTORY_ZH = "(无历史对话)";
    private static final String NO_HISTORY_EN = "(no history)";

    private final MemorySessionManager<SessionStateInterface> memorySessionManager;
    private final MemoryStoreService memoryStoreService;
    private final SessionStateStore sessionStore; // D1-persist — 统一存储后端
    private final BankingCustomerProperties bankingCustomerProperties;

    public MemorySessionStateStoreAdapter(
            MemorySessionManager<SessionStateInterface> memorySessionManager,
            MemoryStoreService memoryStoreService,
            SessionStateStore sessionStore,
            BankingCustomerProperties bankingCustomerProperties) {
        this.memorySessionManager = memorySessionManager;
        this.memoryStoreService = memoryStoreService;
        this.sessionStore = sessionStore;
        this.bankingCustomerProperties = bankingCustomerProperties;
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
        return formatRecentItems(sessionId, maxItems, false);
    }

    /** 格式化最近N条消息（按请求级 locale 选择角色前缀与空历史文案） */
    public String formatRecentItems(String sessionId, int maxItems, boolean english) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return english ? NO_HISTORY_EN : NO_HISTORY_ZH;

        List<MemoryRecord> records = new ArrayList<>(state.getMessageQueue());
        if (records.isEmpty()) return english ? NO_HISTORY_EN : NO_HISTORY_ZH;

        int start = Math.max(0, records.size() - maxItems);
        List<MemoryRecord> recent = records.subList(start, records.size());
        return formatRecords(recent, english);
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
        return formatChatHistoryAsMessages(sessionId, maxPairs, null);
    }

    /**
     * @param currentUserInput 本轮用户原文；非空时去掉队列末尾与之相同的 USER
     *                          （Controller 在组 prompt 前已写入），避免占掉 maxPairs 且重复发给模型。
     */
    public List<Message> formatChatHistoryAsMessages(String sessionId, int maxPairs, String currentUserInput) {
        MemorySessionState state = getSession(sessionId);
        if (state == null) return Collections.emptyList();

        List<MemoryRecord> records = new ArrayList<>(state.getMessageQueue());
        if (records.isEmpty()) return Collections.emptyList();

        // 默认: 只保留 user/assistant（编排层历史对 L0 路由无帮助，反而干扰）
        List<MemoryRecord> filtered = new ArrayList<>();
        for (MemoryRecord record : records) {
            if ("user".equals(record.getMsgType()) || "assistant".equals(record.getMsgType())) {
                filtered.add(record);
            }
        }

        if (currentUserInput != null && !currentUserInput.isBlank()) {
            String current = currentUserInput.trim();
            while (!filtered.isEmpty()) {
                MemoryRecord last = filtered.get(filtered.size() - 1);
                if (!"user".equals(last.getMsgType())) {
                    break;
                }
                String content = last.getContent() == null ? "" : last.getContent().trim();
                if (!current.equals(content)) {
                    break;
                }
                filtered.remove(filtered.size() - 1);
            }
        }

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

    public String getPreferredLocale(String sessionId) {
        return sessionStore.getPreferredLocale(sessionId);
    }

    public void setPreferredLocale(String sessionId, String locale) {
        sessionStore.setPreferredLocale(sessionId, locale);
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

    /**
     * 读取当前步骤的 domain — 从编排图 state 的 STEPS[CURRENT_STEP_INDEX] 读取。
     * 用于 OrchestrationAgent 判断 WAITING_USER 时当前步骤是否为 CLARIFY domain。
     *
     * @param sessionId 会话ID
     * @param graph     编排图实例
     * @return 当前步骤的 domain 字符串，读不到返回 null
     */
    public String readCurrentStepDomain(String sessionId, CompiledGraph graph) {
        if (graph == null) return null;
        String threadId = sessionStore.getGraphThreadId(sessionId);
        if (threadId == null || threadId.isEmpty()) return null;
        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            var snapshot = graph.getState(config);
            if (snapshot == null || snapshot.state() == null) return null;
            OverAllState state = snapshot.state();
            int currentIdx = state.value(OrchestrationStateKeys.CURRENT_STEP_INDEX, -1);
            if (currentIdx < 0) return null;
            @SuppressWarnings("unchecked")
            List<Object> steps = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());
            return StepFinder.findAtIndex(steps, currentIdx)
                .map(OrchestrationStep::getDomain)
                .orElse(null);
        } catch (Exception e) {
            log.debug("[Adapter] readCurrentStepDomain failed: sessionId={}, error={}", sessionId, e.getMessage());
            return null;
        }
    }

    /**
     * 查询冷存储历史记录 — 按 query/domain/days 过滤，返回格式化文本摘要。
     * 供 MemoryQueryTool 调用，chatAgent 和 ChatService 共享。
     *
     * @param sessionId 会话ID（用于解析 userId）
     * @param query     自由文本搜索（当前实现按 domain 过滤，query 保留供未来全文搜索扩展）
     * @param domain    域过滤（WEALTH/BILL/TRANSFER 等），null 或 "ALL" 表示不过滤
     * @param days      时间窗口（天数，当前实现按 limit 条数加载，days 保留供未来时间过滤扩展）
     * @return 格式化的历史记录文本摘要，无记录返回提示文本
     */
    public String queryHistory(String sessionId, String query, String domain, int days) {
        String userId = resolveUserId(sessionId);
        if (userId == null || userId.isEmpty()) {
            log.warn("[Adapter] queryHistory: cannot resolve userId for sessionId={}", sessionId);
            return "无法查询历史记录：用户身份未知。";
        }

        int limit = Math.max(days, 30); // 简化：days 作为条数上限，至少 30 条
        List<MemoryRecord> records;
        if (domain != null && !domain.isEmpty() && !"ALL".equalsIgnoreCase(domain)) {
            records = memoryStoreService.loadArchivedRecordsByDomain(userId, domain, limit);
        } else {
            records = memoryStoreService.loadArchivedRecords(userId, limit);
        }

        if (records == null || records.isEmpty()) {
            return "未找到相关历史记录。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("找到 ").append(records.size()).append(" 条历史记录：\n");
        for (MemoryRecord record : records) {
            String prefix = switch (record.getMsgType() != null ? record.getMsgType() : "unknown") {
                case "user" -> "用户";
                case "assistant" -> "助手";
                case "agent" -> "智能体";
                case "agent_summary" -> "摘要";
                default -> record.getMsgType();
            };
            String content = record.getContent();
            if (content != null && content.length() > 200) {
                content = content.substring(0, 200) + "...";
            }
            sb.append("- [").append(record.getTimestamp() != null ? record.getTimestamp().toLocalDate() : "未知时间")
              .append("] ").append(prefix).append(": ").append(content).append("\n");
        }
        log.info("[Adapter] queryHistory: sessionId={}, userId={}, domain={}, records={}",
            sessionId, userId, domain, records.size());
        return sb.toString().trim();
    }

    /**
     * 查询长期记忆（冷存储 agent_summary） — 供 MemoryQueryTool 跨会话查询用户历史业务摘要。
     *
     * <p>与 queryHistory 的区别：
     * <ul>
     *   <li>userId 来自 bankingCustomerProperties（客户级身份），非 sessionId</li>
     *   <li>只返回 agent_summary 类型记录（业务摘要，非原始对话）</li>
     *   <li>按天数过滤</li>
     * </ul>
     */
    public String queryLongTermHistory(String sessionId, String domain, int days) {
        // userId 来源：优先用 customerId（跨 session 长期身份），fallback 到 sessionId 派生
        // 当前写入路径用 resolveUserId(sessionId) → "user_2102"，
        // 所以查询也必须用同一 userId 才能匹配冷存储记录
        String userId = resolveUserId(sessionId);
        if (userId == null || userId.isEmpty()) {
            String customerId = bankingCustomerProperties.getCustomerId();
            userId = "user_" + customerId;
            log.debug("[Adapter] queryLongTermHistory: resolveUserId failed, fallback to customerId={}", customerId);
        }

        int limit = 100;
        List<MemoryRecord> records;
        try {
            if (domain != null && !domain.isEmpty()) {
                records = memoryStoreService.loadArchivedRecordsByDomain(userId, domain, limit);
            } else {
                records = memoryStoreService.loadArchivedRecords(userId, limit);
            }
        } catch (Exception e) {
            log.warn("[Adapter] queryLongTermHistory: cold storage query failed for userId={}: {}", userId, e.getMessage());
            return "查询长期记忆时出错：" + e.getMessage();
        }

        if (records == null || records.isEmpty()) {
            log.debug("[Adapter] queryLongTermHistory: no cold records for userId={}, domain={}", userId, domain);
            return String.format("未找到%s最近%d天的历史记录。",
                domain != null ? domain + "领域" : "", days);
        }

        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        List<MemoryRecord> filtered = records.stream()
                .filter(r -> "agent_summary".equals(r.getMsgType()))
                .filter(r -> domain == null || domain.isEmpty() || domain.equals(r.getDomain()))
                .filter(r -> r.getTimestamp() != null && r.getTimestamp().isAfter(cutoff))
                .toList();

        if (filtered.isEmpty()) {
            log.debug("[Adapter] queryLongTermHistory: no matching agent_summary for userId={}, domain={}, days={}",
                userId, domain, days);
            return String.format("未找到%s最近%d天的历史记录。",
                domain != null ? domain + "领域" : "", days);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("找到%d条历史记录：\n", filtered.size()));
        for (MemoryRecord r : filtered) {
            sb.append(String.format("- [%s] %s%s: %s\n",
                r.getTimestamp() != null ? r.getTimestamp().toLocalDate().toString() : "未知日期",
                r.getDomain() != null ? "[" + r.getDomain() + "] " : "",
                r.getAgent() != null ? r.getAgent() : "",
                r.getContent()));
        }
        String result = sb.toString().trim();
        log.info("[Adapter] queryLongTermHistory: found {} records for userId={}, domain={}, days={}",
            filtered.size(), userId, domain, days);
        return result;
    }

    /**
     * 按域加载冷存储归档记录 — facade 方法，解析 userId 后委托到 MemoryStoreService。
     *
     * @param sessionId 会话ID（用于解析 userId）
     * @param domain    域名（如 WEALTH/BILL/TRANSFER）
     * @param limit     最大条数
     * @return 归档记录列表，无记录返回空列表
     */
    public List<MemoryRecord> loadArchivedRecordsByDomain(String sessionId, String domain, int limit) {
        String userId = resolveUserId(sessionId);
        if (userId == null || userId.isEmpty()) {
            log.warn("[Adapter] loadArchivedRecordsByDomain: cannot resolve userId for sessionId={}", sessionId);
            return Collections.emptyList();
        }
        return memoryStoreService.loadArchivedRecordsByDomain(userId, domain, limit);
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
        if (state.getUserId() != null && !state.getUserId().isEmpty()) return;
        // 优先用 customerId（跨 session 稳定的客户身份），fallback 到 sessionId 派生
        String customerId = bankingCustomerProperties.getCustomerId();
        if (customerId != null && !customerId.isEmpty()) {
            state.setUserId("user_" + customerId);
        } else {
            state.setUserId("user_" + sessionId.replace("-", "_"));
        }
    }

    /** 从 sessionId 解析 userId — 供冷存储查询使用 */
    private String resolveUserId(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        MemorySessionState state = getSession(sessionId);
        if (state != null && state.getUserId() != null && !state.getUserId().isEmpty()) {
            return state.getUserId();
        }
        // fallback: 优先用 customerId（跨 session），再 fallback 到 sessionId 派生
        String customerId = bankingCustomerProperties.getCustomerId();
        if (customerId != null && !customerId.isEmpty()) {
            return "user_" + customerId;
        }
        return "user_" + sessionId.replace("-", "_");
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
        return formatRecords(records, false);
    }

    /** 格式化记录列表（按请求级 locale 选择角色前缀） */
    private String formatRecords(List<MemoryRecord> records, boolean english) {
        StringBuilder sb = new StringBuilder();
        for (MemoryRecord record : records) {
            sb.append(rolePrefix(record.getMsgType(), english)).append(": ")
                .append(record.getContent()).append("\n");
        }
        return sb.toString().trim();
    }

    /** 角色前缀（按请求级 locale）；包级可见供定向单测 */
    static String rolePrefix(String msgType, boolean english) {
        return switch (msgType == null ? "" : msgType) {
            case "user" -> english ? "User" : "用户";
            case "assistant" -> english ? "Assistant" : "助手";
            case "agent" -> english ? "Agent" : "智能体";
            case "agent_summary" -> english ? "Summary" : "摘要";
            case "system" -> english ? "System" : "系统";
            default -> msgType;
        };
    }
}
