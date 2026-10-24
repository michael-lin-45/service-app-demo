/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Durable publish journal of the Workflow mode's own graph evidence (Task 5, WF-10/11).
 *
 * <p>Independent from the P161 session outbox. {@link #freeze} records the run's real
 * finish time and the actual executed entry count before anything is published; those
 * frozen values never change, no matter how long delivery takes. Delivery states:
 * PENDING (retryable), PUBLISHED, PUBLISHED_EXISTING (server 409 kept the original
 * identity), QUARANTINED (deterministic rejection - no retry).</p>
 */
public final class GraphEvidenceJournal implements AutoCloseable {

    /**
     * Journal entry states. CONFLICT is the platform's real content-conflict verdict
     * (same runId bound to a different contentHash): it waits for manual resolution and
     * is never counted as delivered - the contract forbids mistaking a conflict for a
     * completed publish.
     */
    public enum State { PENDING, PUBLISHED, CONFLICT, QUARANTINED }

    /** One frozen publish entry. */
    public record Entry(String graphId, String contentHash, long revision, String runId,
                        Instant frozenFinishedAt, int totalSteps, State state, int attempts,
                        String lastError) { }

    private final Connection connection;

    /** Exact UTF-8 requests frozen before the first network call. No business re-execution on recovery. */
    public record Publication(String topologyJson, String runJson, String evidenceJson, String sha256) { }

    public GraphEvidenceJournal(Path file) {
        try {
            this.connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
            try (PreparedStatement statement = connection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS wf_graph_journal ("
                            + "graph_id TEXT NOT NULL, content_hash TEXT NOT NULL, revision INTEGER NOT NULL,"
                            + "run_id TEXT NOT NULL, frozen_finished_at TEXT NOT NULL, total_steps INTEGER NOT NULL,"
                            + "state TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
                            + "last_error TEXT, updated_at TEXT NOT NULL,"
                            + "PRIMARY KEY (graph_id, content_hash, run_id))")) {
                statement.executeUpdate();
            }
            java.util.Set<String> columns = new java.util.HashSet<>();
            try (var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA table_info(wf_graph_journal)")) {
                while (rows.next()) columns.add(rows.getString("name"));
            }
            for (String column : List.of("topology_json", "run_json", "evidence_json", "payload_sha256", "next_attempt_at")) {
                if (!columns.contains(column)) {
                    try (var statement = connection.createStatement()) {
                        statement.executeUpdate("ALTER TABLE wf_graph_journal ADD COLUMN " + column + " TEXT");
                    }
                }
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("journal open failed", failure);
        }
    }

    /** Metadata and complete publication bodies commit in one SQLite transaction. */
    public synchronized Entry freezePublication(String graphId, String hash, long revision, String runId,
            Instant finishedAt, int totalSteps, String topologyJson, String runJson) {
        return freezePublication(graphId, hash, revision, runId, finishedAt, totalSteps, topologyJson, runJson, "{}");
    }

    public synchronized Entry freezePublication(String graphId, String hash, long revision, String runId,
            Instant finishedAt, int totalSteps, String topologyJson, String runJson, String evidenceJson) {
        Objects.requireNonNull(topologyJson, "topologyJson");
        Objects.requireNonNull(runJson, "runJson");
        Objects.requireNonNull(evidenceJson, "evidenceJson");
        String digest = digest(topologyJson, runJson, evidenceJson);
        try {
            connection.setAutoCommit(false);
            Entry entry = freeze(graphId, hash, revision, runId, finishedAt, totalSteps);
            Publication old = publication(entry);
            if (old != null && (!old.topologyJson().equals(topologyJson) || !old.runJson().equals(runJson)
                    || !old.evidenceJson().equals(evidenceJson))) {
                throw new IllegalArgumentException("FROZEN_PUBLICATION_CONFLICT");
            }
            if (old == null) {
                if (!entry.frozenFinishedAt().equals(finishedAt) || entry.totalSteps() != totalSteps) {
                    throw new IllegalArgumentException("FROZEN_METADATA_CONFLICT");
                }
                try (var statement = connection.prepareStatement("UPDATE wf_graph_journal SET topology_json=?, run_json=?, payload_sha256=?, evidence_json=? WHERE graph_id=? AND content_hash=? AND run_id=?")) {
                    statement.setString(1, topologyJson);
                    statement.setString(2, runJson);
                    statement.setString(3, digest);
                    statement.setString(4, evidenceJson);
                    statement.setString(5, graphId);
                    statement.setString(6, hash);
                    statement.setString(7, runId);
                    statement.executeUpdate();
                }
            }
            connection.commit();
            return entry;
        } catch (SQLException failure) {
            rollback();
            throw new IllegalStateException("journal publication freeze failed", failure);
        } catch (RuntimeException failure) {
            rollback();
            throw failure;
        } finally {
            try { connection.setAutoCommit(true); }
            catch (SQLException failure) { throw new IllegalStateException("journal transaction reset failed", failure); }
        }
    }

    public synchronized Publication publication(Entry entry) {
        try (var statement = connection.prepareStatement("SELECT topology_json,run_json,evidence_json,payload_sha256 FROM wf_graph_journal WHERE graph_id=? AND content_hash=? AND run_id=?")) {
            statement.setString(1, entry.graphId());
            statement.setString(2, entry.contentHash());
            statement.setString(3, entry.runId());
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getString(1) == null || rows.getString(2) == null) return null;
                Publication publication = new Publication(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4));
                if (publication.evidenceJson() == null || !digest(publication.topologyJson(), publication.runJson(), publication.evidenceJson()).equals(publication.sha256())) {
                    throw new IllegalStateException("FROZEN_PUBLICATION_CORRUPT");
                }
                return publication;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("journal publication read failed", failure);
        }
    }

    private void rollback() {
        try { connection.rollback(); }
        catch (SQLException failure) { throw new IllegalStateException("journal rollback failed", failure); }
    }

    private static String digest(String topology, String run, String evidence) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(topology.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(run.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(evidence.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * Freezes the entry before the first publish attempt. The same (graphId, hash) is
     * idempotent; the finish time and step count of the first freeze win forever.
     */
    public synchronized Entry freeze(String graphId, String contentHash, long revision, String runId,
            Instant finishedAt, int totalSteps) {
        Objects.requireNonNull(graphId, "graphId");
        Objects.requireNonNull(contentHash, "contentHash");
        Entry existing = find(graphId, contentHash, runId);
        if (existing != null) {
            if (existing.state() == State.QUARANTINED) {
                throw new IllegalStateException("ENTRY_QUARANTINED");
            }
            return existing;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO wf_graph_journal (graph_id, content_hash, revision, run_id,"
                        + " frozen_finished_at, total_steps, state, attempts, updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)")) {
            statement.setString(1, graphId);
            statement.setString(2, contentHash);
            statement.setLong(3, revision);
            statement.setString(4, runId);
            statement.setString(5, finishedAt.toString());
            statement.setInt(6, totalSteps);
            statement.setString(7, State.PENDING.name());
            statement.setInt(8, 0);
            statement.setString(9, Instant.now().toString());
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("journal freeze failed", failure);
        }
        return Objects.requireNonNull(find(graphId, contentHash, runId), "freeze visible");
    }

    /** Marks delivery terminal (PUBLISHED / CONFLICT / QUARANTINED). */
    public synchronized void acceptRevision(Entry entry, long revision) {
        if (revision <= 0) throw new IllegalArgumentException("REVISION_INVALID");
        try (var statement = connection.prepareStatement("UPDATE wf_graph_journal SET revision=? WHERE graph_id=? AND content_hash=? AND run_id=?")) {
            statement.setLong(1, revision);
            statement.setString(2, entry.graphId());
            statement.setString(3, entry.contentHash());
            statement.setString(4, entry.runId());
            statement.executeUpdate();
        } catch (SQLException failure) { throw new IllegalStateException("journal revision failed", failure); }
    }

    /** Marks delivery terminal (PUBLISHED / CONFLICT / QUARANTINED). */
    public synchronized void mark(String graphId, String contentHash, String runId, State state, String error) {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE wf_graph_journal SET state=?, last_error=?, updated_at=?"
                        + " WHERE graph_id=? AND content_hash=? AND run_id=?")) {
            statement.setString(1, state.name());
            statement.setString(2, error);
            statement.setString(3, Instant.now().toString());
            statement.setString(4, graphId);
            statement.setString(5, contentHash);
            statement.setString(6, runId);
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("journal mark failed", failure);
        }
    }

    /** Bumps the attempt counter after a retryable delivery failure. */
    public synchronized void bumpAttempts(String graphId, String contentHash, String runId, String error) {
        Entry old = find(graphId, contentHash, runId);
        int attempt = old == null ? 0 : old.attempts();
        long delayMs = Math.min(30_000L, 250L << Math.min(attempt, 7));
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE wf_graph_journal SET attempts=attempts+1, last_error=?, updated_at=?, next_attempt_at=?"
                        + " WHERE graph_id=? AND content_hash=? AND run_id=?")) {
            statement.setString(1, error);
            statement.setString(2, Instant.now().toString());
            statement.setString(3, Instant.now().plusMillis(delayMs).toString());
            statement.setString(4, graphId);
            statement.setString(5, contentHash);
            statement.setString(6, runId);
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("journal bump failed", failure);
        }
    }

    /** @return the entry for this exact run, or {@code null} */
    public synchronized Entry find(String graphId, String contentHash, String runId) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT graph_id, content_hash, revision, run_id, frozen_finished_at, total_steps,"
                        + " state, attempts, last_error FROM wf_graph_journal"
                        + " WHERE graph_id=? AND content_hash=? AND run_id=?")) {
            statement.setString(1, graphId);
            statement.setString(2, contentHash);
            statement.setString(3, runId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("journal find failed", failure);
        }
    }

    /** @return all entries still awaiting delivery, oldest freeze first */
    public synchronized List<Entry> pending() {
        List<Entry> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT graph_id, content_hash, revision, run_id, frozen_finished_at, total_steps,"
                        + " state, attempts, last_error FROM wf_graph_journal"
                        + " WHERE state='" + State.PENDING.name() + "' ORDER BY frozen_finished_at ASC");
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                result.add(read(rows));
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("journal pending failed", failure);
        }
        return result;
    }

    /** Bounded automated retries. Exhausted entries remain visible for explicit operator action. */
    public synchronized List<Entry> due(Instant now, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("RETRY_BATCH_INVALID");
        List<Entry> result = new ArrayList<>();
        try (var statement = connection.prepareStatement("SELECT graph_id,content_hash,revision,run_id,frozen_finished_at,total_steps,state,attempts,last_error FROM wf_graph_journal WHERE state='PENDING' AND attempts<8 AND (next_attempt_at IS NULL OR next_attempt_at<=?) ORDER BY frozen_finished_at LIMIT ?")) {
            statement.setString(1, now.toString());
            statement.setInt(2, limit);
            try (var rows = statement.executeQuery()) { while (rows.next()) result.add(read(rows)); }
        } catch (SQLException failure) { throw new IllegalStateException("journal retry scan failed", failure); }
        return result;
    }

    private static Entry read(ResultSet rows) throws SQLException {
        return new Entry(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4),
                Instant.parse(rows.getString(5)), rows.getInt(6), State.valueOf(rows.getString(7)),
                rows.getInt(8), rows.getString(9));
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            connection.close();
        } catch (SQLException failure) {
            throw new IOException("journal close failed", failure);
        }
    }
}
