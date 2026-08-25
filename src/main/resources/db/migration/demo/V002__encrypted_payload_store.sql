CREATE TABLE IF NOT EXISTS payload_store (
    payload_ref VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL,
    turn_id VARCHAR(64) NOT NULL,
    classification VARCHAR(32) NOT NULL,
    cipher_text BLOB NOT NULL,
    iv VARBINARY(32) NOT NULL,
    key_version VARCHAR(64) NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP,
    legal_hold BOOLEAN DEFAULT FALSE NOT NULL,
    destroyed_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_payload_session_turn
    ON payload_store(session_id, turn_id);

CREATE TABLE IF NOT EXISTS payload_access_audit (
    audit_id VARCHAR(64) PRIMARY KEY,
    payload_ref VARCHAR(64) NOT NULL,
    session_id VARCHAR(128),
    turn_id VARCHAR(64),
    operator_id_token VARCHAR(128),
    role VARCHAR(64),
    reason_code VARCHAR(256),
    case_id VARCHAR(128),
    decision VARCHAR(16) NOT NULL,
    client_id VARCHAR(128),
    accessed_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_payload_audit_ref FOREIGN KEY (payload_ref) REFERENCES payload_store(payload_ref)
);

CREATE INDEX IF NOT EXISTS idx_payload_audit_ref_time
    ON payload_access_audit(payload_ref, accessed_at);
