/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.agent;

import java.util.Map;

/**
 * Plain-Java runtime options handed to the DeepAgent factory.
 *
 * <p>Semantic layer ({@code agent/}) must not import Spring types. This record is the
 * Spring-free projection of the shared {@code bank.demo.*} configuration: the runtime
 * layer builds it from {@code BankDemoRuntimeProperties} and passes it into
 * {@link BankDemoAgentFactory#create(BankAgentDefinition, java.util.List, java.util.List, BankAgentRuntimeOptions)}.
 *
 * @param maxIterations
 *            DeepAgent loop iteration cap
 * @param completionTimeoutSeconds
 *            completion timeout in seconds
 * @param modelConfig
 *            DeepAgent model configuration (model / temperature / top_p)
 * @param backendConfig
 *            DeepAgent backend configuration (provider / api_key / api_base / verify_ssl / timeout)
 *
 * @since 0.1.0
 */
public record BankAgentRuntimeOptions(int maxIterations, double completionTimeoutSeconds,
        Map<String, Object> modelConfig, Map<String, Object> backendConfig) {
}
