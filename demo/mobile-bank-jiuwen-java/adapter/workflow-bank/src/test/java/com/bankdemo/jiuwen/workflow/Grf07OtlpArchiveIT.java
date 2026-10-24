/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowOutput;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GRF-07 archive leg over REAL OTLP (WF-12): the boundary sample is really compiled
 * and really executed with a real tracer provider exporting to the owned Collector;
 * the >8192-character definition leaves this JVM untruncated on the span attribute so
 * the platform archives the full body. Restart read-back happens out-of-band (owned
 * backend restart + authorized API query) and is recorded in the evidence note.
 */
@EnabledIfSystemProperty(named = "grf07.otlp.enabled", matches = "true")
class Grf07OtlpArchiveIT {

    @Test
    void boundaryDefinitionReallyExecutesAndExportsBeyondTheArchiveBoundary() throws Exception {
        String namespace = System.getProperty("grf07.namespace");
        WorkflowPlan plan = namespace == null ? GraphDefinitionBoundaryTest.boundaryPlanForArchive(50)
                : GraphDefinitionBoundaryTest.boundaryPlanForArchive(50, namespace);
        String canonical = new String(WorkflowDefinitionExporter.canonicalBytes(plan),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(canonical.length()).isGreaterThan(8192);
        assertThat(plan.sampleOrigin()).isEqualTo("EXECUTABLE_BOUNDARY_FIXTURE");

        String runId = "wfrun-grf07-" + java.util.UUID.randomUUID();

        SdkTracerProvider provider = SdkTracerProvider.builder()
                .setResource(io.opentelemetry.sdk.resources.Resource.getDefault().merge(
                        io.opentelemetry.sdk.resources.Resource.builder()
                                .put("service.name", "mobile-bank-jiuwen-java-workflow").build()))
                .addSpanProcessor(BatchSpanProcessor.builder(
                                OtlpGrpcSpanExporter.builder()
                                        .setEndpoint(System.getProperty("grf07.otlp.endpoint",
                                                "http://127.0.0.1:4317"))
                                        .setTimeout(10, TimeUnit.SECONDS)
                                        .build())
                        .build())
                .build();
        try {
            var tracer = provider.get("bank-workflow");
            Span_ span = new Span_(tracer.spanBuilder("graph.run")
                    .setAttribute("graph.id", plan.graphId())
                    .setAttribute("graph.run.id", runId)
                    // Full body on the wire: >8192 chars, CJK literal, emoji intact.
                    .setAttribute("graph.definition", canonical)
                    .setAttribute("sample.origin", "EXECUTABLE_BOUNDARY_FIXTURE")
                    .setAttribute("fixture.long_control", "x".repeat(12000) + "GRF07_CONTROL_END")
                    .startSpan());
            String outputDirectory = System.getProperty("grf07.evidence.dir");
            if (outputDirectory != null) {
                var directory = java.nio.file.Path.of(outputDirectory);
                java.nio.file.Files.createDirectories(directory);
                java.nio.file.Files.writeString(directory.resolve("definition.json"), canonical, java.nio.charset.StandardCharsets.UTF_8);
                var metadata = Map.of("graphId", plan.graphId(), "runId", runId,
                        "traceId", span.underlying().getSpanContext().getTraceId(),
                        "contentHash", WorkflowDefinitionExporter.planHash(plan),
                        "sampleOrigin", plan.sampleOrigin(), "definitionBytes", canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                java.nio.file.Files.writeString(directory.resolve("export.json"),
                        new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(metadata));
            }
            WorkflowPlanCompiler compiler = new WorkflowPlanCompiler(
                    toolName -> "audit_step".equals(toolName)
                            ? GraphDefinitionBoundaryTest.auditToolForArchive() : null,
                    child -> null);
            var compiled = compiler.compile(plan, new WorkflowRunContext(runId, null,
                    TestSessions.newSession()));
            WorkflowOutput output = compiled.execute(Map.of(), compiled.planHash());
            assertThat(output.getState().name()).isEqualTo("COMPLETED");
            span.underlying().setAttribute("graph.run.state", "COMPLETED");
            span.underlying().end();
            assertThat(provider.forceFlush().join(15, TimeUnit.SECONDS).isSuccess()).isTrue();
        } finally {
            provider.shutdown().join(10, TimeUnit.SECONDS);
        }
    }

    /** Local holder so the test does not depend on the tracer wrapper's lifecycle. */
    private static final class Span_ {
        private final io.opentelemetry.api.trace.Span span;

        private Span_(io.opentelemetry.api.trace.Span span) {
            this.span = span;
        }

        io.opentelemetry.api.trace.Span underlying() {
            return span;
        }
    }
}
