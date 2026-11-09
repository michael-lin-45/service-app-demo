package com.mobileagent.app.observability;

import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.data.StreamChunk;
import io.opentelemetry.api.trace.Span;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Binds the HTTP SERVER span as the E2E carrier and opens {@code L0-DomainRouter}
 * for this turn. L0 is ended by {@code commitIntent} after {@code DomainRouter.route()},
 * so its duration is routing time, not the whole request. {@code doFinally} only
 * stamps RUN-003 onto the HTTP span and drains leftovers.
 */
public final class AgentSpanScope {

    private AgentSpanScope() {
    }

    public static Flux<StreamChunk> wrapL0(String sessionId, String userId, String userInput,
                                           Supplier<Flux<StreamChunk>> inner) {
        return wrapL0(sessionId, userId, userInput, null, inner);
    }

    public static Flux<StreamChunk> wrapL0(String sessionId, String userId, String userInput,
                                           com.mobileagent.app.i18n.TurnContext.Frozen frozen,
                                           Supplier<Flux<StreamChunk>> inner) {
        return Flux.defer(() -> {
            if (frozen != null) {
                com.mobileagent.app.i18n.TurnContext.open(sessionId, frozen);
            }
            Span http = Span.current();
            AgentSpanContext.bindE2eCarrier(http);
            AgentSpanContext ctx = AgentSpanContext.openRouterSpan(
                    "L0", "DomainRouter", sessionId, userId, userInput);
            StringBuilder reply = new StringBuilder();
            AtomicBoolean e2eWritten = new AtomicBoolean();
            try {
                com.mobileagent.app.execution.CancellationGuard.check();
                return inner.get()
                    .doOnNext(chunk -> {
                        appendVisible(reply, chunk);
                        if (isUserVisible(chunk) && e2eWritten.compareAndSet(false, true)) {
                            AgentSpanContext.writeE2eFirstVisible(http, System.currentTimeMillis());
                        }
                    })
                    .doFinally(signal -> {
                        if (e2eWritten.compareAndSet(false, true)) {
                            AgentSpanContext.writeE2eFirstVisible(http, System.currentTimeMillis());
                        }
                        AgentSpanContext.finishEnvelope(ctx, reply.toString());
                        AgentSpanContext.unbindE2eCarrier();
                        if (frozen != null) {
                            com.mobileagent.app.i18n.TurnContext.close(sessionId, frozen.turnId());
                        }
                    });
            } catch (RuntimeException | Error failure) {
                AgentSpanContext.finishEnvelope(ctx, reply.toString());
                AgentSpanContext.unbindE2eCarrier();
                if (frozen != null) com.mobileagent.app.i18n.TurnContext.close(sessionId, frozen.turnId());
                throw failure;
            }
        });
    }

    private static boolean isUserVisible(StreamChunk chunk) {
        if (chunk == null || chunk.getType() == null) {
            return false;
        }
        return switch (chunk.getType()) {
            case CHUNK, COMPLETE -> chunk.getContent() != null && !chunk.getContent().isBlank();
            case INTERRUPTED, DISAMBIGUATION -> chunk.getQuestion() != null && !chunk.getQuestion().isBlank();
            case ERROR -> chunk.getErrorMessage() != null && !chunk.getErrorMessage().isBlank();
            case THINK, REROUTE -> false;
        };
    }

    private static void appendVisible(StringBuilder reply, StreamChunk chunk) {
        if (chunk == null || chunk.getType() == null) {
            return;
        }
        String text = switch (chunk.getType()) {
            case CHUNK, COMPLETE -> chunk.getContent();
            case INTERRUPTED, DISAMBIGUATION -> chunk.getQuestion();
            case ERROR -> chunk.getErrorMessage();
            case THINK, REROUTE -> null;
        };
        if (text == null || text.isBlank()) {
            return;
        }
        if (chunk.getType() == ChunkType.COMPLETE || chunk.getType() == ChunkType.ERROR
                || chunk.getType() == ChunkType.INTERRUPTED || chunk.getType() == ChunkType.DISAMBIGUATION) {
            if (reply.isEmpty()) {
                reply.append(text);
            }
            return;
        }
        reply.append(text);
    }
}
