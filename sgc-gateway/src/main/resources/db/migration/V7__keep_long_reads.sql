-- The long reads (ADR-144), a plain table of the configuration database (ADR-77) that every instance reads: a read keeps
-- the fingerprint of its statement, never the statement, and its result lives in the reference database until its
-- time to live ends; the instance that runs a read holds its lease.
CREATE TABLE sgc_long_read
(
    query_id        TEXT                     NOT NULL PRIMARY KEY,
    login           TEXT                     NOT NULL,
    idempotency_key TEXT                     NOT NULL,
    fingerprint     TEXT                     NOT NULL,
    reference       TEXT                     NOT NULL,
    state           TEXT                     NOT NULL
        CHECK (state IN ('SUBMITTED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    submitted_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    started_at      TIMESTAMP WITH TIME ZONE,
    ended_at        TIMESTAMP WITH TIME ZONE,
    row_count       BIGINT                   NOT NULL DEFAULT 0,
    lease_holder    TEXT,
    lease_until     TIMESTAMP WITH TIME ZONE NOT NULL,
    sqlstate        TEXT,
    message         TEXT,
    result_columns  TEXT[]                   NOT NULL DEFAULT '{}',
    result_dropped  BOOLEAN                  NOT NULL DEFAULT FALSE,
    UNIQUE (login, idempotency_key)
);
CREATE INDEX sgc_long_read_by_state_idx ON sgc_long_read (state, lease_until);
