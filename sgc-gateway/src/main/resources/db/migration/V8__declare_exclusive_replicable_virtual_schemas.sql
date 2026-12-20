-- An exclusive replicable virtual schema (ADR-154) is a row of sgc_gateway_schema with the version of its structure,
-- empty until its transaction log is written, and one row per database it names, with that database's state.
ALTER TABLE sgc_gateway_schema DROP CONSTRAINT sgc_gateway_schema_mode_check;
ALTER TABLE sgc_gateway_schema ADD CONSTRAINT sgc_gateway_schema_mode_check
    CHECK (mode IN ('PASS_THROUGH', 'BUFFERED', 'REPLICABLE', 'EXCLUSIVE_REPLICABLE'));
ALTER TABLE sgc_gateway_schema ADD COLUMN structure_version BIGINT;

CREATE TABLE sgc_gateway_schema_database
(
    schema_name TEXT                     NOT NULL REFERENCES sgc_gateway_schema (schema_name) ON DELETE CASCADE,
    database    TEXT                     NOT NULL,
    position    INT                      NOT NULL,
    state       TEXT                     NOT NULL CHECK (state IN ('READY', 'UNREACHABLE', 'DEVIATING')),
    changed_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (schema_name, database)
);
