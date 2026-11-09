package com.mobileagent.app.execution;

import com.mobileagent.app.i18n.TurnContext;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class L2TimeoutTest {
    @AfterEach void clear() { TurnContext.bindCurrent(null);Thread.interrupted(); }
    @Test void actualBridgeTimeoutMustAbortAgentInsteadOfModelRetryOrCancelGraphResume() throws Exception {
        var fixture=new L2TimeoutFixture(false);var turn=new TurnContext.Frozen("timeout-body","en-US",null);
        assertThatThrownBy(() -> fixture.invoke(turn)).satisfies(failure -> assertThat(fixture.models).hasValue(1));
        assertThat(fixture.models).hasValue(1);assertThat(fixture.bodies).hasValue(0);
        assertThat(fixture.subscriptions).hasValue(1);assertThat(fixture.disposals).hasValue(1);
        assertThat(fixture.markedBeforeDispose).isTrue();
        assertThat(turn.cancellation().reason()).isEqualTo(CancellationToken.Reason.TIMEOUT);
        assertThat(fixture.bridged).noneMatch(c -> c.isTerminal());
        verify(fixture.engine,never()).cancelGraph(any(),anyString(),anyString(),anyString());
    }
    @Test void healthyToolAndFollowingNodeStillComplete() throws Exception {
        var fixture=new L2TimeoutFixture(true);var turn=new TurnContext.Frozen("healthy-timeout-control","zh-CN",null);fixture.invoke(turn);
        assertThat(fixture.models).hasValue(2);assertThat(fixture.bodies).hasValue(1);
        assertThat(fixture.subscriptions).hasValue(1);assertThat(fixture.disposals).hasValue(0);
        Thread.sleep(1150); // The cancelled deadline must not abort an already completed healthy turn.
        assertThat(turn.cancellation().isCancelled()).isFalse();
    }
    @Test @Timeout(5) void deltasDoNotResetTheTotalDeadline() throws Exception {
        var fixture=new L2TimeoutFixture(L2TimeoutFixture.SourceMode.TICKING);
        var turn=new TurnContext.Frozen("ticking-timeout","en-US",null);
        assertThatThrownBy(() -> fixture.invoke(turn));
        assertThat(turn.cancellation().reason()).isEqualTo(CancellationToken.Reason.TIMEOUT);
        assertThat(fixture.markedBeforeDispose).isTrue();assertThat(fixture.disposals).hasValue(1);
        assertThat(fixture.models).hasValue(1);assertThat(fixture.bodies).hasValue(0);
        assertThat(fixture.bridged).isNotEmpty().noneMatch(c -> c.isTerminal());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=L2TimeoutFixture.SourceMode.class,names={"ERROR_SIGNAL","ERROR_CHUNK"})
    void upstreamFailuresCannotResumeTheAgentOrBecomeSuccess(L2TimeoutFixture.SourceMode mode) throws Exception {
        var fixture=new L2TimeoutFixture(mode);var turn=new TurnContext.Frozen("failed-"+mode,"en-US",null);
        var failure=catchThrowable(() -> fixture.invoke(turn));
        assertThat(failure).isNotNull();assertThat(TurnAbortException.find(failure)).isNotNull();
        assertThat(turn.cancellation().reason()).isEqualTo(CancellationToken.Reason.FAILURE);
        assertThat(fixture.models).hasValue(1);assertThat(fixture.bodies).hasValue(0);
        assertThat(fixture.bridged).noneMatch(c -> c.isTerminal());
        verify(fixture.engine,never()).cancelGraph(any(),anyString(),anyString(),anyString());
    }
    @Test void firstReasonCannotBeChangedByLaterCleanupOrTimeout() {
        var timeout=new TurnContext.Frozen("timeout-first","en-US",null);
        TurnAbortException.abort(timeout,CancellationToken.Reason.TIMEOUT);timeout.cancellation().cancel();
        assertThat(timeout.cancellation().reason()).isEqualTo(CancellationToken.Reason.TIMEOUT);
        var user=new TurnContext.Frozen("cancel-first","zh-CN",null);user.cancellation().cancel();
        assertThat(TurnAbortException.abort(user,CancellationToken.Reason.TIMEOUT)).isNotInstanceOf(TurnAbortException.class);
        assertThat(user.cancellation().reason()).isEqualTo(CancellationToken.Reason.USER_CANCELLED);
    }
    @Test void jsonErrorIdentityRoundTripsAndSuccessShapeIsUnchanged() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var chunk=com.mobileagent.app.data.StreamChunk.error("safe error").withOutcome("error","TIMEOUT");
        assertThat(mapper.readTree(mapper.writeValueAsString(chunk.toWorkflowOutput())).get("errorCode").asText()).isEqualTo("TIMEOUT");
        assertThat(com.mobileagent.app.data.StreamChunk.fromWorkflowOutput(chunk.toWorkflowOutput()).getOutcomeReason()).isEqualTo("TIMEOUT");
        var success=com.mobileagent.app.data.WorkflowOutput.completed("CHAT","controlled");
        assertThat(mapper.readTree(mapper.writeValueAsString(success)).has("errorCode")).isFalse();
    }

}
