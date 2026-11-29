/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.util.Map;

/**
 * P05 身份键在 SSE 事件上的唯一写入点。
 *
 * <p>五个父键（session/turn/request/trace/attempt）加采样标记与事件序号：有真值才写，
 * 缺键如实缺省——不写空串、不写 1 占位，让求值器判 {@code missing_key} / UNDECIDED。</p>
 *
 * <p>{@code attempt_id} 只由真实重试方（agent host）下发。本地 deterministic 模式没有重试循环，
 * 这里保持 {@code null}，不能伪造。</p>
 */
final class P05WireIdentity {

    static final String SESSION_ID = "session_id";
    static final String TURN_ID = "turn_id";
    static final String REQUEST_ID = "request_id";
    static final String TRACE_ID = "trace_id";
    static final String ATTEMPT_ID = "attempt_id";
    static final String TRACE_SAMPLED = "trace_sampled";
    static final String EVENT_SEQ = "event_seq";

    private final String sessionId;
    private final String turnId;
    private final String requestId;
    private final String traceId;
    private final String attemptId;
    private final boolean traceSampled;

    private P05WireIdentity(String sessionId, String turnId, String requestId,
            String traceId, String attemptId, boolean traceSampled) {
        this.sessionId = sessionId;
        this.turnId = turnId;
        this.requestId = requestId;
        this.traceId = traceId;
        this.attemptId = attemptId;
        this.traceSampled = traceSampled;
    }

    static P05WireIdentity of(String sessionId, String turnId, String requestId,
            String traceId, String attemptId, boolean traceSampled) {
        return new P05WireIdentity(sessionId, turnId, requestId, traceId, attemptId, traceSampled);
    }

    /** 把身份键贴到事件上；事件对象通常是已排序的 {@link java.util.LinkedHashMap}。 */
    Map<String, Object> attach(Map<String, Object> event, int eventSeq) {
        put(event, SESSION_ID, sessionId);
        put(event, TURN_ID, turnId);
        put(event, REQUEST_ID, requestId);
        put(event, TRACE_ID, traceId);
        put(event, ATTEMPT_ID, attemptId);
        event.put(TRACE_SAMPLED, traceSampled);
        event.put(EVENT_SEQ, eventSeq);
        return event;
    }

    String turnId() {
        return turnId;
    }

    String traceId() {
        return traceId;
    }

    private static void put(Map<String, Object> event, String key, String value) {
        if (value != null && !value.isBlank()) {
            event.put(key, value);
        }
    }
}
