package com.mobileagent.app.execution;

import com.mobileagent.app.i18n.TurnContext;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Runtime control flow across nested SDK boundaries; public errors use the controlled reason. */
public final class TurnAbortException extends CancellationException {
    private final CancellationToken.Reason reason;
    private TurnAbortException(CancellationToken.Reason reason) {
        super("Turn execution aborted: " + reason.name());
        this.reason = reason;
    }
    public CancellationToken.Reason reason() { return reason; }
    public static CancellationException abort(TurnContext.Frozen turn, CancellationToken.Reason requested) {
        if (turn != null) {
            turn.cancellation().abort(requested);
            requested = turn.cancellation().reason();
        }
        if (requested == CancellationToken.Reason.USER_CANCELLED) return new CancellationException("Turn execution cancelled");
        return new TurnAbortException(requested);
    }
    public static TurnAbortException find(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause=failure;cause!=null && seen.add(cause);cause=cause.getCause()) {
            if (cause instanceof TurnAbortException abort) return abort;
        }
        return null;
    }
}
