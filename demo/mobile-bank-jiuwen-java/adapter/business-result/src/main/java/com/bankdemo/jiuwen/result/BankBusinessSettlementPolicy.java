/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;
import com.openjiuwen.service.spec.dto.BusinessResultProjection;
import com.openjiuwen.service.spec.spi.BusinessOperationProfile;
import java.util.LinkedHashMap;
import java.util.Map;

/** Proposes only real required-operation failures; never settles a root or parses an answer. */
public final class BankBusinessSettlementPolicy {
    private final BusinessOperationProfile profile;
    public BankBusinessSettlementPolicy(BusinessOperationProfile profile) { this.profile = profile; }

    public AgentFailureDescriptor failureCandidate(BusinessResultProjection projection) {
        if (projection == null) return null;
        Map<String,BusinessOperationResult> finalAttempts = new LinkedHashMap<>();
        for (var operation : projection.operations()) {
            finalAttempts.merge(operation.operationId(), operation,
                (left,right) -> right.attempt() > left.attempt() ? right : left);
        }
        for (var operation : finalAttempts.values()) {
            if (BankBusinessResultCaptureFactory.RUNTIME_DELEGATE_TOOL.equals(operation.toolName())
                    && !"REMOTE_ERROR_CODE".equals(operation.codeSource())) continue;
            var requirement = BusinessOperationProfile.resolve(profile, operation.toolName());
            if (!BusinessResultProjection.STATE_AVAILABLE.equals(requirement.state())
                || !requirement.requiredOperations().contains(operation.toolName())) continue;
            if ("FAILED".equals(operation.outcome()) && operation.resultCode() != null
                && !operation.resultCode().isBlank() && !"0".equals(operation.resultCode())
                && ("TOOL_CODE".equals(operation.codeSource()) || "REMOTE_ERROR_CODE".equals(operation.codeSource()))) {
                return new AgentFailureDescriptor(operation.resultCode(), null, false);
            }
        }
        return null;
    }
}
