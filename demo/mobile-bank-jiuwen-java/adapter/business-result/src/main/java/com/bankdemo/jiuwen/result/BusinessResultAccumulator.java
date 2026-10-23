/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import com.openjiuwen.service.spec.dto.BusinessResultProjection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Accumulates verified operations for one request and produces an immutable projection.
 *
 * <p>Request-scoped: created by the trusted request boundary (alongside
 * {@link BusinessOperationRegistry}) and shared by every tool callback of that request.
 * It never consults a global registry or looks up by session id.</p>
 *
 * <p>Projection rules:</p>
 * <ul>
 *   <li>no accepted attempt ⇒ {@code WAITING_SOURCE} (nothing to show);</li>
 *   <li>at least one ⇒ {@code AVAILABLE} with a snapshot copy, so later mutation of the
 *       accumulator cannot change an already-read projection.</li>
 * </ul>
 *
 * @since 0.1.17
 */
public final class BusinessResultAccumulator {

    /** Extra key used to share the accumulator inside one request. */
    public static final String EXTRA_KEY = "com.bankdemo.businessResult.accumulator";

    private final String scope;

    private final List<BusinessOperationResult> operations = new ArrayList<>();

    /**
     * @param scope {@code LIVE} or {@code DEMO}; required for an AVAILABLE projection
     */
    public BusinessResultAccumulator(String scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    /**
     * Obtain the accumulator bound to this request, or {@code null} when the trusted
     * boundary did not create one.
     *
     * <p>Deliberately does <b>not</b> create a fallback instance: a lazily created singleton
     * would collect operations across requests and leak one user's business results into
     * another's projection.</p>
     *
     * @param ctx callback context
     * @return request-scoped accumulator, or {@code null}
     */
    public static BusinessResultAccumulator of(AgentCallbackContext ctx) {
        Object existing = ctx.getExtra().get(EXTRA_KEY);
        return existing instanceof BusinessResultAccumulator accumulator ? accumulator : null;
    }

    /**
     * Accept one verified attempt.
     *
     * <p>Identity is {@code operationId + attempt}, not {@code operationId}: contract §7.1 says
     * one entry is an <b>attempt</b>, so a failed attempt followed by a successful retry must
     * both survive — the root policy decides from the trusted recovery relationship, not from
     * "first write wins". A repeated callback for the same attempt is dropped; the same key with
     * different content is a controlled conflict, never a silent overwrite.</p>
     *
     * @param operation verified attempt
     * @throws IllegalStateException when the same {@code operationId + attempt} arrives with
     *                               different content
     */
    public synchronized void accept(BusinessOperationResult operation) {
        if (operation == null) {
            return;
        }
        for (BusinessOperationResult existing : operations) {
            if (existing.operationId().equals(operation.operationId())
                    && existing.attempt() == operation.attempt()) {
                if (existing.equals(operation)) {
                    return;
                }
                throw new IllegalStateException("conflicting content for attempt "
                        + operation.operationId() + "#" + operation.attempt());
            }
        }
        operations.add(operation);
    }

    /**
     * @return immutable snapshot of the current projection
     */
    public synchronized BusinessResultProjection snapshot() {
        if (operations.isEmpty()) {
            return BusinessResultProjection.waitingSource(BusinessResultProjection.REASON_NO_EXTENSION);
        }
        // The registry assigns attempts to one real operation. A retry of that same
        // operation can recover it; another operation's success cannot hide its failure.
        Map<String,BusinessOperationResult> finalAttempts = new java.util.LinkedHashMap<>();
        for (BusinessOperationResult operation : operations) {
            finalAttempts.merge(operation.operationId(), operation,
                    (left, right) -> right.attempt() > left.attempt() ? right : left);
        }
        var outcomes = new java.util.HashSet<String>();
        finalAttempts.values().forEach(value -> outcomes.add(value.outcome()));
        if (!java.util.Set.of("COMPLETED", "FAILED", "CANCELLED").containsAll(outcomes))
            throw new IllegalArgumentException("BUSINESS_RESULT_INVALID");
        String summary = outcomes.size() == 1 ? outcomes.iterator().next() : "MIXED";
        return new BusinessResultProjection(scope, summary, BusinessResultProjection.STATE_AVAILABLE, null,
                List.copyOf(operations));
    }

    /** @return detached list of accepted attempts for Task/shadow persistence */
    public synchronized List<Map<String, Object>> persistedOperations() {
        List<Map<String, Object>> value = new ArrayList<>();
        for (BusinessOperationResult operation : operations) {
            value.add(BusinessOperationRegistry.encodeResult(operation));
        }
        return value;
    }

    /** Restore accepted attempts from a trusted snapshot; duplicate identities are rejected. */
    public synchronized void restore(List<?> raw) {
        if (raw == null) return;
        for (Object item : raw) {
            accept(BusinessOperationRegistry.decodeResult(item));
        }
    }

    /** @return number of accepted operations */
    public synchronized int size() {
        return operations.size();
    }
}
