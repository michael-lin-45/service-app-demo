package com.mobilebank.memory.config;

/**
 * 存储类型枚举
 */
public enum StorageType {

    IN_MEMORY("in_memory"),
    SQLITE("sqlite"),
    REDIS("redis");

    private final String code;

    StorageType(String code) { this.code = code; }
    public String getCode() { return code; }

    public static StorageType fromCode(String code) {
        if (code == null) { return null; }
        for (StorageType type : values()) {
            if (type.code.equalsIgnoreCase(code)) { return type; }
        }
        return null;
    }

    /** 是否有持久化能力 — InMemory 重启丢失，SQLite/Redis 持久 */
    public boolean isPersistent() {
        return this != IN_MEMORY;
    }
}
