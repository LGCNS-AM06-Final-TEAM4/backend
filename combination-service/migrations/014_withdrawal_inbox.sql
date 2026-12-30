-- Idempotent inbox_event and withdrawn_user tombstone DDL for EVT-001 (UserWithdrawn).
-- Matches common-event inbox_event schema so rebase/merge with EVT-006 (3.4.2) is conflict-free.
CREATE TABLE IF NOT EXISTS combination.inbox_event (
    consumer_name VARCHAR(100) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    source_service VARCHAR(30) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_revision BIGINT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_combination_inbox_event PRIMARY KEY (consumer_name, event_id)
);

CREATE INDEX IF NOT EXISTS ix_combination_inbox_event_aggregate
    ON combination.inbox_event (consumer_name, aggregate_id, aggregate_revision DESC);

-- Durable tombstone & state ledger for withdrawn users:
-- blocks concurrent/post-withdrawal HTTP and worker writes from recreating deleted user data
-- and tracks BLOCKED / DONE / FAILED state for EVT-007 reporting and safe retries.
CREATE TABLE IF NOT EXISTS combination.withdrawn_user (
    user_id VARCHAR(64) PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL UNIQUE,
    lifecycle_key VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('BLOCKED', 'DONE', 'FAILED')),
    error_code VARCHAR(100) NULL,
    withdrawn_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
