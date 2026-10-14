/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * External model settings for the executable demo.
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "fast.intent.demo")
public class FastIntentDemoProperties {
    private final Llm llm = new Llm();

    public Llm getLlm() {
        return llm;
    }

    /**
     * Creates the slow-path model after validating its configuration.
     *
     * @return configured model for slow-path planning and execution
     */
    public Model createModel() {
        llm.requireConfigured();
        ModelClientConfig client = ModelClientConfig.builder().clientProvider(llm.provider).apiKey(llm.apiKey)
                .apiBase(llm.apiBase).verifySsl(llm.sslVerify).timeout(llm.timeout.toSeconds()).build();
        ModelRequestConfig request = ModelRequestConfig.builder().modelName(llm.modelName).temperature(llm.temperature)
                .topP(llm.topP).build();
        return new Model(client, request);
    }

    /**
     * Connection and generation settings for the slow-path model.
     */
    public static class Llm {
        private String provider = "OpenAI";
        private String apiKey = "";
        private String apiBase = "";
        private String modelName = "";
        private boolean sslVerify = true;
        private double temperature;
        private double topP = 0.8D;
        private Duration timeout = Duration.ofSeconds(120);
        private Duration completionTimeout = Duration.ofSeconds(600);
        private int maxIterations = 12;

        void requireConfigured() {
            requireText(provider, "fast.intent.demo.llm.provider");
            requireText(apiKey, "fast.intent.demo.llm.api-key");
            requireText(apiBase, "fast.intent.demo.llm.api-base");
            requireText(modelName, "fast.intent.demo.llm.model-name");
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getApiBase() {
            return apiBase;
        }

        public void setApiBase(String apiBase) {
            this.apiBase = apiBase;
        }

        public String getModelName() {
            return modelName;
        }

        public void setModelName(String modelName) {
            this.modelName = modelName;
        }

        public boolean isSslVerify() {
            return sslVerify;
        }

        public void setSslVerify(boolean sslVerify) {
            this.sslVerify = sslVerify;
        }

        public double getTemperature() {
            return temperature;
        }

        public void setTemperature(double temperature) {
            this.temperature = temperature;
        }

        public double getTopP() {
            return topP;
        }

        public void setTopP(double topP) {
            this.topP = topP;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public Duration getCompletionTimeout() {
            return completionTimeout;
        }

        public void setCompletionTimeout(Duration completionTimeout) {
            this.completionTimeout = completionTimeout;
        }

        public int getMaxIterations() {
            return maxIterations;
        }

        public void setMaxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
        }
    }

    private static void requireText(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required");
        }
    }
}
