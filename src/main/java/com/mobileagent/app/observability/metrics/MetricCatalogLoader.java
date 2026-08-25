package com.mobileagent.app.observability.metrics;

import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Loads and fail-fast validates the generated YAML catalog. */
public final class MetricCatalogLoader {

    private static final Set<String> FORBIDDEN_TAG_KEYS = Set.of(
            "user_id", "user.id", "customer_id", "customer.id",
            "session_id", "session.id", "trace_id", "trace.id",
            "run_id", "run.id", "thread_id", "thread.id",
            "prompt", "response", "graph_state", "account_no", "card_no");

    public MetricCatalog load(Resource resource) {
        try (InputStream input = resource.getInputStream()) {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            Object raw = new Yaml(new SafeConstructor(options)).load(input);
            Map<String, Object> root = asMap(raw, "catalog root");
            if (booleanValue(root, "fail_if_loaded") || !"READY".equals(text(root, "generation_status"))) {
                throw new IllegalStateException("Metric catalog is not ready: " + resource.getDescription());
            }

            List<Object> rawMetrics = asList(root.get("metrics"), "metrics");
            int declaredCount = integerValue(root, "metric_count");
            if (rawMetrics.size() != declaredCount) {
                throw new IllegalArgumentException(
                        "metric_count=" + declaredCount + " but YAML contains " + rawMetrics.size());
            }

            List<MetricCatalog.MetricDefinition> metrics = new ArrayList<>(rawMetrics.size());
            for (Object rawMetric : rawMetrics) {
                Map<String, Object> row = asMap(rawMetric, "metric");
                Set<String> allowedTags = new LinkedHashSet<>(stringList(row, "allowed_tags"));
                for (String tag : allowedTags) {
                    if (FORBIDDEN_TAG_KEYS.contains(tag.toLowerCase(Locale.ROOT))) {
                        throw new IllegalArgumentException("Forbidden high-cardinality tag in catalog: " + tag);
                    }
                }
                metrics.add(new MetricCatalog.MetricDefinition(
                        text(row, "id"),
                        text(row, "canonical_metric_id"),
                        text(row, "display_name"),
                        text(row, "canonical_name"),
                        text(row, "dimension"),
                        optionalText(row, "sub_dimension"),
                        enumValue(MetricCatalog.SemanticType.class, text(row, "semantic_type")),
                        enumValue(MetricCatalog.InstrumentType.class, text(row, "instrument")),
                        text(row, "unit"),
                        optionalText(row, "display_unit"),
                        doubleList(row, "buckets_ms"),
                        doubleList(row, "percentiles"),
                        allowedTags,
                        stringMap(row, "fixed_tags"),
                        enumValue(MetricCatalog.ImplementationStatus.class, text(row, "status")),
                        enumValue(MetricCatalog.ImplementationPriority.class, text(row, "implementation_priority")),
                        enumValue(MetricCatalog.BusinessPriority.class, text(row, "business_priority")),
                        optionalText(row, "definition"),
                        optionalText(row, "numerator"),
                        optionalText(row, "denominator"),
                        optionalText(row, "aggregation"),
                        optionalText(row, "data_plane"),
                        optionalText(row, "data_source"),
                        optionalText(row, "collection"),
                        optionalText(row, "native_support"),
                        optionalText(row, "security_level"),
                        text(row, "semantic_mapping_version")));
            }

            MetricCatalog catalog = new MetricCatalog(
                    text(root, "schema_version"),
                    text(root, "catalog_version"),
                    text(root, "source_workbook"),
                    text(root, "source_sha256"),
                    text(root, "semantic_mapping_version"),
                    metrics);
            validateSharedInstrumentTypes(catalog);
            return catalog;
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read metric catalog: " + resource.getDescription(), exception);
        }
    }

    private static void validateSharedInstrumentTypes(MetricCatalog catalog) {
        Map<String, MetricCatalog.InstrumentType> byName = new LinkedHashMap<>();
        for (MetricCatalog.MetricDefinition metric : catalog.metrics()) {
            MetricCatalog.InstrumentType prior = byName.putIfAbsent(metric.canonicalName(), metric.instrument());
            if (prior != null && prior != metric.instrument()) {
                throw new IllegalArgumentException(
                        "Canonical metric name has conflicting instrument types: " + metric.canonicalName());
            }
        }
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid " + type.getSimpleName() + ": " + value, exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(field + " must be an object");
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static List<Object> asList(Object value, String field) {
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(field + " must be a list");
        }
        return List.copyOf(list);
    }

    private static String text(Map<String, Object> values, String key) {
        String value = optionalText(values, key);
        if (value.isBlank()) {
            throw new IllegalArgumentException("Missing required catalog field: " + key);
        }
        return value;
    }

    private static String optionalText(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int integerValue(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        return Integer.parseInt(text(values, key));
    }

    private static boolean booleanValue(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(value));
    }

    private static List<String> stringList(Map<String, Object> values, String key) {
        return asList(values.get(key), key).stream().map(String::valueOf).toList();
    }

    private static List<Double> doubleList(Map<String, Object> values, String key) {
        return asList(values.get(key), key).stream()
                .map(value -> value instanceof Number number ? number.doubleValue() : Double.parseDouble(String.valueOf(value)))
                .toList();
    }

    private static Map<String, String> stringMap(Map<String, Object> values, String key) {
        Map<String, Object> raw = asMap(values.get(key), key);
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        raw.forEach((tag, value) -> result.put(tag, String.valueOf(value)));
        return result;
    }
}
