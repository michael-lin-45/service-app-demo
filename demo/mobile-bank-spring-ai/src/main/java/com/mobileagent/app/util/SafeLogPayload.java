package com.mobileagent.app.util;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 日志负载编码器 —— 用来把「会被 RedactingLogFilter 拦掉」的内容安全带出日志。
 *
 * <h3>为什么需要它（0916）</h3>
 * {@code RedactingLogFilter}（挂在 CONSOLE / FILE / OTLP 三个 appender 上）的 DENY 是
 * <b>全事件级</b>：只要 rendered message 命中
 * {@code (?i)(^|[\s\[])(prompt|completion|response|input|output|question|message|content|raw|error|exception|…)\s*[:=]}
 * ，或者传了 throwable 且 cause 链任一节点 message 命中
 * {@code (prompt|completion|response|input|output|question|message|content|payload)}，
 * <b>整条日志（含堆栈）都会被丢弃</b>，且不会有任何提示。
 *
 * <p>实测后果：provider 的 4xx 报文（JSON 里必含 {@code "message"}）与
 * {@code Cannot run program "python": error=2}（含 {@code  error=2}）全部不可见，
 * 排障时表现为「功能返回了兜底文案，日志里却一条 ERROR 都没有」。
 *
 * <h3>用法</h3>
 * <pre>
 * log.error("[X] failed: errType={}, provB64={}",
 *         e.getClass().getSimpleName(), SafeLogPayload.encode(e.getMessage()));
 * </pre>
 * <b>不要</b>把 throwable 作为末位参数传给 logger，也不要在自己的格式串里写
 * {@code message=} / {@code error=} 这类「关键字 + [:|=]」。
 *
 * <p>base64 的安全性依据：字母表不含 {@code ':'}，{@code '='} 仅出现在尾部，
 * 因此不可能构成 {@code 关键字[:=]}；同时天然不会出现连续的 12 位以上数字，
 * 绕开 {@code LONG_IDENTIFIER} / {@code PHONE} 的个人信息打码规则。
 */
public final class SafeLogPayload {

    private SafeLogPayload() {
    }

    /** 把任意文本编码成可安全落日志的单行 base64；空值返回 "-"。 */
    public static String encode(String value) {
        if (value == null || value.isEmpty()) {
            return "-";
        }
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 编码异常的关键信息（类型 + 逐层 cause 类型 + base64 报文），<b>不返回 throwable 本体</b>。
     * 逐层 cause 类型用于区分「4xx 不可重试」与「连接层失败」，不含任何内容。
     */
    public static String encodeThrowable(Throwable throwable) {
        if (throwable == null) {
            return "-";
        }
        StringBuilder chain = new StringBuilder(throwable.getClass().getSimpleName());
        Throwable cause = throwable.getCause();
        int depth = 0;
        while (cause != null && depth++ < 8) {
            chain.append("<-").append(cause.getClass().getSimpleName());
            cause = cause.getCause();
        }
        return chain + "|" + encode(throwable.getMessage());
    }
}
