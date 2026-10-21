/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Request-scoped registry of business operations, keyed by <b>real execution identity</b>.
 *
 * <p>1021 review corrections applied here:</p>
 * <ul>
 *   <li>execution identity is the kernel-allocated {@code executionOrdinal}, never an object
 *       address or a callback count;</li>
 *   <li>{@link #claimExecution(int)} is the atomic gate: a repeated callback for the same
 *       execution returns {@code false} and the caller must <b>not</b> project or emit again;</li>
 *   <li>an operation is registered <b>before</b> the real tool call (also for tools without
 *       confirmation), not only in {@code afterToolCall};</li>
 *   <li>the wait start is written only when a real interrupt happens, and only once;</li>
 *   <li>a missing execution ordinal means "no trustworthy identity" — callers must skip
 *       rather than invent one, and there is no sentinel bucket.</li>
 * </ul>
 *
 * <p>Scope: one registry per request/invocation. {@code executionOrdinal} is unique inside an
 * invocation; a new invocation must use a new registry.</p>
 *
 * @since 0.1.17
 */
public final class BusinessOperationRegistry {

    /** Key under which the registry travels on {@code AgentCallbackContext#getExtra()}. */
    public static final String EXTRA_KEY = "com.bankdemo.businessResult.operationRegistry";

    private static final class Operation {
        private final String operationId;
        private final String toolName;
        private final AtomicInteger attempts = new AtomicInteger();
        private volatile Long waitStartNanos;

        private Operation(String operationId, String toolName) {
            this.operationId = operationId;
            this.toolName = toolName;
        }
    }

    private final Map<String, Operation> byToolCallId = new ConcurrentHashMap<>();

    /**
     * Execution identities already claimed; the atomic idempotency gate.
     *
     * <p>Key is {@code ordinal:retryAttempt}: the kernel keeps the same ordinal across its
     * internal {@code RetryRequest} loop and only bumps {@code retryAttempt}, so a real retry
     * must be a new identity while a repeated callback keeps the old one.</p>
     */
    private final Set<String> claimedExecutions = ConcurrentHashMap.newKeySet();

    /** Frozen projection per execution ordinal; first write wins. */
    private final Map<String, BusinessOperationResult> frozenByOrdinal = new ConcurrentHashMap<>();

    private long sequence;

    /**
     * Obtain the registry for this request, creating it on first use.
     *
     * @param ctx callback context
     * @return registry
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

    /**
     * Register the operation before the real tool call.
     *
     * @param toolCallId actual tool-call id; blank is rejected by returning {@code null}
     * @param toolName   actual tool name
     * @return stable operation id, or {@code null} when the identity is unusable
     */
    public String registerAtStart(String toolCallId, String toolName) {
        if (toolCallId == null || toolCallId.isBlank()) {
            return null;
        }
        Operation operation = byToolCallId.computeIfAbsent(toolCallId,
                id -> new Operation(nextOperationId(), toolName));
        return operation.operationId;
    }

    /**
     * Atomically claim one real execution.
     *
     * @param executionOrdinal kernel-allocated ordinal, unique inside this invocation
     * @return {@code true} only for the first claim; the caller must skip projection otherwise
     */
    public boolean claimExecution(int executionOrdinal, int retryAttempt) {
        return claimedExecutions.add(executionOrdinal + ":" + retryAttempt);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return whether the first attempt of this execution may be claimed
     */
    public boolean claimExecution(int executionOrdinal) {
        return claimExecution(executionOrdinal, 0);
    }

    /**
     * Count a real attempt for the operation and return its number.
     *
     * @param toolCallId actual tool-call id
     * @return 1-based attempt number
     */
    public int beginAttempt(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? 1 : operation.attempts.incrementAndGet();
    }

    /**
     * @param toolCallId actual tool-call id
     * @return registered operation id, or {@code null}
     */
    public String operationIdOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? null : operation.operationId;
    }

    /**
     * Freeze the projection for an execution; only the first value is kept.
     *
     * @param executionOrdinal execution ordinal
     * @param result           projected operation
     * @return the frozen value (the existing one when already frozen)
     */
    public BusinessOperationResult freeze(int executionOrdinal, int retryAttempt,
            BusinessOperationResult result) {
        String key = executionOrdinal + ":" + retryAttempt;
        BusinessOperationResult existing = frozenByOrdinal.putIfAbsent(key, result);
        return existing != null ? existing : result;
    }

    /**
     * @param executionOrdinal execution ordinal
     * @param result           projected operation
     * @return frozen value for the first attempt
     */
    public BusinessOperationResult freeze(int executionOrdinal, BusinessOperationResult result) {
        return freeze(executionOrdinal, 0, result);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return frozen projection, or {@code null}
     */
    public BusinessOperationResult frozenOf(int executionOrdinal, int retryAttempt) {
        return frozenByOrdinal.get(executionOrdinal + ":" + retryAttempt);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return frozen value for the first attempt
     */
    public BusinessOperationResult frozenOf(int executionOrdinal) {
        return frozenOf(executionOrdinal, 0);
    }

    /**
     * Record the wait start at a <b>real interrupt</b>; later calls are ignored.
     *
     * @param toolCallId actual tool-call id
     * @param nanoTime   monotonic reading
     */
    public void markWaitStart(String toolCallId, long nanoTime) {
        Operation operation = byToolCallId.get(toolCallId);
        if (operation == null) {
            return;
        }
        synchronized (operation) {
            if (operation.waitStartNanos == null) {
                operation.waitStartNanos = nanoTime;
            }
        }
    }

    /**
     * @param toolCallId actual tool-call id
     * @param nowNanos   current monotonic reading
     * @return real wait in ms, or {@code null} when no trustworthy start exists or the clock
     *         moved backwards
     */
    public Long waitMillis(String toolCallId, long nowNanos) {
        Operation operation = byToolCallId.get(toolCallId);
        if (operation == null || operation.waitStartNanos == null) {
            return null;
        }
        long delta = nowNanos - operation.waitStartNanos;
        return delta < 0 ? null : delta / 1_000_000L;
    }

    /**
     * Clear the wait start once a verdict is reached.
     *
     * @param toolCallId actual tool-call id
     */
    public void clearWaitStart(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        if (operation != null) {
            synchronized (operation) {
                operation.waitStartNanos = null;
            }
        }
    }

    /** @return number of tracked operations */
    public int size() {
        return byToolCallId.size();
    }

    private synchronized String nextOperationId() {
        sequence++;
        return "op-" + Long.toUnsignedString(System.nanoTime(), 36) + "-" + sequence;
    }
}
