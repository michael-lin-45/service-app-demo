package com.mobilebank.memory.config;

/**
 * 存储类型枚举 - D6: SQLITE removed (cold defaults to InMemory)
 */
public enum StorageType {

    IN_MEMORY("in_memory"),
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
}
