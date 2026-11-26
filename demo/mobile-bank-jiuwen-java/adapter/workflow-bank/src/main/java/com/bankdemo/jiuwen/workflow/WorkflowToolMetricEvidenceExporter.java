package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Optional local typed MetricData evidence on the existing export path. No second reader/provider. */
final class WorkflowToolMetricEvidenceExporter implements MetricExporter {
    static final String INSTRUMENT="bank.jiuwen.tool.execution.count";
    static final String SCOPE="bank.native-execution";
    static final String SYSTEM="mobile-bank-jiuwen-java";
    static final String PRODUCER="mobile-bank-jiuwen-java-workflow";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int COMPLETION_RESERVE=2048;
    record Limits(int maxExports,long maxBytes,int maxSeconds) {
        Limits {
            if(maxExports<1||maxExports>12||maxBytes<2048||maxBytes>1048576||maxSeconds<1||maxSeconds>600)
                throw new IllegalArgumentException("METRIC_EVIDENCE_LIMIT_INVALID");
        }
        static Limits defaults(){return new Limits(6,65536,120);}
    }
    record Binding(String candidateSha256,String runtimeId,long processId) {
        Binding {
            if(candidateSha256==null || !candidateSha256.matches("[0-9a-fA-F]{64}")
                    || runtimeId==null || !runtimeId.matches("[A-Za-z0-9_.-]{1,128}") || processId<=0)
                throw new IllegalArgumentException("METRIC_EVIDENCE_BINDING_INVALID");
        }
    }
    interface Sink { void write(String fileName,byte[] bytes) throws Exception; }
    static Sink directory(Path directory) {
        Objects.requireNonNull(directory);
        return (name,bytes)-> {
            Files.createDirectories(directory);
            if(!directory.toRealPath().equals(directory.toAbsolutePath().normalize()))
                throw new IllegalArgumentException("METRIC_EVIDENCE_DIRECTORY_REDIRECTED");
            Files.write(directory.resolve(name),bytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        };
    }
    private final MetricExporter delegate;
    private final Sink sink;
    private final Binding binding;
    private final Limits limits;
    private final LongSupplier clock;
    private final AtomicLong sequence=new AtomicLong(), lost=new AtomicLong();
    private final AtomicLong skipped=new AtomicLong();
    private int captures;
    private long reservedBytes, firstCaptureNanos;
    private boolean started;
    private boolean byteBudgetExhausted;
    WorkflowToolMetricEvidenceExporter(MetricExporter delegate,Sink sink,Binding binding) {
        this(delegate,sink,binding,Limits.defaults(),System::nanoTime);
    }
    WorkflowToolMetricEvidenceExporter(MetricExporter delegate,Sink sink,Binding binding,Limits limits,LongSupplier clock) {
        this.delegate=Objects.requireNonNull(delegate);this.sink=Objects.requireNonNull(sink);this.binding=Objects.requireNonNull(binding);
        this.limits=Objects.requireNonNull(limits);this.clock=Objects.requireNonNull(clock);
    }
    long lostEvidence() {return lost.get();}
    long skippedByLimit(){return skipped.get();}
    private synchronized boolean exhausted() {
        return byteBudgetExhausted || captures>=limits.maxExports() || reservedBytes>=limits.maxBytes()
                || started && clock.getAsLong()-firstCaptureNanos>limits.maxSeconds()*1_000_000_000L;
    }
    private synchronized boolean reserve(int bytes) {
        if(exhausted()){skipped.incrementAndGet();return false;}
        if(bytes+COMPLETION_RESERVE>limits.maxBytes()-reservedBytes) {byteBudgetExhausted=true;skipped.incrementAndGet();return false;}
        if(!started){firstCaptureNanos=clock.getAsLong();started=true;}
        captures++;reservedBytes+=bytes+COMPLETION_RESERVE;return true;
    }
    @Override public CompletableResultCode export(Collection<MetricData> metrics) {
        if(exhausted()){skipped.incrementAndGet();return delegate.export(metrics);}
        String id=String.format(Locale.ROOT,"%08d-%s",sequence.incrementAndGet(),UUID.randomUUID());
        // Serialize before delegating; never retain REUSABLE_DATA objects for an async callback.
        String digest=null;
        try {
            var snapshots=new ArrayList<Map<String,Object>>();
            if(metrics!=null) for(var metric:metrics) {
                var snapshot=snapshot(metric);
                if(snapshot!=null) snapshots.add(snapshot);
            }
            if(!snapshots.isEmpty()) {
                var record=envelope(id,"SDK_METRICDATA_TYPED_SNAPSHOT_V1");
                record.put("metrics",snapshots);record.put("wireBytesCaptured",false);
                byte[] bytes=JSON.writeValueAsBytes(record);
                if(reserve(bytes.length)) {
                    sink.write(id+"-metricdata.json",bytes);
                    digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                }
            }
        } catch(Throwable failure) {lost.incrementAndGet();}
        final String snapshotDigest=digest;
        try {
            CompletableResultCode result=delegate.export(metrics);
            if(snapshotDigest!=null) {
                if(result==null) completion(id,snapshotDigest,"NULL_DELEGATE_RESULT");
                else result.whenComplete(()->completion(id,snapshotDigest,result.isSuccess()?"DELEGATE_COMPLETED_SUCCESS":"DELEGATE_COMPLETED_FAILURE"));
            }
            return result;
        } catch(RuntimeException | Error failure) {
            if(snapshotDigest!=null) completion(id,snapshotDigest,"DELEGATE_THROW");
            throw failure;
        }
    }
    private void completion(String id,String sha,String state) {
        try {
            var record=envelope(id,"SDK_METRIC_EXPORT_COMPLETION_V1");
            record.put("snapshotSha256",sha);record.put("state",state);
            record.put("downstreamPersistenceProven",false);
            byte[] bytes=JSON.writeValueAsBytes(record);
            if(bytes.length>COMPLETION_RESERVE)throw new IllegalArgumentException("METRIC_EVIDENCE_COMPLETION_TOO_LARGE");
            sink.write(id+"-completion.json",bytes);
        } catch(Throwable failure) {lost.incrementAndGet();}
    }
    private Map<String,Object> envelope(String id,String schema) {
        var value=new LinkedHashMap<String,Object>();value.put("schema",schema);value.put("exportId",id);
        value.put("atUtc",Instant.now().toString());value.put("candidateSha256",binding.candidateSha256());
        value.put("runtimeReference",binding.runtimeId());value.put("processId",binding.processId());
        value.put("bindingIsMetricLabel",false);return value;
    }
    private Map<String,Object> snapshot(MetricData metric) {
        if(metric==null || !INSTRUMENT.equals(metric.getName()) || !SCOPE.equals(metric.getInstrumentationScopeInfo().getName()))return null;
        var resources=metric.getResource().getAttributes();
        if(!SYSTEM.equals(resources.get(AttributeKey.stringKey("system_key")))
                || !PRODUCER.equals(resources.get(AttributeKey.stringKey("producer.id")))
                || !PRODUCER.equals(resources.get(AttributeKey.stringKey("service.name"))))return null;
        var result=new LinkedHashMap<String,Object>();
        result.put("name",metric.getName());result.put("unit",metric.getUnit());result.put("type",metric.getType().name());
        result.put("scopeName",metric.getInstrumentationScopeInfo().getName());
        result.put("scopeVersion",metric.getInstrumentationScopeInfo().getVersion());
        result.put("scopeSchemaUrl",metric.getInstrumentationScopeInfo().getSchemaUrl());
        result.put("resource",Map.of("system_key",SYSTEM,"producer.id",PRODUCER,"service.name",PRODUCER));
        result.put("redactedResourceAttributeCount",resources.size()-3);
        result.put("resourceSchemaUrl",metric.getResource().getSchemaUrl());
        if(metric.getType()!=MetricDataType.LONG_SUM) {result.put("captureState","UNSUPPORTED_TYPE");return result;}
        var sum=metric.getLongSumData();result.put("temporality",sum.getAggregationTemporality().name());result.put("monotonic",sum.isMonotonic());
        var points=new ArrayList<Map<String,Object>>();int rejected=0;
        for(var point:sum.getPoints()) {
            String tool=point.getAttributes().get(AttributeKey.stringKey("tool_name"));
            if(point.getAttributes().size()!=1 || !Set.of("execute_transfer","recommend_wealth").contains(tool==null?"":tool)
                    || points.size()>=2) {rejected++;continue;}
            var p=new LinkedHashMap<String,Object>();p.put("attributes",Map.of("tool_name",tool));
            p.put("startEpochNanos",Long.toString(point.getStartEpochNanos()));p.put("epochNanos",Long.toString(point.getEpochNanos()));
            p.put("value",point.getValue());p.put("exemplarCount",point.getExemplars().size());points.add(p);
        }
        result.put("points",points);result.put("rejectedPointCount",rejected);
        result.put("captureState",rejected==0?"CAPTURED":"PARTIAL_REDACTED");return result;
    }
    @Override public AggregationTemporality getAggregationTemporality(InstrumentType type){return delegate.getAggregationTemporality(type);}
    @Override public Aggregation getDefaultAggregation(InstrumentType type){return delegate.getDefaultAggregation(type);}
    @Override public MemoryMode getMemoryMode(){return delegate.getMemoryMode();}
    @Override public CompletableResultCode flush(){return delegate.flush();}
    @Override public CompletableResultCode shutdown(){return delegate.shutdown();}
}
