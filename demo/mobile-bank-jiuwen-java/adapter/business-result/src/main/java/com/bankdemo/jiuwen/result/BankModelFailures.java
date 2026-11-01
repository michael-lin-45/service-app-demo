package com.bankdemo.jiuwen.result;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Private request-only state. Never checkpointed, restored, or exposed as a business fact. */
final class BankModelFailures {
    private final List<Invocation> invocations = new ArrayList<>();

    synchronized void begin(AgentCallbackContext ctx) {
        if (find(ctx) != null || ctx.getAgent() == null || ctx.getSession() == null) return;
        // BEGIN is not success. Remember only already-finished predecessors; an
        // invocation active at this boundary can never be cleared by this neighbour.
        boolean active = invocations.stream().anyMatch(value -> value.sameOwner(ctx) && !value.finished);
        var predecessors = active ? List.<Invocation>of() : invocations.stream()
                .filter(value -> value.sameOwner(ctx) && value.finished).toList();
        invocations.removeIf(value -> value.finished && value.failure == null);
        invocations.add(new Invocation(ctx, predecessors));
    }

    synchronized void failed(AgentCallbackContext ctx, AgentFailureDescriptor failure) {
        var invocation = find(ctx);
        if (invocation != null && !invocation.finished) invocation.failure = failure;
    }

    synchronized void succeeded(AgentCallbackContext ctx) {
        var invocation = find(ctx);
        if (invocation != null && !invocation.finished) {
            invocation.failure = null;
            invocation.predecessors.forEach(value -> value.failure = null);
        }
    }

    synchronized boolean active(AgentCallbackContext ctx) {
        var invocation = find(ctx);
        return invocation != null && !invocation.finished;
    }

    synchronized void finish(AgentCallbackContext ctx) {
        var invocation = find(ctx);
        if (invocation != null) invocation.finished = true;
    }

    synchronized AgentFailureDescriptor candidate() {
        return invocations.stream().map(value -> value.failure).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private Invocation find(AgentCallbackContext ctx) {
        return invocations.stream().filter(value -> value.context == ctx).findFirst().orElse(null);
    }

    private static final class Invocation {
        final AgentCallbackContext context;
        final Object agent;
        final String sessionId;
        final List<Invocation> predecessors;
        boolean finished;
        AgentFailureDescriptor failure;

        Invocation(AgentCallbackContext ctx, List<Invocation> predecessors) {
            context = ctx;
            agent = ctx.getAgent();
            sessionId = ctx.getSession().getSessionId();
            this.predecessors = predecessors;
        }

        boolean sameOwner(AgentCallbackContext ctx) {
            return agent == ctx.getAgent() && ctx.getSession() != null
                    && Objects.equals(sessionId, ctx.getSession().getSessionId());
        }
    }
}
