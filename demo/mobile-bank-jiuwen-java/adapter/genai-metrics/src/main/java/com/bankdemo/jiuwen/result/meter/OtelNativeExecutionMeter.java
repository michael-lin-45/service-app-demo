/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.result.meter;

import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * OTel-backed native execution meter (79 supplement §3.2).
 *
 * <p>Instruments: {@code bank.jiuwen.llm.execution.duration} (ms histogram,
 * RUN-005 buckets) and {@code bank.jiuwen.tool.execution.count} ({call}
 * counter, governed tool_name only under the approved AGT-020 definition).
 * A sampling rate of zero does not disable this meter; an off SDK is reported
 * through {@link #exporting()} instead of pretending measurements exist.</p>
 *
 * @since 0.1.17
 */
public final class OtelNativeExecutionMeter implements NativeExecutionMeter {

    /** RUN-005 current buckets in milliseconds. */
    public static final double[] RUN_005_BUCKETS_MS = {
            5, 10, 25, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 30000, 60000
    };

    /** Source instrument names; governance mapping happens on the platform side. */
    public static final String LLM_DURATION_NAME = "bank.jiuwen.llm.execution.duration";
    public static final String TOOL_COUNT_NAME = "bank.jiuwen.tool.execution.count";
    public static final String AGENT_DURATION_NAME = "bank.jiuwen.agent.execution.duration";

    private final DoubleHistogram llmDuration;
    private final LongCounter toolCount;
    private final DoubleHistogram agentDuration;
    private final BooleanSupplier exporting;
    private final BooleanSupplier recording;
    private final boolean llmRecording;

    /**
     * @param meter     OTel meter from the deployment
     * @param exporting whether the SDK actually exports right now
     */
    public OtelNativeExecutionMeter(io.opentelemetry.api.metrics.Meter meter, BooleanSupplier exporting) {
        this(meter, exporting, exporting);
    }

    /** Separate configured recording from the most recent actual exporter completion. */
    public OtelNativeExecutionMeter(io.opentelemetry.api.metrics.Meter meter, BooleanSupplier recording,
                                   BooleanSupplier exporting) {
        this(meter, recording, exporting, true);
    }

    /** Native deployment enables tool counts independently of unproven model-call boundaries. */
    public OtelNativeExecutionMeter(io.opentelemetry.api.metrics.Meter meter, BooleanSupplier recording,
                                   BooleanSupplier exporting, boolean llmRecording) {
        Objects.requireNonNull(meter, "meter");
        this.llmRecording = llmRecording;
        this.recording = Objects.requireNonNull(recording, "recording");
        this.exporting = Objects.requireNonNull(exporting, "exporting");
        this.llmDuration = meter.histogramBuilder(LLM_DURATION_NAME)
                .setDescription("Real LLM execution duration from the adapter execution boundary")
                .setUnit("ms")
                .setExplicitBucketBoundariesAdvice(java.util.List.of(
                        boxBuckets(RUN_005_BUCKETS_MS)))
                .build();
        this.toolCount = meter.counterBuilder(TOOL_COUNT_NAME)
                .setDescription("Real tool executions from the adapter execution boundary")
                .setUnit("{call}")
                .build();
        this.agentDuration = meter.histogramBuilder(AGENT_DURATION_NAME).setUnit("ms")
                .setDescription("Actual Agent execution start through unique trusted terminal, including internal waits")
                .setExplicitBucketBoundariesAdvice(java.util.List.of(boxBuckets(RUN_005_BUCKETS_MS))).build();
    }

    @Override public AgentMeasurement beginAgent(TrustedExecution.TrustedAgentCall call) {
        java.util.concurrent.atomic.AtomicBoolean finished=new java.util.concurrent.atomic.AtomicBoolean();
        return completion -> {
            if(!finished.compareAndSet(false,true)||!recordingEnabled()||call==null||call.identity()==null||completion==null)return;
            String agent=call.identity().agentId();
            if(agent==null||!agent.matches("[A-Za-z][A-Za-z0-9_.:-]{0,127}")
                    ||call.identity().executionId()==null||call.identity().executionId().isBlank()
                    ||!java.util.Set.of("completed","error","cancelled").contains(completion.result()))return;
            long nanos;try{nanos=Math.subtractExact(completion.endedAtNanos(),call.startedAtNanos());}catch(ArithmeticException invalid){return;}
            if(nanos<0)return;
            agentDuration.record(nanos/1_000_000.0,Attributes.builder().put("agent_id",agent).put("result",completion.result()).build());
        };
    }

    @Override
    public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call) {
        if (!llmRecording || !recordingEnabled()) return completion -> { };
        return new LlmMeasurement() {
            private boolean finished;

            @Override
            public void finish(TrustedExecution.TrustedLlmCompletion completion) {
                if (finished) {
                    return; // exactly once
                }
                finished = true;
                if (!recordingEnabled() || completion.nanos() < 0) return;
                if (!TrustedExecution.COMPLETED.equals(completion.outcome())
                        && !TrustedExecution.FAILED.equals(completion.outcome())) {
                    return;
                }
                llmDuration.record(completion.nanos() / 1_000_000.0);
            }
        };
    }

    @Override
    public void toolExecuted(TrustedExecution.TrustedToolExecution execution) {
        if (!recordingEnabled() || execution.invocationId().isBlank() || execution.executionOrdinal() < 0
                || !execution.toolName().matches("[A-Za-z][A-Za-z0-9_.:-]{0,63}")) return;
        if (!TrustedExecution.COMPLETED.equals(execution.outcome())
                && !TrustedExecution.FAILED.equals(execution.outcome())) {
            return;
        }
        toolCount.add(1, Attributes.of(AttributeKey.stringKey("tool_name"), execution.toolName()));
    }

    @Override
    public boolean exporting() {
        return recordingEnabled() && safe(exporting);
    }

    @Override
    public boolean recordingEnabled() {
        return safe(recording);
    }

    private static boolean safe(BooleanSupplier state) {
        try { return state.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static Double[] boxBuckets(double[] buckets) {
        Double[] boxed = new Double[buckets.length];
        for (int i = 0; i < buckets.length; i++) {
            boxed[i] = buckets[i];
        }
        return boxed;
    }
}
