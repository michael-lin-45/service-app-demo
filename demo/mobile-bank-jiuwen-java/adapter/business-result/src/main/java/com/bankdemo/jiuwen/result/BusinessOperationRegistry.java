/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        /**
         * 已登记操作当前所处的业务尝试号。
         *
         * <p>登记即处于第 1 次尝试：取消引用的是"这次被否定的尝试"，它<b>不是</b>一次工具执行，
         * 所以不能为它调用 beginAttempt 冒一次执行计数，也不能返回 0。
         * {@link #beginAttempt} 以 getAndIncrement 语义把下一个真实执行记到当前号上。</p>
         */
        private final AtomicInteger attempts = new AtomicInteger(1);
        private volatile Long waitStartNanos;
        private volatile String confirmationDecision;
        private volatile Long confirmationWaitMs;

        private Operation(String operationId, String toolName) {
            this.operationId = operationId;
            this.toolName = toolName;
        }
    }

    private final Map<String, Operation> byToolCallId = new ConcurrentHashMap<>();

    /**
     * Execution identities already claimed; the atomic idempotency gate.
     *
     * <p>Key is {@code invocationId|ordinal}: the kernel keeps the same ordinal across its
     * internal {@code RetryRequest} loop and only bumps {@code retryAttempt}, so a real retry
     * is a new identity while a repeated callback keeps the old one. A resumed capture can
     * span several internal invocations, and <b>each invocation restarts its ordinals at 0</b>
     * — keying on the ordinal alone would treat the second invocation's first execution as
     * "already frozen" and silently drop its result.</p>
     */
    private final Set<String> claimedExecutions = ConcurrentHashMap.newKeySet();

    /** Frozen projection per {@code invocationId|ordinal}; first write wins. */
    private final Map<String, BusinessOperationResult> frozenByExecution = new ConcurrentHashMap<>();

    private static String executionKey(String invocationId, int executionOrdinal) {
        return (invocationId == null ? "" : invocationId) + "|" + executionOrdinal;
    }

    private long sequence;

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
     * Atomically claim one real execution of one invocation.
     *
     * @param invocationId     kernel invocation id; {@code null} only for legacy component use
     * @param executionOrdinal kernel-allocated ordinal, unique inside that invocation
     * @return {@code true} only for the first claim; the caller must skip projection otherwise
     */
    public boolean claimExecution(String invocationId, int executionOrdinal) {
        return claimedExecutions.add(executionKey(invocationId, executionOrdinal));
    }

    /**
     * Claim one execution without an invocation scope (component tests only).
     *
     * @param executionOrdinal execution ordinal
     * @return {@code true} only for the first claim
     */
    public boolean claimExecution(int executionOrdinal) {
        return claimExecution(null, executionOrdinal);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return whether the first attempt of this execution may be claimed
     */


    /**
     * Count a real attempt for the operation and return its number.
     *
     * <p>Only real tool executions may call this. A registered-but-not-executed operation is
     * already on attempt 1, so a cancellation can reference a legal attempt without ever
     * counting a fake execution.</p>
     *
     * @param toolCallId actual tool-call id
     * @return 1-based attempt number
     */
    public int beginAttempt(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? 1 : operation.attempts.getAndIncrement();
    }

    /**
     * Current (planned or executing) attempt of the operation without counting a new one.
     *
     * <p>取消是对"当前这次尝试"的否定，必须与工具执行共用同一 attempt 号；</p>
     *
     * @param toolCallId actual tool-call id
     * @return 1-based attempt number, never 0
     */
    public int attemptOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? 1 : operation.attempts.get();
    }

    /**
     * Freeze the confirmation decision and wait of one operation.
     *
     * <p>CONFIRMED does not mean the tool succeeded: the decision and the wait are metadata
     * of the operation, carried to the later real execution result. The first write wins, so
     * a replay of the same confirmation cannot change the recorded facts.</p>
     *
     * @param toolCallId actual tool-call id
     * @param decision   observed decision
     * @param waitMs     real wait in milliseconds, {@code null} when unmeasured
     */
    public void recordConfirmation(String toolCallId, String decision, Long waitMs) {
        Operation operation = byToolCallId.get(toolCallId);
        if (operation == null || decision == null) {
            return;
        }
        synchronized (operation) {
            if (operation.confirmationDecision == null) {
                operation.confirmationDecision = decision;
                operation.confirmationWaitMs = waitMs;
            }
        }
    }

    /**
     * @param toolCallId actual tool-call id
     * @return recorded confirmation decision, or {@code null}
     */
    public String confirmationDecisionOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? null : operation.confirmationDecision;
    }

    /**
     * @param toolCallId actual tool-call id
     * @return recorded confirmation wait in ms, or {@code null}
     */
    public Long confirmationWaitOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? null : operation.confirmationWaitMs;
    }

    /** Registered original tool name; used to reject a reused call with another tool. */
    String toolNameOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? null : operation.toolName;
    }

    /** @return registered operation id, or {@code null} */
    public String operationIdOf(String toolCallId) {
        Operation operation = byToolCallId.get(toolCallId);
        return operation == null ? null : operation.operationId;
    }

    /**
     * Freeze the projection of one execution; only the first value is kept.
     *
     * @param invocationId     kernel invocation id
     * @param executionOrdinal execution ordinal
     * @param result           projected operation
     * @return the frozen value (the existing one when already frozen)
     */
    public BusinessOperationResult freeze(String invocationId, int executionOrdinal,
            BusinessOperationResult result) {
        String key = executionKey(invocationId, executionOrdinal);
        BusinessOperationResult existing = frozenByExecution.putIfAbsent(key, result);
        return existing != null ? existing : result;
    }

    /**
     * Freeze without an invocation scope (component tests only).
     *
     * @param executionOrdinal execution ordinal
     * @param result           projected operation
     * @return the frozen value
     */
    public BusinessOperationResult freeze(int executionOrdinal, BusinessOperationResult result) {
        return freeze(null, executionOrdinal, result);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @param result           projected operation
     * @return frozen value for the first attempt
     */


    /**
     * @param invocationId     kernel invocation id
     * @param executionOrdinal execution ordinal
     * @return frozen projection, or {@code null}
     */
    public BusinessOperationResult frozenOf(String invocationId, int executionOrdinal) {
        return frozenByExecution.get(executionKey(invocationId, executionOrdinal));
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return frozen projection without an invocation scope, or {@code null}
     */
    public BusinessOperationResult frozenOf(int executionOrdinal) {
        return frozenOf(null, executionOrdinal);
    }

    /**
     * @param executionOrdinal execution ordinal
     * @return frozen value for the first attempt
     */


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

    /**
     * Serializable snapshot of the request-scoped registry.
     *
     * <p>Monotonic wait nanos are intentionally absent: they are process-local and must
     * never be replayed after a restart. Frozen wait milliseconds are persisted because
     * they were already a trusted, wall-clock fact.</p>
     *
     * @return detached map suitable for Task metadata
     */
    public synchronized Map<String, Object> snapshot() {
        List<Map<String, Object>> operations = new ArrayList<>();
        byToolCallId.forEach((toolCallId, operation) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("toolCallId", toolCallId);
            value.put("operationId", operation.operationId);
            value.put("toolName", operation.toolName);
            value.put("attempt", operation.attempts.get());
            if (operation.confirmationDecision != null) {
                value.put("confirmationDecision", operation.confirmationDecision);
            }
            if (operation.confirmationWaitMs != null) {
                value.put("confirmationWaitMs", operation.confirmationWaitMs);
            }
            operations.add(value);
        });
        List<Map<String, Object>> frozen = new ArrayList<>();
        frozenByExecution.forEach((key, result) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("key", key);
            value.put("result", encodeResult(result));
            frozen.add(value);
        });
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("operations", operations);
        snapshot.put("claimed", List.copyOf(claimedExecutions));
        snapshot.put("frozen", frozen);
        return snapshot;
    }

    /**
     * Restore a registry from a trusted Task/shadow snapshot.
     *
     * @param raw detached snapshot
     * @return restored registry
     */
    public static BusinessOperationRegistry restore(Map<?, ?> raw) {
        if (raw == null || !raw.keySet().stream().allMatch(key -> Set.of("operations", "claimed", "frozen").contains(String.valueOf(key)))) {
            throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        }
        BusinessOperationRegistry registry = new BusinessOperationRegistry();
        Object operations = raw.get("operations");
        if (!(operations instanceof List<?> list)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> value)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
            String toolCallId = text(value.get("toolCallId"));
            String operationId = text(value.get("operationId"));
            String toolName = text(value.get("toolName"));
            int attempt = integer(value.get("attempt"));
            if (attempt < 1) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
            Operation operation = new Operation(operationId, toolName);
            operation.attempts.set(attempt);
            Object decision = value.get("confirmationDecision");
            if (decision != null) operation.confirmationDecision = text(decision);
            Object wait = value.get("confirmationWaitMs");
            if (wait != null) operation.confirmationWaitMs = longValue(wait);
            if (registry.byToolCallId.putIfAbsent(toolCallId, operation) != null) {
                throw new IllegalArgumentException("DUPLICATE_OPERATION_ID");
            }
        }
        Object claimed = raw.get("claimed");
        if (!(claimed instanceof List<?> keys)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        for (Object key : keys) {
            String executionKey = text(key);
            if (!registry.claimedExecutions.add(executionKey)) {
                throw new IllegalArgumentException("DUPLICATE_EXECUTION_KEY");
            }
        }
        Object frozen = raw.get("frozen");
        if (!(frozen instanceof List<?> entries)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> entry)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
            if (registry.frozenByExecution.putIfAbsent(text(entry.get("key")), decodeResult(entry.get("result"))) != null) {
                throw new IllegalArgumentException("DUPLICATE_EXECUTION_KEY");
            }
        }
        return registry;
    }

    static Map<String, Object> encodeResult(BusinessOperationResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("operationId", result.operationId());
        value.put("toolCallId", result.toolCallId());
        value.put("attempt", result.attempt());
        value.put("toolName", result.toolName());
        value.put("outcome", result.outcome());
        putIfNotNull(value, "resultCode", result.resultCode());
        putIfNotNull(value, "codeSource", result.codeSource());
        putIfNotNull(value, "confirmationDecision", result.confirmationDecision());
        putIfNotNull(value, "confirmationWaitMs", result.confirmationWaitMs());
        putIfNotNull(value, "receiptKind", result.receiptKind());
        value.put("receipt", new LinkedHashMap<>(result.receipt()));
        return value;
    }

    static BusinessOperationResult decodeResult(Object raw) {
        if (!(raw instanceof Map<?, ?> value)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        if (!value.keySet().stream().allMatch(key -> Set.of("operationId", "toolCallId", "attempt", "toolName",
                "outcome", "resultCode", "codeSource", "confirmationDecision", "confirmationWaitMs",
                "receiptKind", "receipt").contains(String.valueOf(key)))) {
            throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        }
        int attempt = integer(value.get("attempt"));
        @SuppressWarnings("unchecked")
        Map<String, Object> receipt = value.get("receipt") instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
        Object wait = value.get("confirmationWaitMs");
        return new BusinessOperationResult(text(value.get("operationId")), text(value.get("toolCallId")), attempt,
                text(value.get("toolName")), text(value.get("outcome")),
                optionalText(value.get("resultCode")), optionalText(value.get("codeSource")),
                optionalText(value.get("confirmationDecision")), wait == null ? null : longValue(wait),
                optionalText(value.get("receiptKind")), receipt);
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) map.put(key, value);
    }

    private static String text(Object value) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 256) {
            throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        }
        return text;
    }

    private static String optionalText(Object value) {
        return value == null ? null : text(value);
    }

    private static long longValue(Object value) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        try {
            return new java.math.BigDecimal(String.valueOf(number)).longValueExact();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        }
    }

    private static int integer(Object value) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        try {
            return new java.math.BigDecimal(String.valueOf(number)).intValueExact();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("INVALID_REGISTRY_SNAPSHOT");
        }
    }

    private synchronized String nextOperationId() {
        sequence++;
        return "op-" + Long.toUnsignedString(System.nanoTime(), 36) + "-" + sequence;
    }
}
