package com.mobileagent.app.observability.trace;

import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L2 图节点 IO 投影白名单 — 所有 L2 智能体共用，禁止按单个图逐个加字段。
 *
 * <p>投影进 governed {@code ai.io.prompt}/{@code ai.io.response} 的是精简业务 IO，
 * 不是整包 Graph state（{@code include-graph-state} 仍默认关）。
 *
 * <h3>收录来源（三层，缺一则新图会漏）</h3>
 * <ol>
 *   <li>协议键：{@link #PROTOCOL_IO_KEYS}，与 {@code AbstractGraphConfig} 公共 state 对齐
 *       （含 {@code _outputContent}/{@code _summaryContent}，不只 {@code _latestUserInput}）。</li>
 *   <li>各图 {@code registerCustomKeys}：编译时 {@link #registerGraphKeys} 自动并入。</li>
 *   <li>命名约定兜底：{@code domain.param} 点分键、{@code agentPrefix_param} 下划线键。
 *       新 L2 只要沿用现有 key 风格，未改本类也能投影。</li>
 * </ol>
 */
public final class GraphNodeIoProjection {

    /**
     * 用户可见协议 IO。与 AbstractGraphConfig 公共 keys 对齐，但去掉内部控制键。
     */
    public static final Set<String> PROTOCOL_IO_KEYS = Set.of(
            "_latestUserInput",
            "_question",
            "_paramName",
            "_outputContent",
            "_outputType",
            "_isFinal",
            "_summaryContent",
            "_extractResult");

    /** 永不投影：对话数组、会话标识、取消信号、流对象。 */
    public static final Set<String> INTERNAL_KEYS = Set.of(
            "messages",
            "_cancelSignal",
            "_sessionId",
            "streaming_output");

    private static final Set<String> REGISTERED_KEYS = ConcurrentHashMap.newKeySet();

    static {
        REGISTERED_KEYS.addAll(PROTOCOL_IO_KEYS);
    }

    private GraphNodeIoProjection() {
    }

    /**
     * 图编译时登记 KeyStrategy 里的业务键。内部控制键会被丢掉。
     * 这样即使新图没用点分/下划线约定，只要 registerCustomKeys 声明了就会投影。
     */
    public static void registerGraphKeys(Collection<String> keys) {
        if (keys == null) {
            return;
        }
        for (String key : keys) {
            if (includeByPolicy(key)) {
                REGISTERED_KEYS.add(key);
            }
        }
    }

    public static boolean include(String key) {
        if (!includeByPolicy(key)) {
            return false;
        }
        if (PROTOCOL_IO_KEYS.contains(key) || REGISTERED_KEYS.contains(key)) {
            return true;
        }
        return isConventionBusinessKey(key);
    }

    private static boolean includeByPolicy(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        if (INTERNAL_KEYS.contains(key) || key.startsWith("__")) {
            return false;
        }
        return true;
    }

    /**
     * 全体 L2 已采用的业务键风格：
     * {@code transfer.receiver} / {@code bill.timePeriod} / {@code risk.ageRange} /
     * {@code compare.product1} / {@code fundPurchase.fundName} / {@code wealthInterpret.productName}；
     * {@code wealthFilter_riskLevel} / {@code wealthRecommend_riskLevel} /
     * {@code recommend_result} / {@code confirmation_result}。
     */
    static boolean isConventionBusinessKey(String key) {
        if (key == null || key.isBlank() || key.startsWith("_")) {
            return false;
        }
        int dot = key.indexOf('.');
        if (dot > 0 && dot < key.length() - 1) {
            return true;
        }
        int under = key.indexOf('_');
        return under > 0 && under < key.length() - 1;
    }
}
