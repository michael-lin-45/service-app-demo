package com.mobileagent.app.observability.session;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Transactional;

public class TransactionalSessionEventPublisher implements SessionEventPublisher {

    private final OutboxEventRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public TransactionalSessionEventPublisher(
            OutboxEventRepository repository,
            ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC());
    }

    public TransactionalSessionEventPublisher(
            OutboxEventRepository repository,
            ObjectMapper objectMapper,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    @Transactional
    public void publish(SessionEvent event) {
        Objects.requireNonNull(event, "event");
        long sequence = event.sequence() > 0
                ? event.sequence()
                : repository.nextSequence(event.producer(), event.sessionId());
        SessionEvent sequencedEvent = event.withSequence(sequence);
        Instant createdAt = clock.instant();
        repository.save(OutboxEvent.pending(sequencedEvent, serialize(sequencedEvent), createdAt));
    }

    private String serialize(SessionEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("SessionEvent cannot be serialized", exception);
        }
    }
}
