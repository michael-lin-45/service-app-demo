package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.OwnedSdkNativeMeterSource;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import com.openjiuwen.service.spec.dto.ServeRequest;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.context.Context;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.*;
import io.opentelemetry.sdk.resources.Resource;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

/** Private factory/component gates. Actual OTel provider/reader/exporter, in-memory test transport only. */
public final class WorkflowServerTurnFactoryTest {
    static int passed;
    static int serial;
    /** Test-only observational decorator; forwards every original exporter setting and operation unchanged. */
    static final class CaptureExporter implements io.opentelemetry.sdk.metrics.export.MetricExporter {
        final io.opentelemetry.sdk.metrics.export.MetricExporter delegate;
        final Path output;
        int batch;
        final List<List<Map<String,Object>>> snapshots=new ArrayList<>();
        CaptureExporter(io.opentelemetry.sdk.metrics.export.MetricExporter delegate,Path output){this.delegate=delegate;this.output=output;}
        @Override public io.opentelemetry.sdk.common.CompletableResultCode export(Collection<io.opentelemetry.sdk.metrics.data.MetricData> metrics){
            var values=new ArrayList<Map<String,Object>>();
            for(var metric:metrics){
                var value=new LinkedHashMap<String,Object>();value.put("metricDataClass",metric.getClass().getName());
                value.put("scope",metric.getInstrumentationScopeInfo().getName());value.put("name",metric.getName());value.put("unit",metric.getUnit());value.put("type",metric.getType().name());
                var resource=new TreeMap<String,Object>();metric.getResource().getAttributes().forEach((k,v)->resource.put(k.getKey(),v));value.put("resourceAttributes",resource);
                if(metric.getType()==io.opentelemetry.sdk.metrics.data.MetricDataType.HISTOGRAM){
                    var data=metric.getHistogramData();value.put("aggregationTemporality",data.getAggregationTemporality().name());
                    var points=new ArrayList<Object>();
                    for(var p:data.getPoints()){
                        var point=new LinkedHashMap<String,Object>();var attributes=new TreeMap<String,Object>();p.getAttributes().forEach((k,v)->attributes.put(k.getKey(),v));
                        point.put("attributes",attributes);point.put("startTimeUnixNano",p.getStartEpochNanos());point.put("timeUnixNano",p.getEpochNanos());point.put("count",p.getCount());point.put("sum",p.getSum());point.put("explicitBounds",p.getBoundaries());point.put("bucketCounts",p.getCounts());points.add(point);
                    }
                    value.put("points",points);
                }
                values.add(value);
            }
            snapshots.add(values);
            try {
                var payload=Map.of("qualification","PRIVATE_COMPONENT_METRICDATA_CAPTURE_BEFORE_SERIALIZATION_NOT_HTTP_OR_COLLECTOR", "metrics",values);
                Files.writeString(output.resolve(String.format("metricdata-batch-%02d.json",++batch)),
                        new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(payload)+"\n",java.nio.charset.StandardCharsets.UTF_8);
            }catch(java.io.IOException unavailable){throw new IllegalStateException(unavailable);}
            return delegate.export(metrics);
        }
        @Override public io.opentelemetry.sdk.metrics.data.AggregationTemporality getAggregationTemporality(io.opentelemetry.sdk.metrics.InstrumentType type){return delegate.getAggregationTemporality(type);}
        @Override public io.opentelemetry.sdk.metrics.Aggregation getDefaultAggregation(io.opentelemetry.sdk.metrics.InstrumentType type){return delegate.getDefaultAggregation(type);}
        @Override public io.opentelemetry.sdk.common.export.MemoryMode getMemoryMode(){return delegate.getMemoryMode();}
        @Override public io.opentelemetry.sdk.common.CompletableResultCode flush(){return delegate.flush();}
        @Override public io.opentelemetry.sdk.common.CompletableResultCode shutdown(){return delegate.shutdown();}
    }
    static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);}
    static void gate(String name,Runnable body){body.run();passed++;System.out.println("PASS "+name);}
    static void flush(OwnedSdkNativeMeterSource source){var result=source.forceFlush();result.join(2,TimeUnit.SECONDS);check(result.isSuccess(),"flush failed");}
    static OwnedSdkNativeMeterSource source(){
        return OwnedSdkNativeMeterSource.workflowServerTurnOtlp("http://component.invalid/v1/metrics",
                Resource.create(Attributes.builder().put("system_key",WorkflowServerTurnMetricsOwner.SYSTEM)
                        .put("service.name",WorkflowServerTurnMetricsOwner.PRODUCER)
                        .put("producer.id",WorkflowServerTurnMetricsOwner.PRODUCER).build()),
                Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of("x-component-test","server-turn-source"));
    }
    static void sample(WorkflowServerTurnMetricsOwner owner,InputTurnBoundaryFactory factory,AtomicLong clock,long first,long total){
        var pending=owner.businessStarted();var request=new ServeRequest();
        request.setConversationId("factory-component-"+(++serial));request.setMessages(List.of(Map.of("role","user","content","component")));
        request.setObservationContext(Context.root());var boundary=factory.openOwned(request);request.setInputTurnContext(boundary);
        var turn=pending.admit(factory,request,boundary);clock.addAndGet(first);
        turn.published(WorkflowTurnBusinessEvent.fromPublishedMap(Map.of("type","CHUNK","content","component business publication",
                "ai.metric.id","RUN-999","ai.metric.kind","client-injected","endpoint","/injected","result","injected")));
        clock.addAndGet(total-first);turn.terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
    }
    static Map<String,Metric> metrics(byte[] bytes) {
        try {
            var request=ExportMetricsServiceRequest.parseFrom(bytes);var metrics=new LinkedHashMap<String,Metric>();
            for(var resource:request.getResourceMetricsList())for(var scope:resource.getScopeMetricsList()) {
                if(scope.getScope().getName().equals("openjiuwen.workflow.server.turn.v1")) {
                    for(var metric:scope.getMetricsList())metrics.put(metric.getName(),metric);
                } else {
                    check(scope.getScope().getName().equals("io.opentelemetry.sdk.metrics")
                            && scope.getMetricsList().stream().allMatch(m->m.getName().equals("otel.sdk.metric_reader.collection.duration")),
                            "unexpected separate diagnostic scope: "+scope.getScope().getName());
                }
            }
            check(!metrics.isEmpty(),"owned workflow scope missing");
            return metrics;
        }catch(java.io.IOException invalid){throw new AssertionError(invalid);}
    }
    public static void main(String[] args)throws Exception {
        Path output=Path.of(args[0]);Files.createDirectories(output);
        check(NoNetworkHttpSenderProvider.class.getName().equals(System.getProperty("io.opentelemetry.sdk.common.export.HttpSenderProvider")),"no-network provider not pinned");
        var transportCalls=new AtomicInteger();
        SessionEventTransport transport=(id,producer,body)->{transportCalls.incrementAndGet();return new SessionEventTransport.DeliveryReceipt(SessionEventTransport.Disposition.ACCEPTED,id,null);};
        var clock=new AtomicLong(20_000_000_000L);
        OwnedSdkNativeMeterSource actual=source();
        check(NoNetworkHttpSenderProvider.created.get()==1,"actual factory did not select in-memory SPI; refuse to record or flush");
        // Test observation point only, on our owned wrapper; no SDK/Core/source implementation change.
        var wrapperField=OwnedSdkNativeMeterSource.class.getDeclaredField("exporter");wrapperField.setAccessible(true);
        var wrapper=wrapperField.get(actual);var delegateField=wrapper.getClass().getDeclaredField("delegate");delegateField.setAccessible(true);
        var capture=new CaptureExporter((io.opentelemetry.sdk.metrics.export.MetricExporter)delegateField.get(wrapper),output);
        delegateField.set(wrapper,capture);
        try(var outbox=new SessionEventOutbox(output.resolve("authority.db"),WorkflowServerTurnMetricsOwner.PRODUCER,transport,
                    Clock.systemUTC(),Duration.ZERO,Duration.ZERO);
            var owner=WorkflowServerTurnMetricsOwner.create(true,()->actual,clock::get)) {
            var factory=InputTurnBoundaryFactory.ownedInputV1(WorkflowServerTurnMetricsOwner.SYSTEM,WorkflowServerTurnMetricsOwner.PRODUCER,outbox,Clock.systemUTC());
            gate("factory_public_entry_loaded_from_reactor",()->{
                try {
                    var origin = java.nio.file.Path.of(OwnedSdkNativeMeterSource.class.getProtectionDomain()
                            .getCodeSource().getLocation().toURI());
                    WorkflowP05ProductionCallbackIntegrationTest.assertReactorJar(origin, "genai-metrics");
                    System.out.println("FACTORY_ORIGIN=" + origin);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
            gate("factory_reuses_real_provider_reader_exporter_and_preserves_request_configuration",()->{
                var config=NoNetworkHttpSenderProvider.lastConfig;
                check(config.getEndpoint().toString().equals("http://component.invalid/v1/metrics"),"endpoint changed");
                check(config.getTimeout().equals(Duration.ofSeconds(1)),"timeout changed");
                check(config.getContentType().equals("application/x-protobuf"),"wire format changed");
                check(config.getHeadersSupplier().get().get("x-component-test").equals(List.of("server-turn-source")),"header changed");
                check(actual.recordingEnabled() && !actual.exporting(),"factory fabricated export readiness before a sample");
            });
            sample(owner,factory,clock,12_500_000L,26_000_000L);flush(actual);
            check(NoNetworkHttpSenderProvider.messages.size()==1,"unexpected initial export count");
            byte[] first=NoNetworkHttpSenderProvider.messages.get(0);
            Files.write(output.resolve("workflow-server-turn-delta-01.protobuf"),first);
            Map<String,Metric> firstMetrics=metrics(first);
            gate("actual_MetricData_export_arguments_captured_before_serialization",()->{
                var captured=capture.snapshots.get(0);
                check(captured.size()==2,"unexpected initial MetricData batch");
                check(captured.stream().allMatch(m->m.get("scope").equals("openjiuwen.workflow.server.turn.v1")
                        && m.get("type").equals("HISTOGRAM") && m.get("aggregationTemporality").equals("DELTA")
                        && m.get("unit").equals("ms") && m.get("metricDataClass").toString().contains("MetricData")),"MetricData source not captured");
                check(Files.isRegularFile(output.resolve("metricdata-batch-01.json")),"MetricData snapshot missing");
            });
            gate("factory_scope_and_source_description_match_approved_contract",()->{
                check(firstMetrics.keySet().equals(Set.of(WorkflowServerTurnMetricsOwner.DURATION,WorkflowServerTurnMetricsOwner.FIRST)),"wrong metric names");
                for(var metric:firstMetrics.values())check(metric.getDescription().contains(WorkflowServerTurnMetricsOwner.SOURCE),"logical source description absent");
            });
            gate("factory_real_otlp_histograms_are_delta_ms_with_exact_values",()->{
                for(var metric:firstMetrics.values()) {
                    check(metric.hasHistogram() && metric.getUnit().equals("ms"),"wrong wire instrument/unit");
                    check(metric.getHistogram().getAggregationTemporality()==AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA,"factory did not set delta");
                    var point=metric.getHistogram().getDataPoints(0);
                    check(point.getCount()==1 && point.getStartTimeUnixNano()>0 && point.getTimeUnixNano()>=point.getStartTimeUnixNano(),"invalid time/count");
                    check(point.getSum()==(metric.getName().equals(WorkflowServerTurnMetricsOwner.DURATION)?26d:12.5d),"wrong actual owner value");
                    check(point.getExplicitBoundsList().equals(List.of(5d,10d,25d,50d,100d,200d,500d,1000d,2000d,5000d,10000d,30000d,60000d)),"bucket boundary drift");
                    check(point.getBucketCountsCount()==14 && point.getBucketCountsList().stream().mapToLong(Long::longValue).sum()==1,"bucket counts invalid");
                }
            });
            gate("factory_wire_resource_and_point_attributes_are_exact_and_low_cardinality",()->{
                try {
                    var wire=ExportMetricsServiceRequest.parseFrom(first);var resource=wire.getResourceMetrics(0).getResource();
                    var keys=resource.getAttributesList().stream().map(a->a.getKey()).collect(java.util.stream.Collectors.toSet());
                    check(keys.equals(Set.of("system_key","service.name","producer.id")),"unexpected resource/source attribute");
                    var duration=firstMetrics.get(WorkflowServerTurnMetricsOwner.DURATION).getHistogram().getDataPoints(0);
                    var attrs=new LinkedHashMap<String,String>();for(var a:duration.getAttributesList())attrs.put(a.getKey(),a.getValue().getStringValue());
                    check(attrs.equals(Map.of("endpoint",WorkflowServerTurnMetricsOwner.ENDPOINT,"result","completed",
                            "ai.metric.id","RUN-002","ai.metric.kind","timer")),"unexpected timer labels");
                    var firstAttrs=new LinkedHashMap<String,String>();for(var a:firstMetrics.get(WorkflowServerTurnMetricsOwner.FIRST).getHistogram().getDataPoints(0).getAttributesList())firstAttrs.put(a.getKey(),a.getValue().getStringValue());
                    check(firstAttrs.equals(Map.of("ai.metric.id","RUN-003","ai.metric.kind","timer")),"RUN003 contains endpoint/result/high cardinality labels");
                } catch(java.io.IOException invalid){throw new AssertionError(invalid);}
            });
            gate("governance_ids_are_fixed_to_canonical_instruments_and_ignore_event_injection",()->{
                for(var metric:firstMetrics.values()) {
                    var attrs=new LinkedHashMap<String,String>();for(var a:metric.getHistogram().getDataPoints(0).getAttributesList())attrs.put(a.getKey(),a.getValue().getStringValue());
                    check(attrs.get("ai.metric.id").equals(metric.getName().equals(WorkflowServerTurnMetricsOwner.DURATION)?"RUN-002":"RUN-003"),"id does not match instrument");
                    check("timer".equals(attrs.get("ai.metric.kind")) && !attrs.containsValue("injected") && !attrs.containsValue("client-injected"),"event injected governance/business attributes");
                }
            });
            sample(owner,factory,clock,7_250_000L,10_000_000L);flush(actual);
            check(NoNetworkHttpSenderProvider.messages.size()==2,"unexpected second export count");
            byte[] second=NoNetworkHttpSenderProvider.messages.get(1);
            Files.write(output.resolve("workflow-server-turn-delta-02.protobuf"),second);
            var secondMetrics=metrics(second);
            gate("second_flush_is_delta_not_cumulative_and_first_flush_not_replayed",()->{
                for(var metric:secondMetrics.values()) {
                    var point=metric.getHistogram().getDataPoints(0);
                    check(point.getCount()==1 && point.getSum()==(metric.getName().equals(WorkflowServerTurnMetricsOwner.DURATION)?10d:7.25d),"cumulative or replayed sample");
                }
                check(actual.exporting(),"in-memory component ACK not observed by health tracker");
            });
            gate("SDK_reader_diagnostics_remain_a_separate_scope_not_RUN_metrics",()->{
                try {
                    var wire=ExportMetricsServiceRequest.parseFrom(second);
                    var scopes=wire.getResourceMetricsList().stream().flatMap(r->r.getScopeMetricsList().stream()).toList();
                    check(scopes.stream().anyMatch(s->s.getScope().getName().equals("io.opentelemetry.sdk.metrics")
                            && s.getMetricsList().stream().anyMatch(m->m.getName().equals("otel.sdk.metric_reader.collection.duration"))),"actual SDK diagnostic not preserved");
                }catch(java.io.IOException invalid){throw new AssertionError(invalid);}
            });
            gate("no_session_dispatch_or_real_http_was_used",()->check(transportCalls.get()==0 && NoNetworkHttpSenderProvider.created.get()==1,"unexpected dispatch/provider"));
        }
        gate("close_is_idempotent_closes_reader_exporter_and_disables_recording_flush",()->{
            int closes=NoNetworkHttpSenderProvider.shutdowns.get();actual.close();actual.close();
            check(closes==1 && NoNetworkHttpSenderProvider.shutdowns.get()==1,"sender closed repeatedly or leaked");
            check(!actual.recordingEnabled() && !actual.exporting() && !actual.forceFlush().isSuccess(),"closed source still active");
        });
        gate("invalid_endpoint_preserves_original_guard_before_sender_creation",()->{
            int created=NoNetworkHttpSenderProvider.created.get();
            try {
                OwnedSdkNativeMeterSource.workflowServerTurnOtlp("http://component.invalid/not-metrics",Resource.empty(),
                        Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of());
                throw new AssertionError("invalid endpoint accepted");
            } catch(IllegalArgumentException expected){check("METER_ENDPOINT_INVALID".equals(expected.getMessage()),"guard changed");}
            check(NoNetworkHttpSenderProvider.created.get()==created,"invalid endpoint reached sender");
        });
        gate("old_public_otlp_factory_scope_and_cumulative_behavior_unchanged",()->{
            var legacy=OwnedSdkNativeMeterSource.otlp("http://component.invalid/v1/metrics",Resource.empty(),Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of());
            try {
                var histogram=legacy.meter().histogramBuilder("component.legacy.factory").build();
                histogram.record(3);flush(legacy);histogram.record(5);flush(legacy);
                var messages=NoNetworkHttpSenderProvider.messages;
                try {
                    var wire=ExportMetricsServiceRequest.parseFrom(messages.get(messages.size()-1));
                    var scope=wire.getResourceMetricsList().stream().flatMap(r->r.getScopeMetricsList().stream())
                            .filter(s->s.getScope().getName().equals("bank.native-execution")).findFirst().orElseThrow();
                    var metric=scope.getMetrics(0);check(scope.getScope().getName().equals("bank.native-execution"),"legacy scope drift");
                    check(metric.getHistogram().getAggregationTemporality()==AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE,"legacy temporality drift");
                    check(metric.getHistogram().getDataPoints(0).getCount()==2 && metric.getHistogram().getDataPoints(0).getSum()==8,"legacy cumulative behavior drift");
                } catch(java.io.IOException invalid){throw new AssertionError(invalid);}
            } finally {legacy.close();}
        });
        System.out.println("FACTORY_GATES="+passed+"; REAL_HTTP_REQUESTS=0; SOCKETS=0; SHARED_WRITES=0; MAVEN_RUNS=0; ACK=COMPONENT_STUB_ONLY");
    }
}
