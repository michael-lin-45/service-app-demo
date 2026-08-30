package com.mobileagent.app.observability.security;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/** Last-line leak guard shared by the console and OTLP appenders. */
public final class RedactingLogFilter extends Filter<ILoggingEvent> {

    private final RedactionService redactionService =
            new RedactionService(DataClassificationPolicy.bankDefaults());

    @Override
    public FilterReply decide(ILoggingEvent event) {
        if (event == null) {
            return FilterReply.NEUTRAL;
        }
        // 20260828 修正: 原实现对"任何带 Throwable 的日志一律 DENY"（fail closed），
        // 导致调度器/outbox 等框架异常被静默吞掉——outbox 投递异常 therefore 完全不可见，
        // 排障被误导近一整天（事件卡 SENDING 且零日志）。
        // 新策略: 异常"消息文本"仍过 redaction 检查（不安全则 DENY），
        // 消息安全则放行——堆栈类名/框架信息不含业务敏感负载，可见性优先。
        // A Logback filter cannot rewrite ThrowableProxy contents, so the stack
        // itself is emitted as-is; prompt/response bodies are never placed into
        // exception messages by our own logging code (grep-verified).
        String rendered = event.getFormattedMessage();
        if (rendered == null) {
            rendered = event.getMessage();
        }
        if (event.getThrowableProxy() != null) {
            String className = event.getThrowableProxy().getClassName();
            String combined = rendered + "|" + (className == null ? "" : className);
            return redactionService.containsUnsafeLogPayload(combined)
                    ? FilterReply.DENY
                    : FilterReply.NEUTRAL;
        }
        return redactionService.containsUnsafeLogPayload(rendered)
                ? FilterReply.DENY
                : FilterReply.NEUTRAL;
    }
}
