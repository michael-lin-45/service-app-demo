/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.result.meter;

import java.util.List;
import java.util.Objects;

/** Trusted execution coordinates handed to {@link NativeExecutionMeter}. */
public final class TrustedExecution {
    private TrustedExecution() { }

    /**
     * @param invocationId  kernel tool invocation identity, absent before the first tool; never fabricated
     * @param model         model identifier from the frozen execution, may be {@code null}
     * @param provider      provider identifier from the frozen execution, may be {@code null}
     * @param stream        whether this was a streaming execution
     */
    public record TrustedLlmCall(String invocationId, String provider, String model, boolean stream,
                                 String modelExecutionId, AgentExecutionIdentity agent,
                                 P05RequestContext p05Request) {
        public TrustedLlmCall(String invocationId, String provider, String model, boolean stream) {
            this(invocationId, provider, model, stream, null, null, null);
        }
        public TrustedLlmCall(String invocationId, String provider, String model, boolean stream,
                              String modelExecutionId, AgentExecutionIdentity agent) {
            this(invocationId, provider, model, stream, modelExecutionId, agent, null);
        }
    }
    /** Request parent keys captured only from the synchronous server request scope. */
    public record P05RequestContext(String sessionId, String turnId, String requestId, String traceId) { }
    private static final class P05Frame {
        final P05RequestContext context;
        final P05Frame previous;
        boolean closed;
        P05Frame(P05RequestContext context, P05Frame previous) { this.context = context; this.previous = previous; }
    }
    private static final ThreadLocal<P05Frame> P05_REQUEST = new ThreadLocal<>();
    public static P05RequestContext currentP05Request() {
        P05Frame frame = P05_REQUEST.get();
        return frame == null ? null : frame.context;
    }
    public static AutoCloseable bindP05Request(P05RequestContext context) {
        Objects.requireNonNull(context, "context");
        P05Frame frame = new P05Frame(context, P05_REQUEST.get());
        P05_REQUEST.set(frame);
        Thread owner = Thread.currentThread();
        return () -> {
            if (Thread.currentThread() != owner || frame.closed) return;
            frame.closed = true;
            P05Frame top = P05_REQUEST.get();
            while (top != null && top.closed) top = top.previous;
            if (top == null) P05_REQUEST.remove(); else P05_REQUEST.set(top);
        };
    }
    public record AgentExecutionIdentity(String agentId, String executionId, String sessionId, String inputTurnId) { }
    public record TrustedAgentCall(AgentExecutionIdentity identity,long startedAtNanos) { }
    public record TrustedAgentCompletion(String result,long endedAtNanos) { }
    /** Scoped only across the actual synchronous Agent invocation; no async propagation assumed. */
    private static final class AgentFrame {
        final AgentExecutionIdentity identity; final AgentFrame previous; boolean closed;
        AgentFrame(AgentExecutionIdentity identity,AgentFrame previous){this.identity=identity;this.previous=previous;}
    }
    private static final ThreadLocal<AgentFrame> AGENT = new ThreadLocal<>();
    public static AgentExecutionIdentity currentAgent() { return AGENT.get()==null?null:AGENT.get().identity; }
    public static AutoCloseable bindAgent(AgentExecutionIdentity identity) {
        Objects.requireNonNull(identity);AgentFrame frame=new AgentFrame(identity,AGENT.get());AGENT.set(frame);
        Thread owner=Thread.currentThread();
        return () -> {
            if(Thread.currentThread()!=owner || frame.closed)return;
            frame.closed=true;AgentFrame top=AGENT.get();
            while(top!=null && top.closed)top=top.previous;
            if(top==null)AGENT.remove();else AGENT.set(top);
        };
    }
    public record TrustedProviderUsage(String sourceVersion, String responseId,
                                       String inputState, Long inputTokens, String outputState, Long outputTokens) { }
    public record ProviderExchangeObservation(String attemptId, String model, String outcome, String reason,
            Long startedAtEpochMillis, Long startedAtMonotonicNanos,
            Long endedAtEpochMillis, Long endedAtMonotonicNanos) { }
    public record ModelObservation(TrustedLlmCall call, Long startedAtNanos, Long firstOutputNanos,
                                   TrustedProviderUsage usage, String outcome, long durationNanos,
                                   String inputMetricState, String outputMetricState,
                                   List<ProviderExchangeObservation> providerExchanges) {
        public ModelObservation {
            providerExchanges = providerExchanges == null ? List.of() : List.copyOf(providerExchanges);
        }
        public ModelObservation(TrustedLlmCall call, Long startedAtNanos, Long firstOutputNanos,
                                TrustedProviderUsage usage, String outcome, long durationNanos,
                                String inputMetricState, String outputMetricState) {
            this(call, startedAtNanos, firstOutputNanos, usage, outcome, durationNanos,
                    inputMetricState, outputMetricState, List.of());
        }
    }


    /**
     * @param outcome completion outcome: {@code COMPLETED} or {@code FAILED}
     * @param nanos   monotonic duration of the execution
     */
    public record TrustedLlmCompletion(String outcome, long nanos) { }

    /**
     * @param invocationId    kernel invocation identity
     * @param executionOrdinal kernel-allocated execution ordinal of this attempt
     * @param toolName        real registered tool name
     * @param outcome         {@code COMPLETED} or {@code FAILED}; cancelled-before-execution never reaches here
     */
    public record TrustedToolExecution(String invocationId, int executionOrdinal, String toolName, String outcome) {
        public TrustedToolExecution {
            Objects.requireNonNull(invocationId, "invocationId");
            Objects.requireNonNull(toolName, "toolName");
        }
    }

    /** Controlled outcome constants. */
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    /** Allowed model dimensions per the current catalog: provider/model only. */
    public static List<String> allowedDimensions() {
        return List.of("provider", "model");
    }
}
