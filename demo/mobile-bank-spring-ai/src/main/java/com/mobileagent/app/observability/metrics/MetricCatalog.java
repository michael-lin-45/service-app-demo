package com.mobileagent.app.observability.metrics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable, versioned runtime view of the approved AI Agent metric dictionary. */
public final class MetricCatalog {

    private final String schemaVersion;
    private final String catalogVersion;
    private final String sourceWorkbook;
    private final String sourceSha256;
    private final String semanticMappingVersion;
    private final List<MetricDefinition> metrics;
    private final Map<String, MetricDefinition> byId;

    public MetricCatalog(
            String schemaVersion,
            String catalogVersion,
            String sourceWorkbook,
            String sourceSha256,
            String semanticMappingVersion,
            List<MetricDefinition> metrics) {
        this.schemaVersion = requireText(schemaVersion, "schemaVersion");
        this.catalogVersion = requireText(catalogVersion, "catalogVersion");
        this.sourceWorkbook = requireText(sourceWorkbook, "sourceWorkbook");
        this.sourceSha256 = requireText(sourceSha256, "sourceSha256");
        this.semanticMappingVersion = requireText(semanticMappingVersion, "semanticMappingVersion");
        this.metrics = List.copyOf(metrics);

        LinkedHashMap<String, MetricDefinition> index = new LinkedHashMap<>();
        for (MetricDefinition metric : metrics) {
            MetricDefinition prior = index.put(metric.id(), metric);
            if (prior != null) {
                throw new IllegalArgumentException("Duplicate metric ID: " + metric.id());
            }
        }
        this.byId = Map.copyOf(index);
        for (MetricDefinition metric : metrics) {
            if (!byId.containsKey(metric.canonicalMetricId())) {
                throw new IllegalArgumentException(
                        "Unknown canonical_metric_id " + metric.canonicalMetricId() + " for " + metric.id());
            }
        }
        Map<String, Set<String>> currentNameOwners = metrics.stream().collect(java.util.stream.Collectors.groupingBy(
                MetricDefinition::canonicalName,
                java.util.stream.Collectors.mapping(MetricDefinition::id, java.util.stream.Collectors.toSet())));
        for (MetricDefinition metric : metrics) {
            for (String legacyName : metric.legacyCanonicalNames()) {
                Set<String> owners = currentNameOwners.getOrDefault(legacyName, Set.of());
                if (!owners.isEmpty() && !owners.equals(Set.of(metric.id()))) {
                    throw new IllegalArgumentException(
                            "Legacy canonical name collision for " + metric.id() + ": " + legacyName);
                }
            }
        }
    }

    public String schemaVersion() {
        return schemaVersion;
    }

    public String catalogVersion() {
        return catalogVersion;
    }

    public String sourceWorkbook() {
        return sourceWorkbook;
    }

    public String sourceSha256() {
        return sourceSha256;
    }

    public String semanticMappingVersion() {
        return semanticMappingVersion;
    }

    public List<MetricDefinition> metrics() {
        return metrics;
    }

    public MetricDefinition find(String metricId) {
        return byId.get(metricId);
    }

    public MetricDefinition require(String metricId) {
        MetricDefinition metric = find(metricId);
        if (metric == null) {
            throw new IllegalArgumentException("Unknown metric ID: " + metricId);
        }
        return metric;
    }

    public Set<String> physicalCanonicalNames(String metricId) {
        MetricDefinition requested = require(metricId);
        MetricDefinition canonical = require(requested.canonicalMetricId());
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        names.add(canonical.canonicalName());
        names.addAll(canonical.legacyCanonicalNames());
        if (requested != canonical) {
            names.addAll(requested.legacyCanonicalNames());
        }
        return java.util.Collections.unmodifiableSet(names);
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    public record MetricDefinition(
            String id,
            String canonicalMetricId,
            String displayName,
            String canonicalName,
            String instrumentDescription,
            String dimension,
            String subDimension,
            String sourceSheet,
            SemanticType semanticType,
            InstrumentType instrument,
            String unit,
            String displayUnit,
            List<Double> bucketsMs,
            List<Double> percentiles,
            Set<String> allowedTags,
            Map<String, String> fixedTags,
            ImplementationStatus status,
            ImplementationPriority implementationPriority,
            BusinessPriority businessPriority,
            String definition,
            String numerator,
            String denominator,
            String aggregation,
            String dataPlane,
            String dataSource,
            String collection,
            String nativeSupport,
            String securityLevel,
            MetricClassification classification,
            GovernanceTier governanceTier,
            DisplayTier displayTier,
            String target,
            TargetStatus targetStatus,
            ThresholdOperator thresholdOperator,
            String warningThreshold,
            String riskThreshold,
            String direction,
            String evidenceMode,
            String freshnessSla,
            String labelCoverageRequirement,
            String responsibilityDomain,
            List<String> derivedSourceIds,
            String derivedFormula,
            Integer minimumSampleCount,
            List<String> legacyCanonicalNames,
            String semanticMappingVersion) {

        public MetricDefinition {
            id = requireText(id, "id");
            canonicalMetricId = requireText(canonicalMetricId, "canonicalMetricId");
            displayName = requireText(displayName, "displayName");
            canonicalName = requireText(canonicalName, "canonicalName");
            instrumentDescription = requireText(instrumentDescription, "instrumentDescription");
            dimension = requireText(dimension, "dimension");
            sourceSheet = requireText(sourceSheet, "sourceSheet");
            semanticType = java.util.Objects.requireNonNull(semanticType, "semanticType");
            instrument = java.util.Objects.requireNonNull(instrument, "instrument");
            unit = requireText(unit, "unit");
            bucketsMs = List.copyOf(bucketsMs);
            percentiles = List.copyOf(percentiles);
            allowedTags = Set.copyOf(allowedTags);
            fixedTags = Map.copyOf(fixedTags);
            status = java.util.Objects.requireNonNull(status, "status");
            implementationPriority = java.util.Objects.requireNonNull(implementationPriority, "implementationPriority");
            businessPriority = java.util.Objects.requireNonNull(businessPriority, "businessPriority");
            dataPlane = requireText(dataPlane, "dataPlane");
            classification = java.util.Objects.requireNonNull(classification, "classification");
            governanceTier = java.util.Objects.requireNonNull(governanceTier, "governanceTier");
            displayTier = java.util.Objects.requireNonNull(displayTier, "displayTier");
            targetStatus = java.util.Objects.requireNonNull(targetStatus, "targetStatus");
            thresholdOperator = java.util.Objects.requireNonNull(thresholdOperator, "thresholdOperator");
            derivedSourceIds = List.copyOf(derivedSourceIds);
            legacyCanonicalNames = List.copyOf(legacyCanonicalNames);
            if (legacyCanonicalNames.stream().anyMatch(value -> value == null || value.isBlank())) {
                throw new IllegalArgumentException("Legacy canonical names must not be blank for " + id);
            }
            semanticMappingVersion = requireText(semanticMappingVersion, "semanticMappingVersion");
            if (!allowedTags.containsAll(fixedTags.keySet())) {
                throw new IllegalArgumentException("Fixed tags must also be allowed for metric " + id);
            }
        }
    }

    public enum SemanticType {
        COUNT,
        DISTINCT_COUNT,
        GAUGE,
        DURATION,
        RATIO,
        RATE,
        SCORE,
        DERIVED
    }

    public enum InstrumentType {
        COUNTER,
        GAUGE,
        TIMER,
        DISTRIBUTION_SUMMARY,
        DERIVED
    }

    public enum ImplementationStatus {
        AVAILABLE,
        PROXY,
        ALIAS,
        WAITING_SOURCE,
        WAITING_EVALUATION,
        WAITING_EXTERNAL
    }

    public enum MetricClassification {
        NONE,
        GENERAL_GUARDRAIL,
        SHARED_SECURITY_GOVERNANCE,
        BUSINESS_COMPLIANCE_JUDGE,
        RUNTIME_AUTHORIZATION_CONTROL
    }

    public enum GovernanceTier {
        NONE,
        CORE,
        DIAG,
        DERIVED
    }

    public enum DisplayTier {
        NONE,
        TOP_KPI,
        RISK_CHILD,
        GOVERNANCE_DRAWER,
        DERIVED_HIDDEN
    }

    public enum TargetStatus {
        ACTIVE,
        WAITING_SOURCE,
        DIRECTIONAL,
        UNSET
    }

    public enum ThresholdOperator {
        NONE,
        GTE,
        LTE,
        GT,
        LT
    }

    public enum ImplementationPriority {
        STANDARD,
        LOW
    }

    public enum BusinessPriority {
        HIGH,
        MEDIUM,
        LOW
    }
}
