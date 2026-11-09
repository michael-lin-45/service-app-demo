package com.mobileagent.app.execution;

import com.mobileagent.app.i18n.TurnContext;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

/** Total execution budget: mark the reason, cancel upstream, then publish a controlled error. */
public final class TurnDeadline {
    private TurnDeadline() {}
    public static <T> Flux<T> apply(Flux<T> source, TurnContext.Frozen turn, Duration budget) {
        return Flux.defer(() -> {
            AtomicReference<CancellationException> expired = new AtomicReference<>();
            var deadline = Mono.delay(budget).map(tick -> {
                expired.set(TurnAbortException.abort(turn, CancellationToken.Reason.TIMEOUT));
                return tick;
            });
            // In Reactor 3.7.9, other.onNext cancels main; other.onError alone does not.
            return source.takeUntilOther(deadline).concatWith(Flux.defer(() ->
                    expired.get() == null ? Flux.empty() : Flux.error(expired.get())));
        });
    }
}
