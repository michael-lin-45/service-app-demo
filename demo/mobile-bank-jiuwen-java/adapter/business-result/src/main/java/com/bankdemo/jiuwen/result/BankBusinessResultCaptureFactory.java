/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.spi.BusinessOperationProfile;
import com.openjiuwen.service.spec.spi.BusinessResultCapture;
import com.openjiuwen.service.spec.spi.BusinessResultCaptureFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Trusted factory for the bank demo capture.
 *
 * <p>Wired by {@link BusinessResultAutoConfiguration}, i.e. by the deployment that owns the
 * adapter — not by a rail and not from request metadata. The profile is built once from the
 * approved tool bindings; an unregistered tool stays unknown instead of being guessed.</p>
 *
 * @since 0.1.17
 */
public final class BankBusinessResultCaptureFactory implements BusinessResultCaptureFactory {
    static final String RUNTIME_DELEGATE_TOOL = "a2a_delegate";

    private final String scope;
    private final BankMoneyExecutionPolicy moneyPolicy;

    private final BusinessOperationProfile profile;

    /**
     * @param scope projection scope ({@code DEMO} or {@code LIVE})
     */
    public BankBusinessResultCaptureFactory(String scope) {
        this(scope, null);
    }

    public BankBusinessResultCaptureFactory(String scope, BankMoneyExecutionPolicy moneyPolicy) {
        if (moneyPolicy != null && !"DEMO".equals(scope)) throw new IllegalArgumentException("BANK_MONEY_SCOPE_INVALID");
        this.moneyPolicy = moneyPolicy;
        this.scope = Objects.requireNonNull(scope, "scope");
        this.profile = buildProfile();
    }

    @Override
    public BusinessResultCapture create(String conversationId) {
        return new BankBusinessResultCapture(scope, profile, moneyPolicy);
    }

    @Override
    public BankBusinessResultCapture restore(String conversationId, Map<String, Object> snapshot) {
        return restore(snapshot);
    }

    /**
     * Restore a capture from a detached Task/shadow snapshot. The profile always comes from
     * this deployment factory; a snapshot field can never inject or widen the profile.
     *
     * @param snapshot trusted snapshot produced by {@link BankBusinessResultCapture#snapshot()}
     * @return restored capture
     */
    public BankBusinessResultCapture restore(Map<?, ?> snapshot) {
        return BankBusinessResultCapture.restore(scope, profile, snapshot, moneyPolicy);
    }

    /** @return the adapter-injected execution profile */
    public BusinessOperationProfile profile() {
        return profile;
    }

    /** A current-request refusal, never a replacement for the lost operation history. */
    @Override
    public BusinessResultCapture onRestoreRejected(String conversationId) {
        if (moneyPolicy == null) return null;
        var failure = new com.openjiuwen.service.spec.dto.AgentFailureDescriptor(
                "BANK_MONEY_CAPTURE_REQUIRED", null, false);
        return new BusinessResultCapture() {
            public com.openjiuwen.service.spec.dto.BusinessResultProjection projection() {
                return com.openjiuwen.service.spec.dto.BusinessResultProjection.waitingSource("NO_EXTENSION");
            }
            public BusinessOperationProfile profile() { return profile; }
            public String scope() { return scope; }
            public com.openjiuwen.service.spec.dto.AgentFailureDescriptor beforeExecutionFailure() { return failure; }
            public com.openjiuwen.service.spec.dto.AgentFailureDescriptor failureCandidate(
                    com.openjiuwen.service.spec.dto.BusinessResultProjection ignored) { return failure; }
            // Default snapshot() is null: refusals are not persisted or restored.
        };
    }

    BankMoneyExecutionPolicy moneyPolicy() { return moneyPolicy; }

    private static BusinessOperationProfile buildProfile() {
        Map<String, BusinessOperationProfile.Entry> entries = new LinkedHashMap<>();
        for (String toolName : BankBusinessResultBindings.registeredTools()) {
            BankBusinessResultBindings.OperationBinding binding =
                    BankBusinessResultBindings.find(toolName).orElseThrow();
            entries.put(toolName, new BusinessOperationProfile.Entry(
                    List.of(toolName),
                    List.of(),
                    binding.requiredFields(),
                    binding.receiptFields(),
                    Map.of()));
        }
        // Runtime emits this name for a required registered dispatch that could not reach
        // its leaf. This policy entry grants no local projection binding or success receipt.
        entries.put(RUNTIME_DELEGATE_TOOL, new BusinessOperationProfile.Entry(
                List.of(RUNTIME_DELEGATE_TOOL), List.of(), List.of(), List.of(), Map.of()));
        return BusinessOperationProfile.of(entries);
    }
}
