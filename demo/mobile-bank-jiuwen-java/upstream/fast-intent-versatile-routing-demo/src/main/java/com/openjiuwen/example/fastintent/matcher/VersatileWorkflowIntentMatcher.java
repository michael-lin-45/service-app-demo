/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.openjiuwen.agents.intent.api.IntentExecutionContext;
import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.spi.IntentMatcher;

import java.util.List;

/**
 * Customer-specific single-candidate Matcher; failures must never trigger fallback.
 *
 * @since 0.1.1
 */
public record VersatileWorkflowIntentMatcher(VersatileIntentWorkflowClient client,
        VersatileIntentEventExtractor extractor, ExternalIntentIdMapping mapping,
        BusinessMessageProjector projector) implements IntentMatcher {
    @Override
    public List<IntentDefinition> match(IntentExecutionContext context) {
        VersatileIntentWorkflowClient.WorkflowCall call = client.start(
                String.valueOf(context.toolKwargs().getOrDefault("sessionId", "")), context.routingSemantic(),
                projector.project(context.conversation()));
        String external = extractor.extract(call.await());
        String coreId = mapping.coreId(external);
        return List.of(context.catalogSnapshot().initializedIntents().matchableIntents().stream()
                .filter(intent -> coreId.equals(intent.id())).findFirst()
                .orElseThrow(() -> new IntentMatchException("VERSATILE_INTENT_NOT_IN_CATALOG")));
    }
}
