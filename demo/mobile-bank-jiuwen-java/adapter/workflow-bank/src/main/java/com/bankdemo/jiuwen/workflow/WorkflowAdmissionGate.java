package com.bankdemo.jiuwen.workflow;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Coordinates input admission with an orderly worker stop. Export and settlement receipts are separate. */
final class WorkflowAdmissionGate {
    enum Admission { ACCEPTED, QUIESCING, AT_CAPACITY }
    enum State { OPEN, DRAINING, QUIESCED, TIMED_OUT, FORCED }

    record Input(String requestId, String sha256) {
        Input {
            if (requestId == null || requestId.isBlank() || sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("DRAIN_INPUT_IDENTITY_REQUIRED");
            }
        }
    }

    record Snapshot(State state, Instant sealedAt, long accepted, long completed, long settled, Input lastAccepted) { }

    private final ThreadPoolExecutor workers;
    private final Clock clock;
    private State state = State.OPEN;
    private Instant sealedAt;
    private long accepted;
    private long completed;
    private long settled;
    private Input lastAccepted;

    WorkflowAdmissionGate(ThreadPoolExecutor workers, Clock clock) {
        this.workers = workers;
        this.clock = clock;
    }

    synchronized Admission submit(Input identity, Runnable task, BooleanSupplier durable) {
        if (state != State.OPEN) {
            return Admission.QUIESCING;
        }
        if (identity == null || task == null || durable == null) {
            throw new IllegalArgumentException("DRAIN_WORK_IDENTITY_REQUIRED");
        }
        try {
            workers.execute(() -> {
                try {
                    task.run();
                } finally {
                    finished(durable.getAsBoolean());
                }
            });
        } catch (RejectedExecutionException unavailable) {
            return Admission.AT_CAPACITY;
        }
        accepted++;
        lastAccepted = identity;
        return Admission.ACCEPTED;
    }

    private synchronized void finished(boolean durable) {
        completed++;
        if (durable) settled++;
    }

    synchronized Snapshot stopInput() {
        if (state == State.OPEN) {
            sealedAt = clock.instant();
            state = State.DRAINING;
            workers.shutdown();
        }
        return snapshot();
    }

    Snapshot await(Duration timeout) throws InterruptedException {
        synchronized (this) {
            if (state != State.DRAINING) {
                return snapshot();
            }
        }
        boolean terminated = workers.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
        synchronized (this) {
            if (state == State.DRAINING) {
                state = terminated && accepted == completed ? State.QUIESCED : State.TIMED_OUT;
            }
            return snapshot();
        }
    }

    synchronized Snapshot forceStop() {
        if (state != State.QUIESCED) {
            if (sealedAt == null) {
                sealedAt = clock.instant();
            }
            state = State.FORCED;
            workers.shutdownNow();
        }
        return snapshot();
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(state, sealedAt, accepted, completed, settled, lastAccepted);
    }
}
