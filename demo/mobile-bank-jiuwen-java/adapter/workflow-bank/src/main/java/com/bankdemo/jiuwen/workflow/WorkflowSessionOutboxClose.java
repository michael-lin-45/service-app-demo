package com.bankdemo.jiuwen.workflow;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionEventOutbox;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Only observes a uniquely tracked current terminal; existing worker owns all delivery. */
final class WorkflowSessionOutboxClose {
    record Result(String status, String reason, SessionEventOutbox.TerminalTarget target,
                  SessionEventOutbox.TerminalObservation observation) { }
    static Result close(SessionEventOutbox outbox, SessionEventOutbox.TerminalTarget target, Duration timeout) {
        if (timeout == null || timeout.isNegative()) throw new IllegalArgumentException("Invalid observation deadline");
        if (outbox == null) return new Result("NOT_PROVEN", "OUTBOX_ABSENT", target, null);
        long deadline = System.nanoTime() + timeout.toNanos();
        SessionEventOutbox.TerminalObservation observation = null;
        try {
            if (target == null) return new Result("NOT_PROVEN", "UNIQUE_CURRENT_TARGET_UNVERIFIED", null, null);
            while (deadline - System.nanoTime() > 0) {
                observation = outbox.observeTerminalBefore(target, deadline);
                if (!observation.withinDeadline() || deadline - System.nanoTime() <= 0)
                    return new Result("NOT_PROVEN", observation.reason() == null ? "DEADLINE_EXCEEDED" : observation.reason(), target, observation);
                if ("SENT".equals(observation.state())) return new Result("PERSISTED_SENT", null, target, observation);
                if ("DEAD".equals(observation.state())) return new Result("REJECTED", "PERSISTED_DEAD", target, observation);
                if (!"PENDING".equals(observation.state()) && !"IN_FLIGHT".equals(observation.state()))
                    return new Result("NOT_PROVEN", observation.reason(), target, observation);
                long remaining = deadline - System.nanoTime();
                if (remaining > 0) TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(20)));
            }
            return new Result("NOT_PROVEN", "DEADLINE_EXCEEDED", target, observation);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return new Result("NOT_PROVEN", "OBSERVATION_INTERRUPTED", target, observation);
        } finally {
            // Legacy close remains outside the observation deadline; driver owns hard process cutoff.
            outbox.close();
        }
    }
}
