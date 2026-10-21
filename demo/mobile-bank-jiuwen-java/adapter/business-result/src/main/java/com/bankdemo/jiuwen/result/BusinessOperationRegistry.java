/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Request-scoped registry of business operations.
 *
 * <p>Design constraints from the 1021 review:</p>
 * <ul>
 *   <li>an operation id is allocated <b>before</b> the real execution, at the first
 *       confirmation interrupt, and reused by confirm / cancel / execution / replay;</li>
 *   <li>a real retry (same tool-call id executed again) keeps the same operation id but
 *       gets a <b>new attempt</b>; callback repetition alone never increases the attempt;</li>
 *   <li>the wait start is bound to the operation, so a resumed callback reads the original
 *       instant instead of re-initializing it; a missing start yields {@code null}, never a
 *       near-zero fake;</li>
 *   <li>instances are request-scoped (held by the callback context), never a global
 *       singleton and never looked up by bare session id.</li>
 * </ul>
 *
 * @since 0.1.17
 */
public final class BusinessOperationRegistry {

    /** Key under which the registry travels on {@link com.openjiuwen.core.singleagent.rail.AgentCallbackContext#getExtra()}. */
    public static final String EXTRA_KEY = "com.bankdemo.businessResult.operationRegistry";

    /**
     * One tracked operation.
     *
     * @param operationId   stable server-generated id
     * @param toolName      actual tool name
     * @param attempt       attempt number of the real execution
     * @param waitStartNanos original wait start (monotonic, same JVM only), or {@code null}
     */
    private static final class Entry {
        private final String operationId;
        private final String toolName;
        private final AtomicInteger attempt = new AtomicInteger(0);
        private volatile Long waitStartNanos;

        /** Last projected result identity, used to ignore repeated callbacks. */
        private volatile Object lastResult;

        private Entry(String operationId, String toolName) {
            this.operationId = operationId;
            this.toolName = toolName;
        }
    }

    private final Map<String, Entry> byToolCallId = new ConcurrentHashMap<>();

    private long sequence;

    /**
     * Register (or reuse) the operation for a tool call.
     *
     * <p>Idempotent: confirm / cancel / execution / replay for the same tool-call id get the
     * same operation id, so one business operation is never split into two.</p>
     *
     * @param toolCallId actual tool-call id
     * @param toolName   actual tool name
     * @return stable operation id
     */
    public String registerOrReuse(String toolCallId, String toolName) {
        Entry entry = byToolCallId.computeIfAbsent(key(toolCallId),
                id -> new Entry(nextOperationId(), toolName));
        return entry.operationId;
    }

    /**
     * @param toolCallId actual tool-call id
     * @return registered operation id, or {@code null} when unknown
     */
    public String operationIdOf(String toolCallId) {
        Entry entry = byToolCallId.get(key(toolCallId));
        return entry == null ? null : entry.operationId;
    }

    /**
     * Start a real execution attempt for the operation.
     *
     * <p>Called once per <b>real</b> execution. A retry gets attempt 2, 3, …; repeated
     * callbacks for the same execution do not.</p>
     *
     * @param toolCallId actual tool-call id
     * @return 1-based attempt number
     */
    public int beginAttempt(String toolCallId) {
        Entry entry = byToolCallId.get(key(toolCallId));
        return entry == null ? 1 : entry.attempt.incrementAndGet();
    }

    /**
     * Record the wait start at the first real interrupt. Later calls are ignored so a resumed
     * callback cannot overwrite the original instant.
     *
     * @param toolCallId   actual tool-call id
     * @param nanoTime     monotonic clock reading
     */
    public void markWaitStart(String toolCallId, long nanoTime) {
        Entry entry = byToolCallId.get(key(toolCallId));
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entry.waitStartNanos == null) {
                entry.waitStartNanos = nanoTime;
            }
        }
    }

    /**
     * @param toolCallId actual tool-call id
     * @param nowNanos   current monotonic reading
     * @return real wait in milliseconds, or {@code null} when no trustworthy start exists or
     *         the clock moved backwards
     */
    public Long waitMillis(String toolCallId, long nowNanos) {
        Entry entry = byToolCallId.get(key(toolCallId));
        if (entry == null || entry.waitStartNanos == null) {
            return null;
        }
        long delta = nowNanos - entry.waitStartNanos;
        if (delta < 0) {
            return null;
        }
        return delta / 1_000_000L;
    }

    /**
     * Clear the wait start once a verdict is reached, so a later operation on the same
     * tool-call id starts fresh.
     *
     * @param toolCallId actual tool-call id
     */
    public void clearWaitStart(String toolCallId) {
        Entry entry = byToolCallId.get(key(toolCallId));
        if (entry != null) {
            synchronized (entry) {
                entry.waitStartNanos = null;
            }
        }
    }

    /**
     * @param toolCallId actual tool-call id
     * @return current attempt number (0 before any real execution)
     */
    public int attemptOf(String toolCallId) {
        Entry entry = byToolCallId.get(key(toolCallId));
        return entry == null ? 0 : entry.attempt.get();
    }

    /**
     * Whether this result is the first projection for the operation.
     *
     * <p>Repeated callbacks carry the <b>same</b> result object, so they are ignored;
     * a real retry produces a new object and counts as a new attempt.</p>
     *
     * @param toolCallId actual tool-call id
     * @param result     the result object about to be projected
     * @return {@code true} the first time, {@code false} for repeated callbacks
     */
    public boolean markFirstProjectionFor(String toolCallId, Object result) {
        Entry entry = byToolCallId.get(key(toolCallId));
        if (entry == null) {
            return true;
        }
        synchronized (entry) {
            if (entry.lastResult == result) {
                return false;
            }
            entry.lastResult = result;
            return true;
        }
    }

    /** @return number of tracked operations (for tests and diagnostics) */
    public int size() {
        return byToolCallId.size();
    }

    /**
     * Obtain the request-scoped registry from a callback context, creating it on first use.
     *
     * <p>The instance travels on {@code ctx.getExtra()}, so it is bound to the request
     * rather than to a global singleton, and it is never looked up by session id.</p>
     *
     * @param ctx callback context
     * @return registry for this request
     */
    public static BusinessOperationRegistry of(AgentCallbackContext ctx) {
        Object existing = ctx.getExtra().get(EXTRA_KEY);
        if (existing instanceof BusinessOperationRegistry registry) {
            return registry;
        }
        BusinessOperationRegistry created = new BusinessOperationRegistry();
        ctx.getExtra().put(EXTRA_KEY, created);
        return created;
    }

    private static String key(String toolCallId) {
        return toolCallId == null || toolCallId.isBlank() ? "<unknown>" : toolCallId;
    }

    private synchronized String nextOperationId() {
        sequence++;
        return "op-" + Long.toUnsignedString(System.nanoTime(), 36) + "-" + sequence;
    }
}
