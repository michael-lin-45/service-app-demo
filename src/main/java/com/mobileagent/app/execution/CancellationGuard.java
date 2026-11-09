package com.mobileagent.app.execution;

import com.mobileagent.app.i18n.TurnContext;
import org.springframework.retry.backoff.BackOffInterruptedException;
import java.nio.channels.ClosedByInterruptException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Cancellation is control flow, not a reason to start a fallback model/workflow. */
public final class CancellationGuard {
    private CancellationGuard() {}

    public static void check() { check(TurnContext.boundExecution()); }

    public static void check(TurnContext.Frozen frozen) {
        if (frozen != null && frozen.cancellation().reason() != null
                && frozen.cancellation().reason() != CancellationToken.Reason.USER_CANCELLED) {
            throw TurnAbortException.abort(frozen, frozen.cancellation().reason());
        }
        if (Thread.currentThread().isInterrupted() || frozen != null && frozen.cancellation().isCancelled()) {
            throw new CancellationException("Turn execution cancelled");
        }
    }

    public static void rethrowIfCancelled(Throwable failure) {
        var abort = TurnAbortException.find(failure);
        if (abort != null) throw abort;
        var bound = TurnContext.boundExecution();
        if (bound != null && bound.cancellation().reason() != null
                && bound.cancellation().reason() != CancellationToken.Reason.USER_CANCELLED) {
            throw TurnAbortException.abort(bound, bound.cancellation().reason());
        }
        boolean interrupted = false;
        boolean cancelled = false;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            interrupted |= cause instanceof InterruptedException || cause instanceof BackOffInterruptedException
                    || cause instanceof ClosedByInterruptException;
            cancelled |= cause instanceof CancellationException;
        }
        // Do not classify InterruptedIOException/SocketTimeoutException as cancellation.
        if (interrupted) Thread.currentThread().interrupt();
        var frozen = TurnContext.boundExecution();
        if (cancelled || interrupted || Thread.currentThread().isInterrupted()
                || frozen != null && frozen.cancellation().isCancelled()) {
            if (failure instanceof CancellationException cancellation) throw cancellation;
            var cancellation = new CancellationException("Turn execution cancelled");
            cancellation.initCause(failure);
            throw cancellation;
        }
    }
}
