/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One-time private transfer-token registry for real node handoffs (Task 4, WF-07/08).
 *
 * <p>An upstream observed node issues one token per outbound edge at its real
 * completion; the downstream observed node claims it from the token that actually
 * arrived in its inputs. A claim succeeds only for the exact (run, from, to, token)
 * quadruple and exactly once. Forged, replayed, cross-run, wrong-source and
 * missing tokens are recorded as unknown edge evidence - never guessed into a path.</p>
 *
 * <p>Tokens live only inside the workflow data plane; they are never logged,
 * serialized into SSE or exported results, and the whole run state is released when
 * the run finishes or fails.</p>
 */
public final class EdgeTransferRegistry {

    /** Reserved input key prefix carrying the private token between observed nodes. */
    public static final String TOKEN_KEY_PREFIX = "__wf_edge_token:";

    /** Evidence of one claim outcome. */
    public record Claim(boolean accepted, String runId, String from, String to, String reason,
                        String fromExecutionId, String toExecutionId) { }

    private static final class TokenRecord {
        final String from;
        final String to;
        final String executionId;
        volatile boolean claimed;

        TokenRecord(String from, String to, String executionId) {
            this.from = from;
            this.to = to;
            this.executionId = executionId;
        }
    }

    private static final class RunState {
        final Map<String, TokenRecord> tokens = new ConcurrentHashMap<>();
        final List<String> unknowns = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.Set<String> enteredNodes = ConcurrentHashMap.newKeySet();
    }

    private final ConcurrentHashMap<String, RunState> runs = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    void entered(String runId, String nodeId) { runs.computeIfAbsent(runId, ignored -> new RunState()).enteredNodes.add(nodeId); }
    boolean hasEntered(String runId, String nodeId) { return runs.containsKey(runId) && runs.get(runId).enteredNodes.contains(nodeId); }

    /** Issues one token bound to the exact edge; two calls never share a token. */
    public String issue(String runId, String fromNode, String toNode) {
        return issue(runId, fromNode, toNode, null);
    }

    public String issue(String runId, String fromNode, String toNode, String executionId) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(fromNode, "fromNode");
        Objects.requireNonNull(toNode, "toNode");
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String token = HexFormat.of().formatHex(nonce);
        runs.computeIfAbsent(runId, key -> new RunState()).tokens.put(token, new TokenRecord(fromNode, toNode, executionId));
        return token;
    }

    /**
     * Claims the token for the exact edge, exactly once.
     *
     * @return the claim outcome; failures carry a controlled reason
     */
    public Claim claim(String runId, String fromNode, String toNode, String token) {
        return claim(runId, fromNode, toNode, token, null);
    }

    public Claim claim(String runId, String fromNode, String toNode, String token, String toExecutionId) {
        RunState state = runs.get(runId);
        if (state == null) {
            return record(state, runId, fromNode, toNode, "RUN_UNKNOWN");
        }
        if (token == null || token.isBlank()) {
            return record(state, runId, fromNode, toNode, "TOKEN_MISSING");
        }
        TokenRecord record = state.tokens.get(token);
        if (record == null) {
            return record(state, runId, fromNode, toNode, "TOKEN_FORGED_OR_REPLAYED");
        }
        if (!record.from.equals(fromNode) || !record.to.equals(toNode)) {
            return record(state, runId, fromNode, toNode, "EDGE_MISMATCH");
        }
        if (record.claimed) {
            return record(state, runId, fromNode, toNode, "TOKEN_REPLAYED");
        }
        synchronized (record) {
            if (record.claimed) {
                return record(state, runId, fromNode, toNode, "TOKEN_REPLAYED");
            }
            record.claimed = true;
        }
        return new Claim(true, runId, fromNode, toNode, null, record.executionId, toExecutionId);
    }

    private Claim record(RunState state, String runId, String from, String to, String reason) {
        if (state != null) {
            state.unknowns.add(from + "->" + to + ":" + reason);
        }
        return new Claim(false, runId, from, to, reason, null, null);
    }

    /** @return unknown-edge evidence recorded for the run so far */
    public List<String> unknowns(String runId) {
        RunState state = runs.get(runId);
        return state == null ? List.of() : List.copyOf(state.unknowns);
    }

    /** @return tokens still outstanding (unclaimed) for the run */
    public List<String> outstanding(String runId) {
        RunState state = runs.get(runId);
        if (state == null) {
            return List.of();
        }
        return state.tokens.entrySet().stream()
                .filter(entry -> !entry.getValue().claimed)
                .map(entry -> entry.getValue().from + "->" + entry.getValue().to)
                .sorted()
                .toList();
    }

    /** Releases the whole run state; after release every token reads as RUN_UNKNOWN. */
    public void release(String runId) {
        runs.remove(runId);
    }

    /** Releases several run buckets at once (parent + all child runs of one request). */
    public void releaseAll(Iterable<String> runIds) {
        for (String runId : runIds) {
            runs.remove(runId);
        }
    }
}
