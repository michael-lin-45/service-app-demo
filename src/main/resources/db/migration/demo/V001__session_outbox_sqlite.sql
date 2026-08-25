CREATE TABLE IF NOT EXISTS session_sequence (
    producer TEXT NOT NULL,
    session_id TEXT NOT NULL,
    last_sequence INTEGER NOT NULL,
    PRIMARY KEY (producer, session_id)
);

CREATE TABLE IF NOT EXISTS session_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    producer TEXT NOT NULL,
    event_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    sequence_no INTEGER NOT NULL,
    schema_version TEXT NOT NULL,
    event_type TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    status TEXT NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT NOT NULL,
    locked_by TEXT,
    locked_at TEXT,
    last_error_code TEXT,
    last_error_summary TEXT,
    created_at TEXT NOT NULL,
    sent_at TEXT,
    CONSTRAINT uk_outbox_producer_event UNIQUE (producer, event_id),
    CONSTRAINT uk_outbox_session_sequence UNIQUE (producer, session_id, sequence_no)
);

CREATE INDEX IF NOT EXISTS idx_outbox_dispatch
    ON session_outbox(status, next_attempt_at, id);
CREATE INDEX IF NOT EXISTS idx_outbox_session
    ON session_outbox(session_id, sequence_no);
CREATE INDEX IF NOT EXISTS idx_outbox_locked
    ON session_outbox(status, locked_at);
