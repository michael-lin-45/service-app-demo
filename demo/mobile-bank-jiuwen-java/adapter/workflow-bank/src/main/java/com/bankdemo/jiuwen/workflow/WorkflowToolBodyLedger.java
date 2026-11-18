package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.singleagent.rail.ToolBodyExecutionIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Bounded, content-free body witness. Never decides/retries business delivery. */
final class WorkflowToolBodyLedger {
    enum Phase { ENTER, RETURN, THROW }
    enum IdentityState { BOUND, UNBOUND, WITHHELD_UNSAFE }
    record Event(String bodyOccurrenceId, Phase phase, IdentityState identityState,
                 ToolBodyExecutionIdentity identity, long monotonicNanos, long threadId, String errorCategory,
                 com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity agent) {
        Event(String bodyOccurrenceId,Phase phase,IdentityState state,ToolBodyExecutionIdentity identity,long nanos,long threadId,String category){this(bodyOccurrenceId,phase,state,identity,nanos,threadId,category,null);}
    }
    @FunctionalInterface interface Sink { void append(Event event) throws Exception; }
    private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern UNSAFE = Pattern.compile("(?i)(?:sk|ak)-[A-Za-z0-9]{8,}|(?<!\\d)1[3-9]\\d{9}(?!\\d)|(?<!\\d)\\d{15,19}(?!\\d)");
    private final List<Event> events = new ArrayList<>();
    private final int capacity;
    private final Sink sink;
    private final AtomicLong failedWrites = new AtomicLong();
    private final AtomicLong unboundBodies = new AtomicLong();
    private final AtomicLong pendingBodies = new AtomicLong();

    WorkflowToolBodyLedger() { this(2048, null); }
    WorkflowToolBodyLedger(int capacity, Sink sink) {
        if (capacity < 1) throw new IllegalArgumentException("LEDGER_CAPACITY");
        this.capacity = capacity;
        this.sink = sink;
    }
    synchronized List<Event> snapshot() { return List.copyOf(events); }
    long failedWrites() { return failedWrites.get(); }
    long pendingBodies() { return pendingBodies.get(); }
    String evidenceState() {
        if (failedWrites.get() != 0) return "UNKNOWN_LOST_OBSERVATION";
        if (unboundBodies.get() != 0) return "UNKNOWN_UNBOUND_IDENTITY";
        return pendingBodies.get() == 0 ? "COMPLETE_LOCAL_WITNESS" : "PENDING_BODY_TERMINAL";
    }
    Entry enter(Map<String, Object> kwargs) {
        return enter(kwargs,null);
    }
    Entry enter(Map<String,Object> kwargs,com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity agent) {
        Object candidate = kwargs == null ? null : kwargs.get(ToolBodyExecutionIdentity.KWARG);
        ToolBodyExecutionIdentity identity = candidate instanceof ToolBodyExecutionIdentity id ? id : null;
        IdentityState state = identity == null ? IdentityState.UNBOUND : IdentityState.BOUND;
        if (identity != null && (!safe(identity.invocationId()) || !safeNullable(identity.toolCallId())
                || !safe(identity.toolName()) || identity.executionOrdinal() < 0 || identity.retryIndex() < 0)) {
            identity = null;
            state = IdentityState.WITHHELD_UNSAFE;
        }
        if (state != IdentityState.BOUND) unboundBodies.incrementAndGet();
        pendingBodies.incrementAndGet();
        Entry entry = new Entry(UUID.randomUUID().toString(), identity, state,agent);
        entry.emit(Phase.ENTER, null);
        return entry;
    }
    private static boolean safe(String text) {
        return text != null && OPAQUE.matcher(text).matches() && !UNSAFE.matcher(text).find();
    }
    private static boolean safeNullable(String text) { return text == null || safe(text); }
    private void append(Event event) {
        try {
            synchronized (this) {
                if (events.size() >= capacity) {
                    failedWrites.incrementAndGet();
                    return;
                }
                // Sink may be a private evidence writer. A failed write remains UNKNOWN;
                // it cannot cause a retry, HOLD, result substitution or zero count.
                if (sink != null) sink.append(event);
                events.add(event);
            }
        } catch (Exception observationFailure) {
            failedWrites.incrementAndGet(); // Never persist message, exception text or business content.
        }
    }
    final class Entry implements AutoCloseable {
        private final String bodyOccurrenceId;
        private final ToolBodyExecutionIdentity identity;
        private final IdentityState identityState;
        private final com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity agent;
        private final AtomicBoolean terminal = new AtomicBoolean();
        private Entry(String id, ToolBodyExecutionIdentity identity, IdentityState state,com.bankdemo.jiuwen.result.meter.TrustedExecution.AgentExecutionIdentity agent) {
            this.bodyOccurrenceId = id;
            this.identity = identity;
            this.identityState = state;
            this.agent=agent;
        }
        private void emit(Phase phase, String errorCategory) {
            append(new Event(bodyOccurrenceId, phase, identityState, identity, System.nanoTime(),
                    Thread.currentThread().getId(), errorCategory,agent));
        }
        void threw(Throwable error) { finish(Phase.THROW, error instanceof Error ? "ERROR" : "EXCEPTION"); }
        private void finish(Phase phase, String category) {
            if (terminal.compareAndSet(false, true)) {
                try { emit(phase, category); }
                finally { pendingBodies.decrementAndGet(); }
            }
        }
        @Override public void close() { finish(Phase.RETURN, null); }
    }
}
