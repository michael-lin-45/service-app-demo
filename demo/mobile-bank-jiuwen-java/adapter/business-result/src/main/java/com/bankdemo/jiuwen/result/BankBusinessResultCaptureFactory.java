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

    private final String scope;

    private final BusinessOperationProfile profile;

    /**
     * @param scope projection scope ({@code DEMO} or {@code LIVE})
     */
    public BankBusinessResultCaptureFactory(String scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.profile = buildProfile();
    }

    @Override
    public BusinessResultCapture create(String conversationId) {
        return new BankBusinessResultCapture(scope, profile);
    }

    /** @return the adapter-injected execution profile */
    public BusinessOperationProfile profile() {
        return profile;
    }

    private static BusinessOperationProfile buildProfile() {
        Map<String, BusinessOperationProfile.Entry> entries = new LinkedHashMap<>();
        for (String toolName : BankBusinessResultBindings.registeredTools()) {
            BankBusinessResultBindings.OperationBinding binding =
                    BankBusinessResultBindings.find(toolName).orElseThrow();
            entries.put(toolName, new BusinessOperationProfile.Entry(
                    List.of(),
                    List.of(),
                    binding.requiredFields(),
                    binding.receiptFields(),
                    Map.of()));
        }
        return BusinessOperationProfile.of(entries);
    }
}
