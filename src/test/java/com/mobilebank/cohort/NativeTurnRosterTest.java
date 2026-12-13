package com.mobilebank.cohort;

import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeTurnRosterTest {
    private static final Instant BOOT = Instant.parse("2026-12-02T04:00:00Z");
    private static final String TOKEN = "test-key-with-at-least-thirty-two-characters";

    @Test
    void settlementCarriesTheAdmissionInstantAndTheNormalizedInferenceState() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        var owner = new NativeTurnRoster("system", "producer", TOKEN, clock);
        java.util.List<NativeTurnRoster.Settled> settled = new java.util.ArrayList<>();
        owner.onSettled(settled::add);

        when(clock.instant()).thenReturn(BOOT.plusSeconds(70));
        var recovered = owner.admitted("session", "recovered");
        var markLimit = NativeTurnRoster.modelEntered("recovered");
        markLimit.run();
        NativeTurnRoster.modelEntered("recovered");
        when(clock.instant()).thenReturn(BOOT.plusSeconds(84));
        recovered.finish(NativeTurnRoster.Outcome.SUCCESS);

        // 重试恢复：CONTEXT_LIMIT_FAILURE 归一回 ENTERED，闭环事实里不留误报。
        assertThat(recovered.settlement())
                .isEqualTo(new NativeTurnRoster.Settled(settled.get(0).run(), "session",
                        BOOT.plusSeconds(70), BOOT.plusSeconds(84),
                        NativeTurnRoster.Outcome.SUCCESS, NativeTurnRoster.Inference.ENTERED));
        assertThat(settled).hasSize(1);
        assertThat(settled.get(0).admittedAt()).isEqualTo(BOOT.plusSeconds(70));
        assertThat(settled.get(0).inference()).isEqualTo(NativeTurnRoster.Inference.ENTERED);
        assertThat(settled.get(0).run().acceptedRunId()).isNotBlank();
        assertThat(settled.get(0).run().system()).isEqualTo("system");
    }

    @Test
    void aSecondFinishNeverEmitsASecondSettlement() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        var owner = new NativeTurnRoster("system", "producer", TOKEN, clock);
        java.util.List<NativeTurnRoster.Settled> settled = new java.util.ArrayList<>();
        owner.onSettled(settled::add);

        var ticket = owner.admitted("session", "once");
        ticket.finish(NativeTurnRoster.Outcome.CANCELLED);
        ticket.finish(NativeTurnRoster.Outcome.CANCELLED);

        assertThat(settled).hasSize(1);
        assertThat(ticket.settlement().outcome()).isEqualTo(NativeTurnRoster.Outcome.CANCELLED);
        assertThat(ticket.settlement().inference()).isEqualTo(NativeTurnRoster.Inference.NOT_ENTERED);
    }

    @Test
    void anUnfinishedTicketHasNoSettlementYet() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        var owner = new NativeTurnRoster("system", "producer", TOKEN, clock);
        assertThat(owner.admitted("session", "open").settlement()).isNull();
    }

    @Test
    void aRetryClearsItsEarlierContextLimitAndARecoveredTurnIsNotAFailure() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        var owner = new NativeTurnRoster("system", "producer", TOKEN, clock);
        when(clock.instant()).thenReturn(BOOT.plusSeconds(30));
        var retried = owner.admitted("session", "retried-model-turn");
        var rejected = NativeTurnRoster.modelEntered("retried-model-turn");
        rejected.run();
        NativeTurnRoster.modelEntered("retried-model-turn");
        rejected.run();
        retried.finish(NativeTurnRoster.Outcome.FAILURE);

        var recovered = owner.admitted("session", "recovered-model-turn");
        NativeTurnRoster.modelEntered("recovered-model-turn").run();
        recovered.finish(NativeTurnRoster.Outcome.SUCCESS);

        when(clock.instant()).thenReturn(BOOT.plusSeconds(34));
        var observed = read(owner, BOOT, BOOT.plusSeconds(33)).getBody();
        assertThat(observed.terminals()).extracting(NativeTurnRoster.Terminal::inference)
                .containsExactly(NativeTurnRoster.Inference.ENTERED, NativeTurnRoster.Inference.ENTERED);
    }

    @Test
    void servesOnlyTheRegisteredOwnerWithAnExactAdmissionRosterAndFirstTerminal() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        var owner = new NativeTurnRoster("system", "producer", TOKEN, clock);
        when(clock.instant()).thenReturn(BOOT.plusSeconds(299));
        var ticket = owner.admitted("private-session");
        when(clock.instant()).thenReturn(BOOT.plusSeconds(302));
        Instant to = BOOT.plusSeconds(300);

        assertThat(owner.read("Bearer wrong", "system", "producer", BOOT, to).getStatusCode().value()).isEqualTo(404);
        assertThat(owner.read("Bearer " + TOKEN, "system", "other", BOOT, to).getStatusCode().value()).isEqualTo(404);
        assertThat(read(owner, BOOT.minusSeconds(1), to).getStatusCode().value()).isEqualTo(204);

        var pending = read(owner, BOOT, to).getBody();
        assertThat(pending.admittedCount()).isEqualTo(1);
        assertThat(pending.terminals()).isEmpty();
        assertThat(pending.admissions()).singleElement().satisfies(admission ->
                assertThat(admission.run().sessionId()).isNotEqualTo("private-session"));

        ticket.finish(NativeTurnRoster.Outcome.CANCELLED);
        ticket.finish(NativeTurnRoster.Outcome.SUCCESS);
        var settled = read(owner, BOOT, to).getBody();
        assertThat(settled.admissions()).isEqualTo(pending.admissions());
        assertThat(settled.terminals()).singleElement().satisfies(terminal -> {
            assertThat(terminal.run()).isEqualTo(settled.admissions().get(0).run());
            assertThat(terminal.at()).isAfter(to);
            assertThat(terminal.outcome()).isEqualTo(NativeTurnRoster.Outcome.CANCELLED);
        });
    }

    @Test
    void aBlankReadTokenNoLongerBlocksAdmissionOrSettlementPush() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(BOOT);
        // WP-6 之后准入不再依赖反向读 token：闭合推送的鉴权在 publisher 侧（OBS_INGEST_TOKEN）。
        var owner = new NativeTurnRoster("system", "producer", "", clock);
        java.util.List<NativeTurnRoster.Settled> settled = new java.util.ArrayList<>();
        owner.onSettled(settled::add);

        var ticket = owner.admitted("session", "push-without-read-token");
        assertThat(ticket).isNotSameAs(NativeTurnRoster.DISABLED);
        ticket.finish(NativeTurnRoster.Outcome.SUCCESS);

        assertThat(settled).hasSize(1);
        assertThat(settled.get(0).outcome()).isEqualTo(NativeTurnRoster.Outcome.SUCCESS);
        assertThat(settled.get(0).run().system()).isEqualTo("system");
        // 反向读端点不受影响：无有效凭据仍然 404。
        assertThat(owner.read(null, "system", "producer", BOOT, BOOT.plusSeconds(1))
                .getStatusCode().value()).isEqualTo(404);
    }

    private static org.springframework.http.ResponseEntity<NativeTurnRoster.Snapshot> read(
            NativeTurnRoster owner, Instant from, Instant to) {
        return owner.read("Bearer " + TOKEN, "system", "producer", from, to);
    }
}
