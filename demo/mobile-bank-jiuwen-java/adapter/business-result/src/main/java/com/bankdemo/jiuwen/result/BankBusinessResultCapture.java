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

    private final BusinessOperationRegistry registry = new BusinessOperationRegistry();

    private final BusinessResultAccumulator accumulator;

    private final BusinessOperationProfile profile;

    /**
     * @param scope   projection scope ({@code DEMO} or {@code LIVE})
     * @param profile execution profile injected by the adapter
     */
    public BankBusinessResultCapture(String scope, BusinessOperationProfile profile) {
        this.accumulator = new BusinessResultAccumulator(scope);
        this.profile = Objects.requireNonNull(profile, "profile");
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
        return accumulator.snapshot();
    }

    @Override
    public BusinessOperationProfile profile() {
        return profile;
    }
}
