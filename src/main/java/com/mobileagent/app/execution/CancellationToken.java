package com.mobileagent.app.execution;

import java.util.concurrent.atomic.AtomicReference;

/** Per-request runtime halt signal. Never a business cancel command or checkpoint field. */
public final class CancellationToken {
    public enum Reason { USER_CANCELLED, TIMEOUT, FAILURE }
    private final AtomicReference<Reason> reason = new AtomicReference<>();
    public void cancel() { reason.compareAndSet(null, Reason.USER_CANCELLED); }
    public void abort(Reason value) { reason.compareAndSet(null, java.util.Objects.requireNonNull(value)); }
    public boolean isCancelled() { return reason.get() != null; }
    public Reason reason() { return reason.get(); }
}
