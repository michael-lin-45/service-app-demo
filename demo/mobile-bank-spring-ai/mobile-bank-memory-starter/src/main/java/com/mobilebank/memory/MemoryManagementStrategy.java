package com.mobilebank.memory;

/**
 * 记忆管理策略接口，支持两种模式：
 * 1. 显式调用模式 - 通过 MemoryManagementService 手动调用
 * 2. Advisor 模式 - 通过 Spring AI 的 ChatClient.advisors() 自动拦截
 */
public interface MemoryManagementStrategy {

    String name();

    default boolean enabled() { return true; }
}
