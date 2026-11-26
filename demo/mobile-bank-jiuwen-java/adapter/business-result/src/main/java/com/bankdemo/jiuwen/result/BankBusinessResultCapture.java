/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.BusinessResultProjection;
import com.openjiuwen.service.spec.spi.BusinessOperationProfile;
import com.openjiuwen.service.spec.spi.BusinessResultCapture;

import java.util.Objects;

/**
 * Request-scoped capture for the bank demo: one object owns the operation registry, the
 * accumulator and the execution profile.
 *
 * <p>Why one object: an operation id, its attempt and its projection must never come from
 * three independent sources. The rail reads the registry and the accumulator from here, so a
 * request can never project into another request's accumulator.</p>
 *
 * <p>Created or restored only by the trusted entry (the request boundary). A rail must not
 * construct one, and a missing capture means {@code WAITING_SOURCE}.</p>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultCapture implements BusinessResultCapture {

    private final BusinessOperationRegistry registry;

    private final BusinessResultAccumulator accumulator;

    private final BusinessOperationProfile profile;

    private final String scope;
    private final BankMoneyExecutionPolicy moneyPolicy;
    private final boolean restored;
    private final java.util.concurrent.atomic.AtomicReference<String> recommendationDiagnostic = new java.util.concurrent.atomic.AtomicReference<>();
    private final BankModelFailures modelFailures = new BankModelFailures();
    private final java.util.concurrent.atomic.AtomicReference<com.openjiuwen.service.spec.dto.AgentFailureDescriptor>
            moneyFailure = new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * @param scope   projection scope ({@code DEMO} or {@code LIVE})
     * @param profile execution profile injected by the adapter
     */
    public BankBusinessResultCapture(String scope, BusinessOperationProfile profile) {
        this(scope, profile, null);
    }

    BankBusinessResultCapture(String scope, BusinessOperationProfile profile, BankMoneyExecutionPolicy moneyPolicy) {
        this.moneyPolicy = moneyPolicy;
        this.restored = false;
        this.registry = new BusinessOperationRegistry();
        this.accumulator = new BusinessResultAccumulator(scope);
        this.profile = Objects.requireNonNull(profile, "profile");
        this.scope = scope;
    }

    BankBusinessResultCapture(String scope, BusinessOperationProfile profile,
            BusinessOperationRegistry registry, BusinessResultAccumulator accumulator) {
        this(scope, profile, registry, accumulator, null);
    }

    BankBusinessResultCapture(String scope, BusinessOperationProfile profile,
            BusinessOperationRegistry registry, BusinessResultAccumulator accumulator,
            BankMoneyExecutionPolicy moneyPolicy) {
        this.moneyPolicy = moneyPolicy;
        this.restored = true;
        this.scope = Objects.requireNonNull(scope, "scope");
        this.profile = Objects.requireNonNull(profile, "profile");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.accumulator = Objects.requireNonNull(accumulator, "accumulator");
    }

    /** @return the request-scoped operation registry */
    public BusinessOperationRegistry registry() {
        return registry;
    }

    /** @return the request-scoped accumulator */
    public BusinessResultAccumulator accumulator() {
        return accumulator;
    }

    @Override
    public BusinessResultProjection projection() {
        var value = accumulator.snapshot();
        String reason = recommendationDiagnostic.get();
        // NOT_ENABLED remains an internal/restorable diagnostic; the pinned SDK wire enum uses NO_EXTENSION.
        String wireReason = "NOT_ENABLED".equals(reason) ? "NO_EXTENSION" : reason;
        return reason == null ? value : new BusinessResultProjection(value.scope(), value.summary(),
                "WAITING_SOURCE", wireReason, value.operations());
    }

    /** Deployment scope for runtime-synthesized remote failures (REMOTE_ERROR_CODE). */
    @Override
    public String scope() {
        return scope;
    }

    /**
     * Serializable snapshot of the whole request state: registry (operations, attempts,
     * confirmation, frozen entries, claimed executions) plus accepted projections.
     *
     * <p>No monotonic nanos are included. The profile is not stored here either: restore
     * must re-inject it from the deployment factory, never trust a Task field.</p>
     *
     * @return detached snapshot
     */
    @Override
    public java.util.Map<String, Object> snapshot() {
        java.util.Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("version", "1");
        value.put("scope", scope);
        value.put("registry", registry.snapshot());
        value.put("accumulator", accumulator.persistedOperations());
        if (recommendationDiagnostic.get() != null) value.put("recommendationDiagnostic", recommendationDiagnostic.get());
        return value;
    }

    static BankBusinessResultCapture restore(String scope, BusinessOperationProfile profile,
            java.util.Map<?, ?> snapshot, BankMoneyExecutionPolicy moneyPolicy) {
        if (snapshot == null || !"1".equals(snapshot.get("version"))
                || !snapshot.keySet().stream().allMatch(key ->
                        java.util.Set.of("version", "scope", "registry", "accumulator", "recommendationDiagnostic").contains(String.valueOf(key)))
                || !scope.equals(snapshot.get("scope"))
                || !(snapshot.get("registry") instanceof java.util.Map<?, ?> registrySnapshot)
                || !(snapshot.get("accumulator") instanceof java.util.List<?> operations)) {
            throw new IllegalArgumentException("INVALID_CAPTURE_SNAPSHOT");
        }
        BusinessOperationRegistry restoredRegistry = BusinessOperationRegistry.restore(registrySnapshot);
        BusinessResultAccumulator restoredAccumulator = new BusinessResultAccumulator(scope);
        restoredAccumulator.restore(operations);
        var capture = new BankBusinessResultCapture(scope, profile, restoredRegistry, restoredAccumulator, moneyPolicy);
        Object diagnostic = snapshot.get("recommendationDiagnostic");
        if (diagnostic != null) {
            if (!(diagnostic instanceof String reason) || !java.util.Set.of("NOT_ENABLED", "INVALID_EXTENSION").contains(reason))
                throw new IllegalArgumentException("INVALID_CAPTURE_SNAPSHOT");
            capture.recommendationDiagnostic.set(reason);
        }
        return capture;
    }

    boolean recommendationEnabled() {
        return "DEMO".equals(scope) && "AVAILABLE".equals(BusinessOperationProfile.resolve(
                profile, BankBusinessResultBindings.RECOMMEND_WEALTH).state());
    }

    void recordRecommendationDiagnostic(String reason) {
        if (!java.util.Set.of("NOT_ENABLED", "INVALID_EXTENSION").contains(reason)) throw new IllegalArgumentException("INVALID_DIAGNOSTIC");
        recommendationDiagnostic.compareAndSet(null, reason);
    }

    BankMoneyExecutionPolicy moneyPolicy() { return moneyPolicy; }
    boolean restored() { return restored; }
    BankModelFailures modelFailures() { return modelFailures; }
    void recordMoneyFailure(String code) {
        moneyFailure.compareAndSet(null, new com.openjiuwen.service.spec.dto.AgentFailureDescriptor(code, null, false));
    }

    @Override
    public BusinessOperationProfile profile() {
        return profile;
    }

    @Override
    public com.openjiuwen.service.spec.dto.AgentFailureDescriptor failureCandidate(BusinessResultProjection projection) {
        var failure = moneyFailure.get();
        if (failure != null) return failure;
        failure = new BankBusinessSettlementPolicy(profile).failureCandidate(projection);
        return failure != null ? failure : modelFailures.candidate();
    }
}
