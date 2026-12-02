package com.mobileagent.app.observability.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
public class SessionOutboxDispatcher {

    private final OutboxEventRepository repository;
    private final SessionEventTransport transport;
    private final ObjectReader eventReader;
    private final ObjectReader transferReceiptReader;
    private final DispatcherSettings settings;
    private final Clock clock;
    private final String owner;

    public SessionOutboxDispatcher(
            OutboxEventRepository repository,
            SessionEventTransport transport,
            ObjectMapper objectMapper,
            DispatcherSettings settings,
            Clock clock,
            String owner) {
        this.repository = repository;
        this.transport = transport;
        this.eventReader = objectMapper.readerFor(SessionEvent.class);
        this.transferReceiptReader = eventReader.with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.settings = settings;
        this.clock = clock;
        this.owner = owner;
    }

    @Scheduled(fixedDelayString = "${observability.session.poll-interval-ms:2000}")
    public int dispatchOnce() {
        Instant now = clock.instant();
        List<OutboxEvent> claimed = repository.claimBatch(
                owner,
                now,
                now.minus(settings.staleAfter()),
                settings.batchSize());
        for (OutboxEvent outboxEvent : claimed) {
            deliver(outboxEvent, now);
        }
        return claimed.size();
    }

    private void deliver(OutboxEvent outboxEvent, Instant now) {
        int nextAttempt = outboxEvent.attemptCount() + 1;
        try {
            ObjectReader reader = SessionEvent.SPRING_TRANSFER_RECEIPT_SCHEMA_VERSION.equals(outboxEvent.schemaVersion())
                    ? transferReceiptReader : eventReader;
            SessionEvent event = reader.readValue(outboxEvent.payloadJson());
            DeliveryResult result = transport.send(event);
            if (result.successful()) {
                repository.markSent(outboxEvent.id(), owner, now);
                log.debug("Session event delivered: eventId={}, status={}",
                        outboxEvent.eventId(), result.statusCode());
                return;
            }
            if (result.permanentFailure() || nextAttempt >= settings.maxAttempts()) {
                repository.markDead(
                        outboxEvent.id(),
                        owner,
                        nextAttempt,
                        result.resultCode(),
                        "delivery rejected with status " + result.statusCode());
                log.error("Session event moved to DEAD: eventId={}, status={}, attempt={}",
                        outboxEvent.eventId(), result.statusCode(), nextAttempt);
                return;
            }
            repository.reschedule(
                    outboxEvent.id(),
                    owner,
                    nextAttempt,
                    now.plus(backoff(nextAttempt)),
                    result.resultCode(),
                    "transient delivery failure with status " + result.statusCode());
            log.warn("Session event rescheduled: eventId={}, status={}, attempt={}",
                    outboxEvent.eventId(), result.statusCode(), nextAttempt);
        } catch (Exception exception) {
            if (nextAttempt >= settings.maxAttempts()) {
                repository.markDead(
                        outboxEvent.id(),
                        owner,
                        nextAttempt,
                        "TRANSPORT_EXCEPTION",
                        exception.getClass().getSimpleName());
                log.error("Session event moved to DEAD after exception: eventId={}, errorType={}, attempt={}",
                        outboxEvent.eventId(), exception.getClass().getSimpleName(), nextAttempt);
            } else {
                repository.reschedule(
                        outboxEvent.id(),
                        owner,
                        nextAttempt,
                        now.plus(backoff(nextAttempt)),
                        "TRANSPORT_EXCEPTION",
                        exception.getClass().getSimpleName());
                log.warn("Session event rescheduled after exception: eventId={}, errorType={}, attempt={}",
                        outboxEvent.eventId(), exception.getClass().getSimpleName(), nextAttempt);
            }
        }
    }

    private Duration backoff(int attemptCount) {
        int exponent = Math.min(Math.max(0, attemptCount - 1), 20);
        Duration candidate;
        try {
            candidate = settings.initialBackoff().multipliedBy(1L << exponent);
        } catch (ArithmeticException overflow) {
            candidate = settings.maxBackoff();
        }
        return candidate.compareTo(settings.maxBackoff()) > 0
                ? settings.maxBackoff()
                : candidate;
    }
}
