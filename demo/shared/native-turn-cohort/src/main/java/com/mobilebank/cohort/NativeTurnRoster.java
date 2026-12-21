package com.mobilebank.cohort;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final ConcurrentHashMap<String, Entry> IN_FLIGHT = new ConcurrentHashMap<>();
    public static final Ticket DISABLED = outcome -> { };

    private final byte[] authorization;
    private final String system;
    private final String producer;
    private final Clock clock;
    private final String sessionSalt = UUID.randomUUID().toString();
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private Instant floor;
    /** Optional settlement sink (Settled-Turn Push); registered once by the owning application. */
    private java.util.function.Consumer<Settled> settlementListener;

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

    /**
     * Registers the settlement sink. Called once per owning process; a later call replaces the
     * previous sink so a restart or test can rebind without accumulating listeners.
     */
    public synchronized void onSettled(java.util.function.Consumer<Settled> listener) {
        this.settlementListener = listener;
    }

    public enum Outcome { SUCCESS, FAILURE, CANCELLED }
    public enum Inference { NOT_ENTERED, ENTERED, CONTEXT_LIMIT_FAILURE }

    public interface Ticket {
        void finish(Outcome outcome);

        /**
         * The closed facts of this turn, or {@code null} before {@link #finish} runs.
         *
         * <p>Settled-Turn Push reads exactly these values: the admission instant on the server
         * clock (a turn that crosses a bucket boundary still lands in the bucket it was admitted
         * in), the technical outcome and the post-retry inference state.</p>
         */
        default Settled settlement() { return null; }
    }

    /**
     * One closed turn as the owner observed it.
     *
     * <p>{@code run} keeps the opaque surrogate used by the reverse-read roster; {@code sourceSessionId}
     * is the real in-process session id, needed only by the outbound settled-turn push so a closed
     * turn correlates with the same session's business events. It never enters a roster snapshot.</p>
     */
    public record Settled(Run run, String sourceSessionId, Instant admittedAt, Instant settledAt,
                          Outcome outcome, Inference inference) { }

    /** Invoke once at the same owner boundary that increments AGT-001. */
    public synchronized Ticket admitted(String sessionId) {
        return admitted(sessionId, null);
    }

    public synchronized Ticket admitted(String sessionId, String executionId) {
        // Admission is NOT gated on the reverse-read token: since Settled-Turn Push (WP-6)
        // the roster's product is the outbound closed-turn push, whose authorization lives
        // with the publisher (OBS_INGEST_TOKEN), not with the legacy reverse-read endpoint.
        // A blank/short token only disables GET /internal/v1/native-turn-roster below.
        Instant now = clock.instant();
        if (entries.size() == RETAINED) {
            Entry evicted = entries.removeFirst();
            evicted.removeLookup();
            Instant removed = evicted.admission.at();
            if (removed.isAfter(floor)) floor = removed;
        }
        // A rollback in wall time makes the ordering of this interval unprovable.
        if (now.isBefore(floor) || (!entries.isEmpty() && now.isBefore(entries.peekLast().admission.at()))) {
            if (!entries.isEmpty() && entries.peekLast().admission.at().isAfter(floor)) {
                floor = entries.peekLast().admission.at();
            }
            entries.forEach(Entry::removeLookup);
            entries.clear();
        }
        // Only an opaque surrogate for the session leaves the bank process.
        String opaqueSession = UUID.nameUUIDFromBytes(bytes(sessionSalt + sessionId)).toString();
        var run = new Run(system, producer, opaqueSession, UUID.randomUUID().toString());
        var entry = new Entry(new Admission(run, now), executionId, sessionId);
        if (executionId != null && IN_FLIGHT.putIfAbsent(executionId, entry) != null) {
            // Keep the technical start and terminal, but do not assert inference identity.
            entry.inference = null;
        }
        entries.addLast(entry);
        return entry;
    }

    public static Runnable modelEntered(String executionId) {
        Entry entry = executionId == null ? null : IN_FLIGHT.get(executionId);
        return entry == null ? () -> { } : entry.beginInference();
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
        private final String executionId;
        private final String sourceSessionId;
        private Terminal terminal;
        private Inference inference;
        private long modelSequence;

        private Entry(Admission admission, String executionId, String sourceSessionId) {
            this.admission = admission;
            this.executionId = executionId;
            this.sourceSessionId = sourceSessionId;
            this.inference = executionId == null ? null : Inference.NOT_ENTERED;
        }

        private Runnable beginInference() {
            synchronized (NativeTurnRoster.this) {
                if (terminal != null || inference == null) return () -> { };
                inference = Inference.ENTERED;
                long sequence = ++modelSequence;
                return () -> {
                    synchronized (NativeTurnRoster.this) {
                        if (terminal == null && modelSequence == sequence) inference = Inference.CONTEXT_LIMIT_FAILURE;
                    }
                };
            }
        }

        private void removeLookup() {
            if (executionId != null) IN_FLIGHT.remove(executionId, this);
        }

        @Override public void finish(Outcome outcome) {
            Settled settled;
            synchronized (NativeTurnRoster.this) {
                if (terminal != null) return;
                Inference observed = inference == Inference.CONTEXT_LIMIT_FAILURE && outcome != Outcome.FAILURE
                        ? Inference.ENTERED : inference;
                Instant settledAt = clock.instant();
                terminal = new Terminal(admission.run(), settledAt, outcome, observed);
                settled = new Settled(admission.run(), sourceSessionId, admission.at(), settledAt,
                        outcome, observed);
                removeLookup();
            }
            java.util.function.Consumer<Settled> listener = settlementListener;
            if (listener != null) {
                try {
                    listener.accept(settled);
                } catch (RuntimeException ignored) {
                    // Telemetry must never replace the business outcome.
                }
            }
        }

        @Override public Settled settlement() {
            synchronized (NativeTurnRoster.this) {
                if (terminal == null) return null;
                return new Settled(admission.run(), sourceSessionId, admission.at(), terminal.at(),
                        terminal.outcome(), terminal.inference());
            }
        }
    }

    public record Run(String system, String producer, String sessionId, String acceptedRunId) { }
    public record Admission(Run run, Instant at) { }
    public record Terminal(Run run, Instant at, Outcome outcome, Inference inference) { }
    public record Snapshot(String system, String producer, Instant from, Instant to, Instant asOf,
                           int admittedCount, List<Admission> admissions, List<Terminal> terminals) { }
}
