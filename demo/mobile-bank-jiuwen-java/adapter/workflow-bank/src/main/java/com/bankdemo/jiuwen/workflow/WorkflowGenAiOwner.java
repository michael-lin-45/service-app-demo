package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.GenAiModelMeter;
import com.bankdemo.jiuwen.result.meter.NativeExecutionMeter;
import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation;
import com.bankdemo.jiuwen.result.meter.ProviderStreamMessageModel;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import com.bankdemo.jiuwen.result.meter.WorkflowCallAdmission;
import com.openjiuwen.core.foundation.llm.Model;
import io.opentelemetry.sdk.common.CompletableResultCode;
import jakarta.annotation.PreDestroy;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Opt-in Workflow owner of the unchanged canonical provider meter; never a Root-task or HTTP-turn counter. */
@Component
@org.springframework.context.annotation.Conditional(WorkflowGenAiOwner.Enabled.class)
final class WorkflowGenAiOwner implements AutoCloseable {
    private final GenAiModelMeter owner;
    private final WorkflowSessionObservationSource sessionSource;
    private final WorkflowAgentMetrics agentMetrics;
    private final Supplier<WorkflowLifecycleMeters> lifecycleMeters;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final boolean streamEnabled;
    private final ProviderStreamMessageModel.Engine streamEngine;
    private java.time.Duration transferBudget=java.time.Duration.ofSeconds(30),wealthBudget=java.time.Duration.ofSeconds(30);

    static final class Enabled implements org.springframework.context.annotation.Condition {
        public boolean matches(org.springframework.context.annotation.ConditionContext c,org.springframework.core.type.AnnotatedTypeMetadata m) {
            return c.getEnvironment().getProperty("workflow.bank.genai-metrics.enabled",Boolean.class,false)
                    ||c.getEnvironment().getProperty("workflow.bank.token-qualification.enabled",Boolean.class,false)
                    ||c.getEnvironment().getProperty("bank.provider-stream-message.enabled",Boolean.class,false);
        }
    }
    WorkflowGenAiOwner(Environment environment){this(environment,java.util.Optional.empty());}
    @org.springframework.beans.factory.annotation.Autowired
    WorkflowGenAiOwner(Environment environment,java.util.Optional<io.opentelemetry.sdk.logs.SdkLoggerProvider> provider) {
        boolean qualification=environment.getProperty("workflow.bank.token-qualification.enabled",Boolean.class,false);
        if(qualification&&(!environment.getProperty("workflow.bank.genai-metrics.enabled",Boolean.class,false)
                ||!"KNOWN_MISSING_USAGE_V1".equals(environment.getProperty("workflow.bank.token-qualification.version"))))
            throw new IllegalArgumentException("TOKEN_QUALIFICATION_OWNER_CONFIG_REQUIRED");
        if(qualification&&provider.isEmpty())throw new IllegalArgumentException("TOKEN_QUALIFICATION_LOG_PROVIDER_REQUIRED");
        if (!"agent".equals(environment.getProperty("workflow.bank.execution-mode", "deterministic"))) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_AGENT_MODE_REQUIRED");
        }
        if (!WorkflowBankApplication.SYSTEM_KEY.equals(environment.getProperty("bank.genai-metrics.system-key"))
                || !WorkflowBankApplication.PRODUCER.equals(environment.getProperty("bank.genai-metrics.service-name"))) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_RESOURCE_IDENTITY_REQUIRED");
        }
        if (environment.getProperty("bank.genai-metrics.enabled", Boolean.class, false)
                || environment.getProperty("bank.native-model-observation.enabled", Boolean.class, false)) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_DUPLICATE_OWNER");
        }
        streamEnabled=environment.getProperty("bank.provider-stream-message.enabled",Boolean.class,false);
        if(streamEnabled&&!environment.getProperty("workflow.bank.genai-metrics.enabled",Boolean.class,false))throw new IllegalArgumentException("STREAM_REQUIRES_GENAI_OWNER");
        if(streamEnabled){transferBudget=understandingBudget(environment,"transfer");wealthBudget=understandingBudget(environment,"wealth-filter");}
        GenAiModelMeter created=GenAiModelMeter.configured(environment,qualification?new TokenQualificationLog(provider.orElseThrow()):null);
        WorkflowAgentMetrics nativeOwner=null;
        try {
            if(environment.getProperty("workflow.bank.native-metrics.enabled",Boolean.class,false))nativeOwner=WorkflowAgentMetrics.configured(environment);
        } catch(RuntimeException failure){created.close();throw failure;}
        owner=created;agentMetrics=nativeOwner;
        sessionSource=environment.getProperty("workflow.bank.session-observation.enabled",Boolean.class,false)
                ? new WorkflowSessionObservationSource(owner.recorder()) : null;
        streamEngine=streamEnabled?new ProviderStreamMessageModel.Engine():null;
        lifecycleMeters=WorkflowLifecycleMeters::activeOrNoop;
    }
    /** Component seam: real owner/meter, in-process exporter, no independent network exporter. */
    WorkflowGenAiOwner(GenAiModelMeter meter,boolean enabled){this(meter,enabled,WorkflowLifecycleMeters::activeOrNoop);}
    WorkflowGenAiOwner(GenAiModelMeter meter,boolean enabled,Supplier<WorkflowLifecycleMeters> lifecycleMeters){
        owner=meter;sessionSource=null;agentMetrics=null;streamEnabled=enabled;
        streamEngine=enabled?new ProviderStreamMessageModel.Engine():null;
        this.lifecycleMeters=Objects.requireNonNull(lifecycleMeters,"lifecycleMeters");
    }
    private static java.time.Duration understandingBudget(Environment e,String role){
        long defaultMs="transfer".equals(role)?40000L:30000L;
        long ms=e.getProperty("bank.provider-stream-message."+role+"-budget-ms",Long.class,defaultMs);
        if(ms<1||ms>180000)throw new IllegalArgumentException("UNDERSTANDING_ROLE_BUDGET_INVALID");return java.time.Duration.ofMillis(ms);
    }

    /** Reuses the container's standard provider; never owns or closes it or a second queue. */
    static final class TokenQualificationLog implements GenAiModelMeter.QualificationSink {
        static final String EVENT="bank.gen_ai.token.usage.qualification.v1";
        private final io.opentelemetry.api.logs.Logger logger;
        private final com.fasterxml.jackson.databind.ObjectMapper jsonWriter=new com.fasterxml.jackson.databind.ObjectMapper();
        TokenQualificationLog(io.opentelemetry.sdk.logs.SdkLoggerProvider provider) {
            logger=Objects.requireNonNull(provider).get("bank.gen_ai.token.qualification.v1");
        }
        public void observed(GenAiModelMeter.TokenQualification value) {
            try {
                var resource=new java.util.ArrayList<java.util.Map<String,Object>>();
                value.metricResource().getAttributes().forEach((key,item)->resource.add(java.util.Map.of("key",key.getKey(),"value",java.util.Map.of("stringValue",item))));
                String json=jsonWriter.writeValueAsString(resource);
                if(json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>4096)throw new IllegalArgumentException("TOKEN_QUALIFICATION_RESOURCE_TOO_LARGE");
                var record=logger.logRecordBuilder().setContext(io.opentelemetry.context.Context.root())
                        .setTimestamp(value.endEpochNanos(),java.util.concurrent.TimeUnit.NANOSECONDS)
                        .setEventName(EVENT).setBody(EVENT).setSeverity(io.opentelemetry.api.logs.Severity.INFO)
                        .setAttribute("bank.token.qualification.version","KNOWN_MISSING_USAGE_V1")
                        .setAttribute("bank.token.qualification.state",value.state())
                        .setAttribute("bank.token.call.start_unix_nano",value.startEpochNanos())
                        .setAttribute("bank.token.call.end_unix_nano",value.endEpochNanos())
                        .setAttribute("bank.metric.resource.attributes",json)
                        .setAttribute("bank.metric.scope.name",GenAiModelMeter.SCOPE).setAttribute("bank.metric.scope.version","")
                        .setAttribute("bank.metric.name",GenAiModelMeter.TOKENS).setAttribute("bank.metric.unit","{token}");
                value.pointAttributes().forEach((key,item)->record.setAttribute(key.getKey(),(String)item));
                record.emit();
            } catch(RuntimeException failure){throw failure;}catch(Exception failure){throw new IllegalStateException("TOKEN_QUALIFICATION_SERIALIZATION_UNAVAILABLE");}
        }
    }

    Model observe(Model original) {
        Objects.requireNonNull(original, "original");
        if(closed.get())return original;
        if (streamEnabled) {
            // 保留 StreamingModel 作为外层，确保 ProviderStreamOptIn 类型判断与 WorkflowFirstOutput.target.model == this 生效，
            // 否则所有流式调用都会静默退化为非流式导致 Jiuwen 侧 RUN-004 (TTFT) 缺失。
            return new StreamingModel(original);
        }
        return new ModelFailureBoundary(NativeModelMeterObservation.actualProvider(original, meterRecorder()));
    }

    /** Records a provider failure when the caller did not already open a WorkflowModelObservation. */
    private final class ModelFailureBoundary extends Model {
        private final Model delegate;

        private ModelFailureBoundary(Model delegate) {
            super(delegate);
            this.delegate = delegate;
        }

        @Override
        public java.util.concurrent.CompletionStage<com.openjiuwen.core.foundation.llm.schema.AssistantMessage> invoke(
                java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,
                com.openjiuwen.core.foundation.llm.ModelInvokeOptions options) {
            boolean owned = WorkflowModelObservation.currentFailureClaim() != null;
            if (!owned) {
                recordBoundaryStarted(delegate);
            }
            return delegate.invoke(messages, options).whenComplete((result, failure) -> {
                if (failure != null && !owned) {
                    recordBoundaryFailed(delegate, failure);
                }
            });
        }

        @Override
        public java.util.Iterator<com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk> stream(
                java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,
                com.openjiuwen.core.foundation.llm.ModelInvokeOptions options) {
            return delegate.stream(messages, options);
        }
    }

    private void recordBoundaryStarted(Model model) {
        String modelName = model.getModelConfig() == null ? null : model.getModelConfig().getModelName();
        lifecycleMeters.get().recordLlmCallStarted(modelName);
    }

    private void recordBoundaryFailed(Model model, Throwable failure) {
        String modelName = model.getModelConfig() == null ? null : model.getModelConfig().getModelName();
        Throwable current = failure;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        String errorType = current == null || current.getClass().getSimpleName() == null
                || current.getClass().getSimpleName().isBlank()
                ? "error" : current.getClass().getSimpleName();
        lifecycleMeters.get().recordLlmCallFailed(modelName, errorType);
    }
    private NativeExecutionMeter meterRecorder() {
        NativeExecutionMeter delegate = sessionSource == null ? owner.recorder() : sessionSource;
        return new LlmLifecycleMeter(delegate, lifecycleMeters);
    }
    private final class StreamingModel extends Model implements WorkflowModelFactory.ProviderStreamOptIn {
        private final Model original;
        StreamingModel(Model original){super(original);this.original=original;}
        public java.time.Duration understandingBudget(String role){return switch(role){case "TRANSFER"->transferBudget;case "WEALTH_FILTER"->wealthBudget;default->throw new IllegalArgumentException("UNDERSTANDING_ROLE_REQUIRED");};}
        @Override public java.util.concurrent.CompletionStage<com.openjiuwen.core.foundation.llm.schema.AssistantMessage> invoke(
                java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,com.openjiuwen.core.foundation.llm.ModelInvokeOptions options){
            boolean owned = WorkflowModelObservation.currentFailureClaim() != null;
            if (!owned) {
                recordBoundaryStarted(original);
            }
            var stage = invokeStreaming(messages, options);
            if (!owned) {
                return stage.whenComplete((result, failure) -> {
                    if (failure != null) {
                        recordBoundaryFailed(original, failure);
                    }
                });
            }
            return stage;
        }
        private java.util.concurrent.CompletionStage<com.openjiuwen.core.foundation.llm.schema.AssistantMessage> invokeStreaming(
                java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,com.openjiuwen.core.foundation.llm.ModelInvokeOptions options){
            var target=WorkflowFirstOutput.current();
            if(target==null||target.model!=this)
                return NativeModelMeterObservation.actualProvider(original,meterRecorder())
                        .invoke(messages,options); // No source admission and no prior stream: one original invocation, no witness.
            var properties=new java.util.Properties();properties.setProperty("bank.provider-stream-message.enabled","true");
            var limits=new ProviderStreamMessageModel.Limits(target.remaining(),8192,1_000_000);
            var meter=meterRecorder();
            // A present Agent, including a conflict/foreign placeholder, always stays in strict original mode.
            if(com.bankdemo.jiuwen.result.meter.TrustedExecution.currentAgent()!=null)
                return ProviderStreamMessageModel.configured(original,meter,properties,streamEngine,limits,target::observed).invoke(messages,options);
            java.util.Optional<WorkflowCallAdmission> admission=java.util.Optional.empty();
            if(target.span instanceof io.opentelemetry.sdk.trace.ReadableSpan readable) {
                var role=WorkflowCallAdmission.Role.forOperation(readable.getName());
                if(role.isPresent())admission=WorkflowCallAdmission.admit(original,target.span,role.get(),
                        com.bankdemo.jiuwen.result.meter.TrustedExecution.currentP05Request(),target.live::get);
            }
            var lease=admission.orElse(null);
            var stage=ProviderStreamMessageModel.configuredWorkflow(original,meter,properties,streamEngine,limits,lease,target::observed)
                    .invoke(messages,options);
            // Register cleanup on the original future; do not return a dependent future that swallows physical cancellation.
            if(lease!=null)stage.whenComplete((result,error)->lease.close());
            return stage;
        }
        @Override public java.util.Iterator<com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk> stream(
                java.util.List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages,com.openjiuwen.core.foundation.llm.ModelInvokeOptions options){
            var target=WorkflowFirstOutput.current();
            return NativeModelMeterObservation.actualProvider(original,meterRecorder(),
                    value->{if(target!=null)target.observed(value);}).stream(messages,options);
        }
    }

    private static final class LlmLifecycleMeter implements NativeExecutionMeter {
        private final NativeExecutionMeter delegate;
        private final Supplier<WorkflowLifecycleMeters> lifecycleMeters;

        private LlmLifecycleMeter(NativeExecutionMeter delegate, Supplier<WorkflowLifecycleMeters> lifecycleMeters) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.lifecycleMeters = Objects.requireNonNull(lifecycleMeters, "lifecycleMeters");
        }

        @Override
        public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call) {
            WorkflowLifecycleMeters meters = resolveMeters();
            String modelName = call == null ? null : call.model();
            boolean streamingCall = call != null && call.stream();
            LlmMeasurement inner = delegate.beginLlm(call);
            AtomicBoolean firstOutputSeen = new AtomicBoolean();
            AtomicBoolean finished = new AtomicBoolean();
            AtomicReference<String> exchangeFailureReason = new AtomicReference<>();
            Runnable markContextLimit = WorkflowModelObservation.beginInference();
            return new LlmMeasurement() {
                @Override
                public void startedAt(long monotonicNanos) {
                    inner.startedAt(monotonicNanos);
                }

                @Override
                public void providerStartedAt(long monotonicNanos, long epochNanos) {
                    inner.providerStartedAt(monotonicNanos, epochNanos);
                }

                @Override
                public void providerUsage(TrustedExecution.TrustedProviderUsage usage) {
                    inner.providerUsage(usage);
                }

                @Override
                public void providerExchange(TrustedExecution.ProviderExchangeObservation observation) {
                    if (observation != null
                            && !"OK".equals(observation.outcome())
                            && !"COMPLETED".equals(observation.outcome())
                            && observation.reason() != null
                            && !observation.reason().isBlank()) {
                        exchangeFailureReason.set(observation.reason());
                    }
                    inner.providerExchange(observation);
                }

                @Override
                public void firstOutput(long monotonicNanos) {
                    firstOutputSeen.set(true);
                    inner.firstOutput(monotonicNanos);
                }

                @Override
                public void finish(TrustedExecution.TrustedLlmCompletion completion) {
                    try {
                        inner.finish(completion);
                    } finally {
                        if (finished.compareAndSet(false, true)) {
                            String outcome = completion == null ? null : completion.outcome();
                            boolean emptyStream = streamingCall && "COMPLETED".equals(outcome) && !firstOutputSeen.get();
                            if (emptyStream) {
                                meters.recordLlmCallFailed(modelName, "empty_response");
                            }
                        }
                    }
                }
            };
        }

        @Override
        public AgentMeasurement beginAgent(TrustedExecution.TrustedAgentCall call) {
            return delegate.beginAgent(call);
        }

        @Override
        public void toolExecuted(TrustedExecution.TrustedToolExecution execution) {
            delegate.toolExecuted(execution);
        }

        @Override
        public boolean exporting() {
            return delegate.exporting();
        }

        @Override
        public boolean recordingEnabled() {
            return delegate.recordingEnabled();
        }

        private WorkflowLifecycleMeters resolveMeters() {
            WorkflowLifecycleMeters meters = lifecycleMeters.get();
            return meters == null ? WorkflowLifecycleMeters.NOOP : meters;
        }
    }

    CompletableResultCode forceFlush() {
        return agentMetrics==null?owner.forceFlush():CompletableResultCode.ofAll(java.util.List.of(owner.forceFlush(),agentMetrics.forceFlush()));
    }
    WorkflowAgentMetrics agentMetrics(){return agentMetrics;}
    WorkflowSessionObservationSource sessionSource(){return sessionSource;}
    java.util.List<com.bankdemo.jiuwen.result.meter.TrustedExecution.ModelObservation> modelObservations(){return owner.observations();}

    boolean exporting() {
        return owner.recorder().exporting();
    }

    @Override
    @PreDestroy
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try{if(streamEngine!=null)streamEngine.close();}finally{try{owner.close();}finally{if(agentMetrics!=null)agentMetrics.close();}}
        }
    }
}
