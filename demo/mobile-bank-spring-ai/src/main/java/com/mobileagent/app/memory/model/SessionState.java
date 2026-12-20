package com.mobileagent.app.memory.model;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import lombok.Data;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

/**
 * 会话状态数据模型 — SessionStateStore 的存储单元
 *
 * <p>聚合所有需要持久化的会话级状态：
 * <ul>
 *   <li>graphThreadId — 编排图 threadId，用于定位编排图 checkpoint</li>
 *   <li>domainStates — 各域状态 Map，key=domain名(如"TRANSFER")，value=DomainState</li>
 *   <li>lastDomain — 最近路由域 + 过期时间</li>
 *   <li>lastActiveTime — 最后活跃时间，用于会话过期</li>
 * </ul>
 *
 * <p>设计：吸收原 OrchestrationStateService 的 graphThreadId 和
 * MemorySessionStateStoreAdapter 内部 sessionData 的 lastDomain，
 * 统一到这一个数据模型中，由 SessionStateStore 统一持久化。
 */
@Data
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "@type", defaultImpl = SessionState.class)
@JsonTypeName("sessionState")
public class SessionState implements Serializable {

    /** 编排图 threadId，用于定位编排图 checkpoint */
    private String graphThreadId;

    /** 各域状态：key=domain名(如"TRANSFER")，value=DomainState */
    private Map<String, DomainState> domainStates = new HashMap<>();

    /** 最近路由域 */
    private String lastDomain;

    /** lastDomain 过期时间 (epoch millis) */
    private Long lastDomainExpireAt;

    /** 最后活跃时间 (epoch millis，用于会话过期) */
    private long lastActiveTime = System.currentTimeMillis();

    /** 后续缺省请求使用的语言。在途轮次不读这个可变字段。 */
    private String preferredLocale;

    private static final long EXPIRY_MS = 5 * 60 * 1000; // L1 本地缓存过期 5min

    public boolean isExpired() {
        return System.currentTimeMillis() - lastActiveTime > EXPIRY_MS;
    }

    public boolean isLastDomainExpired() {
        return lastDomainExpireAt == null || System.currentTimeMillis() > lastDomainExpireAt;
    }

    /** 获取有效的 lastDomain（未过期） */
    public String getEffectiveLastDomain() {
        return isLastDomainExpired() ? null : lastDomain;
    }
}
