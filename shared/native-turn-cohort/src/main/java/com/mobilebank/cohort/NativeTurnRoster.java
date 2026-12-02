package com.mobilebank.cohort;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** A process-local, point-in-time roster owned by the APP admission and terminal boundaries. */
@RestController
public final class NativeTurnRoster {
    private static final int RETAINED = 16_384;
    private static final int MAX_RESPONSE_RUNS = 4_096;
    private static final String AUTH_PREFIX = "Bearer ";
    public static final Ticket DISABLED = outcome -> { };

    private final byte[] authorization;
    private final String system;
    private final String producer;
    private final Clock clock;
    private final String sessionSalt = UUID.randomUUID().toString();
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private Instant floor;

    public NativeTurnRoster(String system, String producer, String token) {
        this(system, producer, token, Clock.systemUTC());
    }

    NativeTurnRoster(String system, String producer, String token, Clock clock) {
        this.system = system;
        this.producer = producer;
        this.clock = clock;
        floor = clock.instant();
        authorization = token.length() >= 32 ? bytes(AUTH_PREFIX + token) : null;
    }

    public enum Outcome { SUCCESS, FAILURE, CANCELLED }

    public interface Ticket {
        void finish(Outcome outcome);
    }

    /** Invoke once at the same owner boundary that increments AGT-001. */
    public synchronized Ticket admitted(String sessionId) {
        if (authorization == null) return DISABLED;
        Instant now = clock.instant();
        if (entries.size() == RETAINED) {
            Instant removed = entries.removeFirst().admission.at();
            if (removed.isAfter(floor)) floor = removed;
        }
        // A rollback in wall time makes the ordering of this interval unprovable.
        if (now.isBefore(floor) || (!entries.isEmpty() && now.isBefore(entries.peekLast().admission.at()))) {
            if (!entries.isEmpty() && entries.peekLast().admission.at().isAfter(floor)) {
                floor = entries.peekLast().admission.at();
            }
            entries.clear();
        }
        // Only an opaque surrogate for the session leaves the bank process.
        String opaqueSession = UUID.nameUUIDFromBytes(bytes(sessionSalt + sessionId)).toString();
        var run = new Run(system, producer, opaqueSession, UUID.randomUUID().toString());
        var entry = new Entry(new Admission(run, now));
        entries.addLast(entry);
        return entry;
    }

    @GetMapping("/internal/v1/native-turn-roster")
    public synchronized ResponseEntity<Snapshot> read(
            @RequestHeader(value = "Authorization", required = false) String credential,
            @RequestParam String system, @RequestParam String producer,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        if (authorization == null || credential == null || !MessageDigest.isEqual(authorization, bytes(credential))
                || !this.system.equals(system) || !this.producer.equals(producer)) {
            return ResponseEntity.notFound().build();
        }
        Instant now = clock.instant();
        if (!from.isBefore(to) || from.isBefore(floor) || !to.isBefore(now)) {
            return ResponseEntity.noContent().build();
        }
        List<Admission> admissions = new ArrayList<>();
        List<Terminal> terminals = new ArrayList<>();
        for (Entry entry : entries) {
            Admission admission = entry.admission;
            if (!admission.at().isAfter(from) || admission.at().isAfter(to)) continue;
            if (admissions.size() == MAX_RESPONSE_RUNS) {
                return ResponseEntity.noContent().build();
            }
            admissions.add(admission);
            if (entry.terminal != null) terminals.add(entry.terminal);
        }
        return ResponseEntity.ok(new Snapshot(system, producer, from, to, now, admissions.size(), admissions, terminals));
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private final class Entry implements Ticket {
        private final Admission admission;
        private Terminal terminal;

        private Entry(Admission admission) { this.admission = admission; }

        @Override public void finish(Outcome outcome) {
            synchronized (NativeTurnRoster.this) {
                if (terminal == null) terminal = new Terminal(admission.run(), clock.instant(), outcome);
            }
        }
    }

    public record Run(String system, String producer, String sessionId, String acceptedRunId) { }
    public record Admission(Run run, Instant at) { }
    public record Terminal(Run run, Instant at, Outcome outcome) { }
    public record Snapshot(String system, String producer, Instant from, Instant to, Instant asOf,
                           int admittedCount, List<Admission> admissions, List<Terminal> terminals) { }
}
