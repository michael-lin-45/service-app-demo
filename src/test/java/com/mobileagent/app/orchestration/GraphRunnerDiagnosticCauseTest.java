package com.mobileagent.app.orchestration;

import com.mobileagent.app.execution.CancellationToken;
import com.mobileagent.app.execution.TurnAbortException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/** The diagnostic walk must finish on cause cycles and must not convert failures into success. */
class GraphRunnerDiagnosticCauseTest {
    @Test
    void selfCauseFinishesOnTheSameObject() {
        var self = new Loop();
        self.next = self;
        assertThat(assertTimeout(Duration.ofSeconds(1), () -> GraphRunner.diagnosticCause(self))).isSameAs(self);
    }

    @Test
    void mutualCauseCycleFinishesOnACycleMember() {
        var first = new Loop();
        var second = new Loop();
        first.next = second;
        second.next = first;
        Throwable found = assertTimeout(Duration.ofSeconds(1), () -> GraphRunner.diagnosticCause(first));
        assertThat(found).isIn(first, second);
    }

    @Test
    void nestedCauseStopsAtTheRoot() {
        var root = new IllegalStateException("root");
        var mid = new IllegalStateException("mid", root);
        var top = new IllegalStateException("top", mid);
        assertThat(GraphRunner.diagnosticCause(top)).isSameAs(root);
    }

    @Test
    void cyclicCancellationStillAbortsAndOrdinaryFailureStaysFailure() {
        var abort = TurnAbortException.abort(null, CancellationToken.Reason.TIMEOUT);
        var wrapper = new Loop();
        wrapper.next = abort;
        abort.initCause(wrapper);
        assertThatThrownBy(() -> assertTimeout(Duration.ofSeconds(1), () -> {
            GraphRunner.recordNodeFailure(wrapper);
            return null;
        })).isSameAs(abort);

        var root = new IllegalStateException("root");
        var top = new IllegalStateException("top", root);
        assertThatThrownBy(() -> GraphRunner.recordNodeFailure(top)).isSameAs(top);
    }

    private static final class Loop extends Exception {
        private Throwable next;
        @Override public Throwable getCause() { return next; }
    }
}
