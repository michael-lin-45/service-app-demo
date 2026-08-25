package com.mobileagent.app.observability.metrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Immutable low-cardinality tag set supplied to the governed recorder. */
public final class MetricTags {

    private static final MetricTags EMPTY = new MetricTags(Map.of());

    private final Map<String, String> values;

    private MetricTags(Map<String, String> values) {
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    public static MetricTags empty() {
        return EMPTY;
    }

    public static MetricTags of(Map<String, String> values) {
        return values == null || values.isEmpty() ? EMPTY : new MetricTags(values);
    }

    public static MetricTags of(String... keyValuePairs) {
        if (keyValuePairs == null || keyValuePairs.length == 0) {
            return EMPTY;
        }
        if (keyValuePairs.length % 2 != 0) {
            throw new IllegalArgumentException("Metric tags must be key/value pairs");
        }
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (int index = 0; index < keyValuePairs.length; index += 2) {
            String key = keyValuePairs[index];
            String value = keyValuePairs[index + 1];
            if (key == null || key.isBlank() || value == null || value.isBlank()) {
                throw new IllegalArgumentException("Metric tag key and value must not be blank");
            }
            if (values.put(key, value) != null) {
                throw new IllegalArgumentException("Duplicate metric tag key: " + key);
            }
        }
        return new MetricTags(values);
    }

    public Map<String, String> asMap() {
        return values;
    }
}
