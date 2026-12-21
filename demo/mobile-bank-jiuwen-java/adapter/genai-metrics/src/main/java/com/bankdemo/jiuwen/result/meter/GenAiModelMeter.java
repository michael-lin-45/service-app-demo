package com.bankdemo.jiuwen.result.meter;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Versioned real text-provider source. Never a diagnostic NativeMeterSource Spring bean. */
public final class GenAiModelMeter implements AutoCloseable {
    public static final String SCOPE = "openjiuwen.gen_ai.model.v1";
    public static final String DURATION = "gen_ai.client.operation.duration";
    public static final String TOKENS = "gen_ai.client.token.usage";
    public static final String FIRST_OUTPUT = "gen_ai.client.operation.time_to_first_chunk";
    private final OwnedSdkNativeMeterSource source;
    private final NativeExecutionMeter recorder;
    /** Pure observation; caller owns the existing logger provider and its delivery pipeline. */
    @FunctionalInterface public interface QualificationSink { void observed(TokenQualification value); }
    public record TokenQualification(Resource metricResource, Attributes pointAttributes,
                                     long startEpochNanos,long endEpochNanos,String state) { }
    private final Resource qualificationResource;
    private final QualificationSink qualificationSink;
    private final java.util.concurrent.atomic.AtomicLong qualificationFailures=new java.util.concurrent.atomic.AtomicLong();
    public long qualificationFailures(){return qualificationFailures.get();}
    private static boolean validQualificationResource(Resource resource) {
        if(resource==null||resource.getAttributes().size()!=3||resource.getSchemaUrl()!=null)return false;
        for(String key:java.util.List.of("service.name","system_key","producer.id")) {
            String value=resource.getAttribute(io.opentelemetry.api.common.AttributeKey.stringKey(key));
            if(value==null||!value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))return false;
        }
        return "mobile-bank-jiuwen-java".equals(resource.getAttribute(io.opentelemetry.api.common.AttributeKey.stringKey("system_key")));
    }
    private final java.util.List<TrustedExecution.ModelObservation> observations = new java.util.ArrayList<>();
    private long lostObservations;
    public static final long MAX_EXACT_TOKENS = 9_007_199_254_740_991L;
    private final java.util.Map<Attributes,Long> recordedTokenTotals = new java.util.HashMap<>();
    private long unsupportedTokenValues;

    public synchronized java.util.List<TrustedExecution.ModelObservation> observations() { return java.util.List.copyOf(observations); }
    public synchronized long lostObservations() { return lostObservations; }
    public synchronized long unsupportedTokenValues() { return unsupportedTokenValues; }
    private synchronized boolean addExactTokens(LongCounter counter,long value,Attributes labels) {
        long total=recordedTokenTotals.getOrDefault(labels,0L);
        if(value<0 || value>MAX_EXACT_TOKENS || total>MAX_EXACT_TOKENS-value) { unsupportedTokenValues++;return false; }
        counter.add(value,labels);recordedTokenTotals.put(labels,total+value);return true;
    }
    private synchronized void observe(TrustedExecution.ModelObservation value) {
        if (observations.size() >= 2048) { lostObservations++; return; }
        observations.add(value);
    }

    GenAiModelMeter(OwnedSdkNativeMeterSource source) { this(source,null,null); }
    GenAiModelMeter(OwnedSdkNativeMeterSource source,Resource resource,QualificationSink sink) {
        if(sink!=null&&!validQualificationResource(resource))throw new IllegalArgumentException("TOKEN_QUALIFICATION_RESOURCE_REQUIRED");
        this.source = source;this.qualificationResource=resource;this.qualificationSink=sink;
        DoubleHistogram duration = source.meter().histogramBuilder(DURATION).setUnit("s")
                .setDescription("Actual text-provider dispatch through terminal consumption")
                .setExplicitBucketBoundariesAdvice(Arrays.stream(OtelNativeExecutionMeter.RUN_005_BUCKETS_MS)
                        .map(ms -> ms / 1000.0).boxed().toList()).build();
        LongCounter tokens = source.meter().counterBuilder(TOKENS).setUnit("{token}")
                .setDescription("Explicit per-direction provider Usage, once per actual call").build();
        DoubleHistogram firstOutput = source.meter().histogramBuilder(FIRST_OUTPUT).setUnit("s")
                .setDescription("Dispatch to first effective consumed provider text or tool-call fragment")
                .setExplicitBucketBoundariesAdvice(Arrays.stream(OtelNativeExecutionMeter.RUN_005_BUCKETS_MS)
                        .map(ms -> ms / 1000.0).boxed().toList()).build();
        this.recorder = new NativeExecutionMeter() {
            @Override public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call) {
                return new LlmMeasurement() {
                    private boolean finished, firstSeen, responseConflict;
                    private Long started, first,startedEpoch;
                    private TrustedExecution.TrustedProviderUsage usage;
                    private final java.util.List<TrustedExecution.ProviderExchangeObservation> providerExchanges =
                            new java.util.ArrayList<>();
                    private boolean validCall() { return call!=null && call.model()!=null && !call.model().isBlank(); }
                    @Override public synchronized void startedAt(long nanos) { if (!finished && started==null) started=nanos; }
                    @Override public synchronized void providerStartedAt(long nanos,long epochNanos) {
                        if(!finished&&started==null&&epochNanos>=0){started=nanos;startedEpoch=epochNanos;}
                    }
                    @Override public synchronized void firstOutput(long nanos) {
                        if (finished || firstSeen) return;
                        firstSeen=true;
                        if (started==null || !source.recordingEnabled() || !validCall()) return;
                        long elapsed;
                        try { elapsed=Math.subtractExact(nanos,started); } catch(ArithmeticException invalid) { return; }
                        if (elapsed<0) return;
                        first=nanos;
                        firstOutput.record(elapsed/1_000_000_000.0,Attributes.builder()
                                .put("gen_ai.operation.name","chat").put("gen_ai.request.model",call.model())
                                .put("streaming",call.stream()).build());
                    }
                    @Override public synchronized void providerUsage(TrustedExecution.TrustedProviderUsage next) {
                        if (finished || next==null || !"DIRECT_PROVIDER_USAGE_V1".equals(next.sourceVersion())) return;
                        if (usage!=null && usage.responseId()!=null && next.responseId()!=null && !usage.responseId().equals(next.responseId())) responseConflict=true;
                        String in=next.inputState(), out=next.outputState();
                        boolean keepIn="MISSING".equals(in) && usage!=null, keepOut="MISSING".equals(out) && usage!=null;
                        usage=new TrustedExecution.TrustedProviderUsage(next.sourceVersion(),next.responseId()!=null?next.responseId():usage==null?null:usage.responseId(),
                                keepIn?usage.inputState():in,keepIn?usage.inputTokens():next.inputTokens(),
                                keepOut?usage.outputState():out,keepOut?usage.outputTokens():next.outputTokens());
                    }
                    @Override public synchronized void providerExchange(
                            TrustedExecution.ProviderExchangeObservation observation) {
                        if (!finished && observation != null) providerExchanges.add(observation);
                    }
                    private String recordTokens(String state,Long value,String type) {
                        if (responseConflict) return "RESPONSE_CONFLICT";
                        if (!"PRESENT".equals(state)) return state==null?"MISSING":state;
                        if (value==null || value<0) return "INVALID";
                        return addExactTokens(tokens,value,tokenLabels(type))?"RECORDED":"UNSUPPORTED_RANGE";
                    }
                    private Attributes tokenLabels(String type) {
                        var labels=Attributes.builder().put("gen_ai.request.model",call.model()).put("gen_ai.token.type",type);
                        if(call.agent()!=null&&call.agent().agentId()!=null&&call.agent().agentId().matches("[A-Za-z][A-Za-z0-9_.:-]{0,127}"))labels.put("agent_id",call.agent().agentId());
                        return labels.build();
                    }
                    private void qualify(String state,String direction,long durationNanos) {
                        if(qualificationSink==null||started==null||startedEpoch==null||!java.util.Set.of("MISSING","INVALID","RESPONSE_CONFLICT","UNSUPPORTED_RANGE").contains(state))return;
                        try {
                            long endedEpoch=Math.addExact(startedEpoch,durationNanos);
                            qualificationSink.observed(new TokenQualification(qualificationResource,tokenLabels(direction),startedEpoch,endedEpoch,state));
                        } catch(Throwable unavailable) { qualificationFailures.incrementAndGet(); }
                    }
                    @Override public synchronized void finish(TrustedExecution.TrustedLlmCompletion completion) {
                        if (finished) return;
                        finished=true;
                        if (completion==null || completion.nanos()<0 || !validCall()) return;
                        if (!java.util.Set.of(TrustedExecution.COMPLETED,TrustedExecution.FAILED,TrustedExecution.CANCELLED).contains(completion.outcome())) return;
                        String inputState="NOT_RECORDING",outputState="NOT_RECORDING";
                        if (source.recordingEnabled()) {
                            var attributes=Attributes.builder().put("gen_ai.operation.name","chat").put("gen_ai.request.model",call.model()).build();
                            duration.record(completion.nanos()/1_000_000_000.0,attributes);
                            inputState=usage==null?"MISSING":recordTokens(usage.inputState(),usage.inputTokens(),"input");
                            outputState=usage==null?"MISSING":recordTokens(usage.outputState(),usage.outputTokens(),"output");
                        }
                        observe(new TrustedExecution.ModelObservation(call,started,first,usage,completion.outcome(),
                                completion.nanos(),inputState,outputState,providerExchanges));
                        qualify(inputState,"input",completion.nanos());qualify(outputState,"output",completion.nanos());
                    }
                };
            }
            @Override public void toolExecuted(TrustedExecution.TrustedToolExecution execution) {
                // Tool metrics retain their existing owner and governed IDs.
            }
            @Override public boolean recordingEnabled() { return source.recordingEnabled(); }
            @Override public boolean exporting() { return source.exporting(); }
        };
    }

    /** Create only from this deployment's explicit versioned configuration; default-off is enforced by the bean. */
    public static GenAiModelMeter configured(Environment env) {return configured(env,null);}
    public static GenAiModelMeter configured(Environment env,QualificationSink sink) {
        String prefix = "bank.genai-metrics.";
        if (!"GENAI_MODEL_V1".equals(env.getProperty(prefix + "source-version")))
            throw new IllegalArgumentException("GENAI_SOURCE_VERSION_INVALID");
        if (env.getProperty("bank.native-execution-meter.enabled", Boolean.class, false)
                && env.getProperty("bank.native-model-observation.enabled", Boolean.class, false))
            throw new IllegalArgumentException("GENAI_DUPLICATE_MODEL_OWNER");
        String system = env.getProperty(prefix + "system-key", "");
        String service = env.getProperty(prefix + "service-name", env.getProperty("spring.application.name", ""));
        String producer = env.getProperty(prefix + "producer-id", "");
        long interval = env.getProperty(prefix + "interval-ms", Long.class, 10000L);
        long fresh = env.getProperty(prefix + "freshness-ms", Long.class, 30000L);
        long timeout = env.getProperty(prefix + "timeout-ms", Long.class, 5000L);
        if (!"mobile-bank-jiuwen-java".equals(system) || !service.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                || !producer.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}") || interval < 100 || interval > 3600000
                || fresh < interval || fresh > 7200000 || timeout <= 0 || timeout > 30000)
            throw new IllegalArgumentException("GENAI_DEPLOYMENT_CONFIG_INVALID");
        var attributes = Attributes.builder().put("service.name", service).put("system_key", system)
                .put("producer.id", producer).build();
        String token = env.getProperty("OBS_INGEST_TOKEN", "");
        Map<String,String> headers = token.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + token);
        Resource resource=Resource.create(attributes);
        if(sink!=null&&!validQualificationResource(resource))throw new IllegalArgumentException("TOKEN_QUALIFICATION_RESOURCE_REQUIRED");
        return new GenAiModelMeter(OwnedSdkNativeMeterSource.genAiOtlp(env.getProperty(prefix + "endpoint", ""),
                resource, Duration.ofMillis(interval), Duration.ofMillis(fresh),
                Duration.ofMillis(timeout), headers),resource,sink);
    }

    public NativeExecutionMeter recorder() { return recorder; }
    public CompletableResultCode forceFlush() { return source.forceFlush(); }
    @Override public void close() { source.close(); }
}
