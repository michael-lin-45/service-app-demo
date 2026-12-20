package com.mobileagent.app.memory.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import lombok.Data;

import java.io.Serializable;

/**
 * 当前活跃子图信息
 *
 * 从 AbstractDomainService.ActiveAgentInfo 迁移,
 * 时间字段从 Instant 改为 long (epoch millis), 统一序列化友好。
 */
@Data
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "@type", defaultImpl = ActiveAgentInfo.class)
@JsonTypeName("activeAgentInfo")
public class ActiveAgentInfo implements Serializable {

    /** 子图意图: "TRANSFER", "WEALTH_FILTER" */
    private String intent;

    /** L2 子图的 threadId */
    private String threadId;

    /** 创建时间 (epoch millis) */
    private long createdAt;

    /** 过期时间 (epoch millis) */
    private long expiresAt;

    /** 中断时的提问内容 */
    private String lastQuestion;

    /** 该L1子图交互过程中的所有用户输入记录，第一个元素为原始输入（如"给我妈转点家用"） */
    private java.util.List<String> userMessages = new java.util.ArrayList<>();

    public ActiveAgentInfo() {
    }

    public ActiveAgentInfo(String intent, String threadId, long createdAt, long expiresAt) {
        this.intent = intent;
        this.threadId = threadId;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    @JsonIgnore
    public boolean isExpired() {
        return expiresAt < System.currentTimeMillis();
    }
}
