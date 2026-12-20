package com.mobileagent.app.memory;

import com.mobileagent.app.memory.model.DomainState;

import java.util.function.Consumer;

/**
 * 会话状态存储引擎 — 统一持久化后端
 *
 * <p>Facade（MemorySessionStateStoreAdapter）的内部委托对象。
 * 消费者不直接调用此接口，只通过 Facade 访问。
 *
 * <p>存储后端由 {@code memory.storage.hot} 统一切换：
 * <ul>
 *   <li>IN_MEMORY → {@link InMemorySessionStateStore}（默认）</li>
 *   <li>REDIS → {@link com.mobileagent.app.memory.impl.RedisSessionStateStore}</li>
 * </ul>
 *
 * <p>命名原则：SessionStateStore 而非 OrchestrationSessionStore——
 * DomainState（L1）和 lastDomain（L0）不是编排概念，用层中性的名字。
 */
public interface SessionStateStore {

    // ==================== graphThreadId ====================

    /** 获取编排图 threadId */
    String getGraphThreadId(String sessionId);

    /** 保存编排图 threadId */
    void saveGraphThreadId(String sessionId, String graphThreadId);

    /** 移除编排图 threadId（编排图结束时调用） */
    void removeGraphThreadId(String sessionId);

    // ==================== DomainState ====================

    /**
     * 获取域状态
     *
     * @param sessionId 会话ID
     * @param stateKey  状态键，如 "_transferState"（将被转换为 domain 名 "TRANSFER"）
     */
    DomainState getDomainState(String sessionId, String stateKey);

    /**
     * 更新域状态（computeIfAbsent + modifier 模式，保证 DomainState 一定存在）
     *
     * @param sessionId 会话ID
     * @param stateKey  状态键，如 "_transferState"
     * @param modifier  对 DomainState 的修改操作
     */
    void updateDomainState(String sessionId, String stateKey, Consumer<DomainState> modifier);

    // ==================== lastDomain ====================

    /** 设置最近路由域及过期时间 */
    void setLastDomain(String sessionId, String domain, long expireAt);

    /** 获取有效的最近路由域（已过期返回 null） */
    String getLastDomain(String sessionId);

    /** 清除最近路由域 */
    void clearLastDomain(String sessionId);

    // ==================== 会话级操作 ====================

    /** 刷新会话活跃时间（防止过期） */
    void touchSession(String sessionId);

    /** 清除会话所有状态 */
    void clearSession(String sessionId);

    /** 读取会话后续缺省语言；没有偏好时返回 null。 */
    String getPreferredLocale(String sessionId);

    /** 保存会话后续缺省语言。 */
    void setPreferredLocale(String sessionId, String locale);

    // ==================== ORCH_STATUS（从图 CheckpointSaver 读） ====================

    /**
     * 从编排图的 CheckpointSaver 读取 ORCH_STATUS
     *
     * <p>注意：此方法不读 SessionState 自身存储，而是委托给图的 getState()。
     * 之所以放在 SessionStateStore 而非 Facade，是因为 InMemory/Redis 实现
     * 的读取路径不同（InMemory 直接读 MemorySaver，Redis 需反序列化 checkpoint）。
     *
     * @param graphThreadId        编排图 threadId
     * @param orchestrationGraph   编排图实例（由调用方注入）
     * @return ORCH_STATUS 值，读不到返回 null
     */
    String readOrchStatus(String graphThreadId, com.alibaba.cloud.ai.graph.CompiledGraph orchestrationGraph);
}
