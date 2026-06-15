package com.mobileagent.app.orchestration.security;

/**
 * L2安全检查接口 — 前置防线，在L2GraphTool.call()中执行
 * 不侵入L2子图代码，与L2子图的interruptBefore(运行时防线)互补
 */
public interface L2SecurityCheck {
    /** 检查名称，用于日志和配置 */
    String getName();
    /** 执行安全检查 */
    SecurityCheckResult check(SecurityCheckContext context);
    /** 优先级，越小越先执行 */
    default int order() { return 100; }
}
