package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.*;
import io.opentelemetry.sdk.common.*;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.*;
import io.opentelemetry.sdk.metrics.data.*;
import io.opentelemetry.sdk.metrics.export.*;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowToolMetricEvidenceExporterTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Map<String,byte[]> files=new LinkedHashMap<>();
    private final WorkflowToolMetricEvidenceExporter.Binding binding=new WorkflowToolMetricEvidenceExporter.Binding("a".repeat(64),"fixture-test",123);
    private WorkflowToolMetricEvidenceExporter wrap(MetricExporter delegate) {
        return new WorkflowToolMetricEvidenceExporter(delegate,(name,bytes)->{if(files.putIfAbsent(name,bytes)!=null)throw new IllegalStateException();},binding);
    }
    private static Resource resource() {
        return Resource.create(Attributes.builder().put("system_key",WorkflowToolMetricEvidenceExporter.SYSTEM)
                .put("producer.id",WorkflowToolMetricEvidenceExporter.PRODUCER).put("service.name",WorkflowToolMetricEvidenceExporter.PRODUCER).build());
    }
    private static MetricData data(LongPointData point) {
        MetricData data=mock(MetricData.class);
        when(data.getName()).thenReturn(WorkflowToolMetricEvidenceExporter.INSTRUMENT);
        when(data.getUnit()).thenReturn("{call}");when(data.getType()).thenReturn(MetricDataType.LONG_SUM);
        when(data.getResource()).thenReturn(resource());when(data.getInstrumentationScopeInfo()).thenReturn(InstrumentationScopeInfo.create("bank.native-execution"));
        when(data.getLongSumData()).thenReturn(SumData.createLongSumData(true,AggregationTemporality.CUMULATIVE,List.of(point)));
        return data;
    }
    private static LongPointData point() {return LongPointData.create(10,20,Attributes.of(AttributeKey.stringKey("tool_name"),"recommend_wealth"),1);}
    private JsonNode record(String suffix) throws Exception {
        return JSON.readTree(files.entrySet().stream().filter(e->e.getKey().endsWith(suffix)).findFirst().orElseThrow().getValue());
    }
    @Test void actualSdkCollectionKeepsOneProviderAndOriginalSingleExport() throws Exception {
        var delegate=mock(MetricExporter.class);when(delegate.getAggregationTemporality(any())).thenReturn(AggregationTemporality.CUMULATIVE);
        when(delegate.getDefaultAggregation(any())).thenReturn(Aggregation.defaultAggregation());when(delegate.getMemoryMode()).thenReturn(MemoryMode.IMMUTABLE_DATA);
        when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());when(delegate.shutdown()).thenReturn(CompletableResultCode.ofSuccess());when(delegate.flush()).thenReturn(CompletableResultCode.ofSuccess());
        var exporter=wrap(delegate);
        var reader=PeriodicMetricReader.builder(exporter).setInterval(Duration.ofDays(1)).build();
        try(var provider=SdkMeterProvider.builder().setResource(resource()).registerMetricReader(reader).build()) {
            provider.get("bank.native-execution").counterBuilder(WorkflowToolMetricEvidenceExporter.INSTRUMENT).setUnit("{call}").build()
                    .add(1,Attributes.of(AttributeKey.stringKey("tool_name"),"recommend_wealth"));
            assertTrue(provider.forceFlush().join(5,java.util.concurrent.TimeUnit.SECONDS).isSuccess());
            verify(delegate,times(1)).export(any());
            var snapshot=record("metricdata.json");var metric=snapshot.path("metrics").get(0);
            assertEquals(1,metric.path("points").get(0).path("value").asLong());
            assertEquals(1,metric.path("points").get(0).path("attributes").size());
            assertTrue(Long.parseLong(metric.path("points").get(0).path("startEpochNanos").asText())>0);
            assertFalse(snapshot.path("wireBytesCaptured").asBoolean());
            assertFalse(snapshot.path("bindingIsMetricLabel").asBoolean());
            assertEquals("DELEGATE_COMPLETED_SUCCESS",record("completion.json").path("state").asText());
        }
    }
    @Test void reusableDataIsFrozenBeforeAsyncCompletionWithoutMutatingOriginal() throws Exception {
        var point=mock(LongPointData.class);var current=new AtomicInteger(1);
        when(point.getAttributes()).thenReturn(Attributes.of(AttributeKey.stringKey("tool_name"),"execute_transfer"));
        when(point.getValue()).thenAnswer(i->(long)current.get());when(point.getExemplars()).thenReturn(List.of());
        var metric=data(point);Collection<MetricData> collection=List.of(metric);var pending=new CompletableResultCode();
        var delegate=mock(MetricExporter.class);when(delegate.export(same(collection))).thenReturn(pending);when(delegate.getMemoryMode()).thenReturn(MemoryMode.REUSABLE_DATA);
        var exporter=wrap(delegate);assertSame(pending,exporter.export(collection));assertEquals(1,files.size());
        current.set(9);pending.succeed();
        assertEquals(1,record("metricdata.json").path("metrics").get(0).path("points").get(0).path("value").asLong());
        assertEquals(MemoryMode.REUSABLE_DATA,exporter.getMemoryMode());verify(delegate,times(1)).export(same(collection));
    }
    @Test void captureFailureDoesNotChangeDelegateResultOrRetry() {
        var delegate=mock(MetricExporter.class);var expected=CompletableResultCode.ofFailure();when(delegate.export(any())).thenReturn(expected);
        var exporter=new WorkflowToolMetricEvidenceExporter(delegate,(name,bytes)->{throw new java.io.IOException("fixture");},binding);
        var original=List.of(data(point()));assertSame(expected,exporter.export(original));assertEquals(1,exporter.lostEvidence());
        verify(delegate,times(1)).export(same(original));
    }
    @Test void delegateFailureAndThrowRemainOriginalAndAreNotPersistenceAcknowledgements() throws Exception {
        var delegate=mock(MetricExporter.class);when(delegate.export(any())).thenReturn(CompletableResultCode.ofFailure());
        wrap(delegate).export(List.of(data(point())));
        assertEquals("DELEGATE_COMPLETED_FAILURE",record("completion.json").path("state").asText());
        assertFalse(record("completion.json").path("downstreamPersistenceProven").asBoolean());
        files.clear();var failure=new IllegalStateException("fixture-only");when(delegate.export(any())).thenThrow(failure);
        assertSame(failure,assertThrows(IllegalStateException.class,()->wrap(delegate).export(List.of(data(point())))));
        assertEquals("DELEGATE_THROW",record("completion.json").path("state").asText());
    }
    @Test void wrongScopeOrResourceAreNotCapturedAndExtraPointLabelsAreRedacted() throws Exception {
        var delegate=mock(MetricExporter.class);when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());
        var exporter=wrap(delegate);var wrongScope=data(point());when(wrongScope.getInstrumentationScopeInfo()).thenReturn(InstrumentationScopeInfo.create("other"));
        var wrongResource=data(point());when(wrongResource.getResource()).thenReturn(Resource.empty());
        exporter.export(List.of(wrongScope,wrongResource));assertTrue(files.isEmpty());
        var unsafe=LongPointData.create(1,2,Attributes.builder().put("tool_name","recommend_wealth").put("session.id","private-test").build(),1);
        exporter.export(List.of(data(unsafe)));
        var metric=record("metricdata.json").path("metrics").get(0);
        assertEquals("PARTIAL_REDACTED",metric.path("captureState").asText());assertTrue(metric.path("points").isEmpty());
        assertFalse(new String(files.values().iterator().next(),java.nio.charset.StandardCharsets.UTF_8).contains("private-test"));
    }
    @Test void emptyBatchHasNoFabricatedZeroAndDelegatesLifecycle() {
        var delegate=mock(MetricExporter.class);when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());
        var exporter=wrap(delegate);exporter.export(List.of());assertTrue(files.isEmpty());
        var flush=CompletableResultCode.ofSuccess();var shutdown=CompletableResultCode.ofFailure();
        when(delegate.flush()).thenReturn(flush);when(delegate.shutdown()).thenReturn(shutdown);
        assertSame(flush,exporter.flush());assertSame(shutdown,exporter.shutdown());
        verify(delegate,times(1)).export(any());verify(delegate,times(1)).flush();verify(delegate,times(1)).shutdown();
    }
    @Test void optInFactoryRetainsEndpointValidationAndRequiresExplicitLocalArtifactBinding() throws Exception {
        var env=new org.springframework.core.env.StandardEnvironment();var properties=new HashMap<String,Object>();
        properties.put("workflow.bank.tool-metric-evidence.enabled",true);
        properties.put("bank.native-metrics.endpoint","http://user:password@127.0.0.1/v1/metrics");
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("fixture",properties));
        assertEquals("METER_ENDPOINT_INVALID",assertThrows(IllegalArgumentException.class,()->WorkflowAgentMetrics.source(env,resource(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of())).getMessage());
        properties.put("bank.native-metrics.endpoint","http://127.0.0.1:4318/v1/metrics");
        properties.put("workflow.bank.tool-metric-evidence.candidate-sha256","a".repeat(64));
        properties.put("workflow.bank.tool-metric-evidence.runtime-id","fixture-test");
        properties.put("workflow.bank.closure-fingerprint","b".repeat(64));
        assertEquals("METRIC_EVIDENCE_CANDIDATE_MISMATCH",assertThrows(IllegalArgumentException.class,()->WorkflowAgentMetrics.source(env,resource(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of())).getMessage());
        properties.put("workflow.bank.closure-fingerprint","a".repeat(64));
        assertEquals("METRIC_EVIDENCE_RUN_DATA_REQUIRED",assertThrows(IllegalArgumentException.class,()->WorkflowAgentMetrics.source(env,resource(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of())).getMessage());
        var data=temp.resolve("fixture-test/data");java.nio.file.Files.createDirectories(data);properties.put("workflow.bank.data-dir",data.toString());
        properties.put("workflow.bank.tool-metric-evidence.directory","relative");
        assertEquals("METRIC_EVIDENCE_RUN_DIRECTORY_MISMATCH",assertThrows(IllegalArgumentException.class,()->WorkflowAgentMetrics.source(env,resource(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of())).getMessage());
        properties.remove("workflow.bank.tool-metric-evidence.directory");
        assertEquals(data.toRealPath().resolve("tool-metric-evidence"),WorkflowAgentMetrics.evidenceDirectory(env,binding));
        assertFalse(java.nio.file.Files.exists(data.resolve("tool-metric-evidence")));
    }
    @Test void exportBudgetStopsCaptureButPreservesEveryOriginalExport() {
        var delegate=mock(MetricExporter.class);var expected=CompletableResultCode.ofSuccess();when(delegate.export(any())).thenReturn(expected);
        var exporter=new WorkflowToolMetricEvidenceExporter(delegate,(name,bytes)->files.put(name,bytes),binding,
                new WorkflowToolMetricEvidenceExporter.Limits(1,65536,120),()->1L);
        var batch=List.of(data(point()));assertSame(expected,exporter.export(batch));assertSame(expected,exporter.export(batch));
        assertEquals(2,files.size());assertEquals(1,exporter.skippedByLimit());verify(delegate,times(2)).export(same(batch));
    }
    @Test void byteAndTimeBudgetsDoNotCreateSyntheticSamplesOrRetry() {
        var delegate=mock(MetricExporter.class);when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());
        var tooSmall=new WorkflowToolMetricEvidenceExporter(delegate,(name,bytes)->files.put(name,bytes),binding,
                new WorkflowToolMetricEvidenceExporter.Limits(6,2048,120),()->1L);
        var smallData=data(point());var smallBatch=List.of(smallData);
        tooSmall.export(smallBatch);assertTrue(files.isEmpty());assertEquals(1,tooSmall.skippedByLimit());
        clearInvocations(smallData);
        tooSmall.export(smallBatch);assertTrue(files.isEmpty());assertEquals(2,tooSmall.skippedByLimit());verifyNoInteractions(smallData);
        var clock=new java.util.concurrent.atomic.AtomicLong(-3_000_000_000L);
        var timed=new WorkflowToolMetricEvidenceExporter(delegate,(name,bytes)->files.put(name,bytes),binding,
                new WorkflowToolMetricEvidenceExporter.Limits(6,65536,1),clock::get);
        timed.export(List.of(data(point())));assertEquals(2,files.size());clock.addAndGet(1_000_000_001L);
        timed.export(List.of(data(point())));assertEquals(2,files.size());assertEquals(1,timed.skippedByLimit());
        verify(delegate,times(4)).export(any());
    }
    @Test void defaultOffIgnoresEvidencePathsAndLimitsRemainBounded() {
        var env=new org.springframework.core.env.StandardEnvironment();var properties=new HashMap<String,Object>();
        properties.put("bank.native-metrics.endpoint","http://user:password@127.0.0.1/v1/metrics");
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("fixture",properties));
        assertEquals("METER_ENDPOINT_INVALID",assertThrows(IllegalArgumentException.class,()->WorkflowAgentMetrics.source(env,resource(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of())).getMessage());
        assertThrows(IllegalArgumentException.class,()->new WorkflowToolMetricEvidenceExporter.Limits(13,65536,120));
        assertThrows(IllegalArgumentException.class,()->new WorkflowToolMetricEvidenceExporter.Limits(6,1048577,120));
        assertThrows(IllegalArgumentException.class,()->new WorkflowToolMetricEvidenceExporter.Limits(6,65536,601));
    }
}
