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

    private static org.springframework.http.ResponseEntity<NativeTurnRoster.Snapshot> read(
            NativeTurnRoster owner, Instant from, Instant to) {
        return owner.read("Bearer " + TOKEN, "system", "producer", from, to);
    }
}
