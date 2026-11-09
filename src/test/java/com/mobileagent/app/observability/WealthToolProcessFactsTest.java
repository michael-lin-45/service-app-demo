package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.tools.WealthProductQueryTool;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class WealthToolProcessFactsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({",全部,3", "理财,不匹配方向,0"})
    void observesActualRiskBranchAndAppendCountWithoutChangingToolResult(String type, String focus, int expected) throws Exception {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracer = sdk.get("saa-wealth-recommend", "1");
            WealthToolProcessFacts.installTracer(tracer);
            var root = tracer.spanBuilder("recommendation-test-only").startSpan();
            var args = JSON.createObjectNode().put("riskLevel", "稳健").put("focusArea", focus);
            if (type != null) args.put("productType", type);
            String input = args.toString();
            var service = new MockBankingService();
            try (var scope = root.makeCurrent()) {
                String before = new WealthProductQueryTool(service).call(input);
                assertThat(new WealthProductQueryTool(service, true).call(input)).isEqualTo(before);
            } finally {
                root.end();
            }
            var tool = exporter.getFinishedSpanItems().stream()
                    .filter(span -> "wealth-recommend.query-products".equals(span.getName())).findFirst().orElseThrow();
            assertThat(tool.getParentSpanId()).isEqualTo(root.getSpanContext().getSpanId());
            assertThat(tool.getInstrumentationScopeInfo().getName()).isEqualTo("saa-wealth-recommend");
            assertThat(tool.getEvents()).hasSize(3);
            JsonNode started = payload(tool.getEvents().get(0));
            JsonNode branch = payload(tool.getEvents().get(1));
            JsonNode completed = payload(tool.getEvents().get(2));
            assertThat(started.path("record_kind").asText()).isEqualTo("TOOL_STARTED");
            assertThat(completed.path("record_kind").asText()).isEqualTo("TOOL_COMPLETED");
            assertThat(completed.path("source_sequence").asText()).isEqualTo("2");
            assertThat(branch.path("source_channel").asText()).isEqualTo("SPRING_RULE");
            assertThat(branch.path("source_sequence").asText()).isEqualTo("1");
            assertThat(branch.path("cause_record_id").asText()).isEqualTo(started.path("record_id").asText());
            assertThat(branch.path("rule_id").asText()).isEqualTo("SAA_RISK_BRANCH");
            assertThat(branch.path("actual").path("value").asText()).isEqualTo("稳健");
            assertThat(branch.path("data").path("output_count").path("value").asInt()).isEqualTo(expected);
            assertThat(branch.toString()).doesNotContain("锁定", "稳利宝", "不匹配方向");
        } finally {
            WealthToolProcessFacts.installTracer(null);
        }
    }

    @Test
    void neverCreatesAnOrphanProcessSpanForAnUnboundToolCall() {
        var exporter = InMemorySpanExporter.create();
        // Establish the unbound precondition even when the runner carries an unrelated test span.
        try (var noParent = Context.root().makeCurrent();
             var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            WealthToolProcessFacts.installTracer(sdk.get("saa-wealth-recommend", "1"));
            new WealthProductQueryTool(new MockBankingService(), true).call("{}");
            assertThat(exporter.getFinishedSpanItems()).isEmpty();
        } finally {
            WealthToolProcessFacts.installTracer(null);
        }
    }

    private static JsonNode payload(io.opentelemetry.sdk.trace.data.EventData event) throws Exception {
        assertThat(event.getName()).isEqualTo("obs.process.record.v1");
        return JSON.readTree(event.getAttributes().get(AttributeKey.stringKey("obs.process.payload")));
    }
}
