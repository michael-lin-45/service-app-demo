/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.matcher;

import com.openjiuwen.agents.intent.exception.IntentMatchException;

import java.util.Map;

/**
 * Maps a single external identifier to the catalog identifier, never to an address.
 *
 * @since 0.1.1
 */
public record ExternalIntentIdMapping(Map<String, String> ids) {
    public ExternalIntentIdMapping {
        ids = Map.copyOf(ids);
    }

    /**
     * Resolves an external workflow intent ID to its configured Core intent ID.
     *
     * @param externalId intent identifier returned by the external workflow
     * @return configured Core intent identifier
     */
    public String coreId(String externalId) {
        String id = ids.get(externalId);
        if (id == null || id.isBlank()) {
            throw new IntentMatchException("VERSATILE_MAPPING_MISSING");
        }
        return id;
    }
}
