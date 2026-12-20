package com.mobileagent.app.observability.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "observability")
public class ObservabilityProperties {

    private boolean enabled = true;
    private final Trace trace = new Trace();
    private final Telemetry telemetry = new Telemetry();
    private final Session session = new Session();
    private final Metrics metrics = new Metrics();
    private final Payload payload = new Payload();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Trace getTrace() {
        return trace;
    }

    public Trace trace() {
        return trace;
    }

    public Telemetry getTelemetry() {
        return telemetry;
    }

    public Telemetry telemetry() {
        return telemetry;
    }

    public Session getSession() {
        return session;
    }

    public Session session() {
        return session;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public Metrics metrics() {
        return metrics;
    }

    public Payload getPayload() {
        return payload;
    }

    public Payload payload() {
        return payload;
    }

    public static final class Trace {
        private boolean enabled = true;
        private boolean includePrompt;
        private boolean includeCompletion;
        private boolean includeGraphState;

        public boolean isEnabled() {
            return enabled;
        }

        public boolean enabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isIncludePrompt() {
            return includePrompt;
        }

        public boolean includePrompt() {
            return includePrompt;
        }

        public void setIncludePrompt(boolean includePrompt) {
            this.includePrompt = includePrompt;
        }

        public boolean isIncludeCompletion() {
            return includeCompletion;
        }

        public boolean includeCompletion() {
            return includeCompletion;
        }

        public void setIncludeCompletion(boolean includeCompletion) {
            this.includeCompletion = includeCompletion;
        }

        public boolean isIncludeGraphState() {
            return includeGraphState;
        }

        public boolean includeGraphState() {
            return includeGraphState;
        }

        public void setIncludeGraphState(boolean includeGraphState) {
            this.includeGraphState = includeGraphState;
        }
    }

    public static final class Telemetry {
        private String runtime = "otel";
        private String export = "collector";

        public String getRuntime() {
            return runtime;
        }

        public void setRuntime(String runtime) {
            this.runtime = runtime;
        }

        public String getExport() {
            return export;
        }

        public void setExport(String export) {
            this.export = export;
        }
    }

    public static final class Session {
        private boolean enabled = true;
        private String publisher = "outbox";
        private String relay = "dispatcher";
        private String transport = "http";
        private String backendUrl = "http://127.0.0.1:9090";
        private Duration requestTimeout = Duration.ofSeconds(5);
        private long pollIntervalMs = 2_000;
        private final Dispatcher dispatcher = new Dispatcher();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getPublisher() {
            return publisher;
        }

        public void setPublisher(String publisher) {
            this.publisher = publisher;
        }

        public String getRelay() {
            return relay;
        }

        public void setRelay(String relay) {
            this.relay = relay;
        }

        public String getTransport() {
            return transport;
        }

        public String transport() {
            return transport;
        }

        public void setTransport(String transport) {
            this.transport = transport;
        }

        public String getBackendUrl() {
            return backendUrl;
        }

        public void setBackendUrl(String backendUrl) {
            this.backendUrl = backendUrl;
        }

        public Duration getRequestTimeout() {
            return requestTimeout;
        }

        public void setRequestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public Dispatcher getDispatcher() {
            return dispatcher;
        }
    }

    public static final class Dispatcher {
        private int batchSize = 50;
        private int maxAttempts = 10;
        private Duration initialBackoff = Duration.ofSeconds(1);
        private Duration maxBackoff = Duration.ofMinutes(5);
        private Duration staleAfter = Duration.ofMinutes(1);

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public Duration getInitialBackoff() {
            return initialBackoff;
        }

        public void setInitialBackoff(Duration initialBackoff) {
            this.initialBackoff = initialBackoff;
        }

        public Duration getMaxBackoff() {
            return maxBackoff;
        }

        public void setMaxBackoff(Duration maxBackoff) {
            this.maxBackoff = maxBackoff;
        }

        public Duration getStaleAfter() {
            return staleAfter;
        }

        public void setStaleAfter(Duration staleAfter) {
            this.staleAfter = staleAfter;
        }
    }

    public static final class Metrics {
        private String catalog = "classpath:observability/metric-catalog-v1.yaml";
        private String querySource = "prometheus";
        private boolean strict = true;

        public String getCatalog() {
            return catalog;
        }

        public void setCatalog(String catalog) {
            this.catalog = catalog;
        }

        public String getQuerySource() {
            return querySource;
        }

        public String querySource() {
            return querySource;
        }

        public void setQuerySource(String querySource) {
            this.querySource = querySource;
        }

        public boolean isStrict() {
            return strict;
        }

        public void setStrict(boolean strict) {
            this.strict = strict;
        }
    }

    public static final class Payload {
        private boolean enabled = true;
        private String store = "encrypted-db";
        private String keyBase64;
        private String keyVersion = "demo-key-v1";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getStore() {
            return store;
        }

        public void setStore(String store) {
            this.store = store;
        }

        public String getKeyBase64() {
            return keyBase64;
        }

        public void setKeyBase64(String keyBase64) {
            this.keyBase64 = keyBase64;
        }

        public String getKeyVersion() {
            return keyVersion;
        }

        public void setKeyVersion(String keyVersion) {
            this.keyVersion = keyVersion;
        }
    }
}
