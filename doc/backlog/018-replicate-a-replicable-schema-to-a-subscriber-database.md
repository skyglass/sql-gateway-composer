# Replicate a Replicable Schema to a Subscriber Database

**Milestone:** OS-1

## Goal

Journal every committed transaction of a captured replicable schema on the reference and apply it to a subscriber database in commit order, exactly once.

## Design (proposed, to be confirmed with the maintainer)

* `CREATE REPLICABLE SCHEMA <schema> USING POSTGRESQL AT <reference> [, <subscriber> ...]` and `DROP REPLICABLE SCHEMA
  <schema>`, through the gateway (ADR-160). Clients keep writing the reference as before; the declaration and its
  subscribers are an event-sourced aggregate of the gateway (ADR-77), and every statement is in the audit.
* `NativeTransactionLogReader` in the SPI, required of every provider whose database may be a reference (ADR-160);
  the PostgreSQL plugin reads committed transactions with logical decoding (`pgoutput`,
  a publication of the captured replicable schema's tables, a replication slot) under the DBA-provided replication role.
* `replication` appends each transaction as an entry of the schema's transaction log in object storage, in the
  proprietary format (ADR-156), and the PostgreSQL adapter of `sgc-database-postgresql-transaction-logs` applies the entries to each
  `Subscriber` (an event-sourced aggregate) with its applied position in the same transaction (ADR-64); one instance
  applies (the leader of the Raft group, ADR-196). The module and its adapter come from `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`; this issue adds the capture of the reference by logical decoding.
* The generated migrations run on the subscriber before any apply.
* **Same structure everywhere, isolated per schema (maintainer, 2026-12-08):** before a replicable schema accepts a
  statement, the gateway brings every database to the log's structure, durably, retried with backoff, and
  asynchronously, as steps of the schema's declaration aggregate; afterwards it keeps comparing each database's
  structure with the log's, and a deviation turns that schema's readiness down. A failure of one schema stops only that
  schema; every other schema goes on.
* **Phase 2 of the build order** (maintainer, 2026-12-09): no dependency on `deliver-events-to-their-channels`, which come with event sourcing in phase 3; the subscriber applies the transaction log directly, without channels; its declaration and applied position live in plain SQL tables until phase 3.
* **One source of truth: the database (maintainer, 2026-12-27):** for a captured replicable schema PostgreSQL is the only
  record, and the gateway keeps no transaction log of its own for it. Asynchronous writes to the schema are only
  buffered: the buffer holds a statement until the reference committed it and then releases it, and no buffered
  statement becomes a log entry. The schema's transaction log is derived wholly from PostgreSQL's WAL by logical
  decoding, keyed by its WAL position, so it records only what the reference committed. A reference restored from a
  backup is a new history that the log records as a break, never one the log pushes its later entries back into.
* **To research (maintainer, 2026-12-27):**
  * **Schema changes:** logical decoding (`pgoutput`) carries no DDL, so a schema change on the reference reaches no
    subscriber through the slot. Find how the capture learns of it: an event trigger on `ddl_command_end` that writes
    the statement into a table of the publication, a comparison of the reference's structure before each transaction,
    or DDL only through the gateway; and what happens to rows decoded with the old structure.
  * **Buffered writes lost by a restore:** a buffered write the reference committed after its last backup is released
    from the buffer, so restoring the reference loses it although the client was told it was durable. Find what the
    client is told then: the log's break names the positions lost, and whether the buffer keeps released statements
    for the backup interval.
  * **WAL held by the slot:** while the capture or a subscriber is down, the replication slot holds the reference's WAL
    on the primary until its disk fills. Find the limit (`max_slot_wal_keep_size`), the alarm before it (the slot's
    `wal_status` and retained bytes in `pg_replication_slots`), and what the gateway does once PostgreSQL invalidates
    the slot: mark the log's break and copy the schema again.
* **Property tests of the apply state machine:** random sequences of entries, drops, redeliveries, restarts, and
  foreign or out-of-order positions leave every subscriber at a position the log has, with the reference's rows.

## Dependencies

* `declare-gateway-schemas-with-sql`
* `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`
* `check-the-provided-grants-at-readiness-and-report-health`

## Demo Slice (Rewind Bank)

`@component`: every bank transaction reaches `pg-replica`.

## Acceptance Criteria

* The schema's transaction log holds only what logical decoding captured from the reference's write-ahead log: a write
  through the gateway is passed to the reference and never appended to the log by the gateway, and the log equals the
  reference's committed transactions, in commit order (ADR-160, maintainer, 2026-12-13).
* The scenarios of `subscriber-applier` pass with two PostgreSQL containers (`Slow`, `SecondDatabase`).
* `DatabaseProviderCompatibilityKit` runs the cases of `NativeTransactionLogReader` against the PostgreSQL provider,
  and a reference whose provider lacks the port is refused with an error code and a mitigation.
* `CREATE REPLICABLE SCHEMA` starts the capture and `DROP REPLICABLE SCHEMA` ends it, with its replication slot
  removed; a write made directly on the reference, not through the gateway, reaches the subscriber too.
* A subscriber whose structure deviates, or whose reconciliation fails, stops only its own schema, is retried until it
  recovers, and the other replicable schemas keep applying.
* The demo slice works at its test level, and its scenarios are no longer `@pending`.
* A captured replicable schema builds its transaction log through the provider's `NativeTransactionLogReader` and
  starts only when the provider's `CaptureReadiness` reports no problem; each problem turns its readiness down with its
  error code, and a lost capture is reported and needs a new baseline (ADR-212, ADR-213).

* Every database provider names the version of the provider interface it was compiled against, and the gateway refuses
  at start a provider of another version with an error code naming both versions, instead of failing later on a
  missing method (maintainer, 2026-12-27: "confirm all").

## Tasks

- [ ] Prove that a buffered write of a captured replicable schema becomes a log entry only from the reference's decoded
  commit, never from the buffer.

- [ ] Run the applier's DDL with a `lock_timeout` and retry it, so that an open client result never stops the log (ADR-187).
- [ ] Start the shared PostgreSQL container with `-c wal_level=logical`, which needs a restart and so cannot be set by
      a test; with the first test that changes the shared PostgreSQL's system settings (`ALTER SYSTEM`, a reload), add
      the Failsafe group `DatabaseSystemSettings`: its tests run last, in one JVM, on the same container, and restore
      the settings afterwards (ADR-35, maintainer, 2026-12-07).
- [ ] Write the statements `CREATE REPLICABLE SCHEMA` and `DROP REPLICABLE SCHEMA` and their declaration aggregate.
- [ ] Write `NativeTransactionLogReader`, its cases in `DatabaseProviderCompatibilityKit` (a redelivery after a restart
      included), and its PostgreSQL implementation by logical decoding.
- [ ] Write `JournalEntry`, `Subscriber`, the apply job.
- [ ] Capture without superuser: the capture's role needs only the replication right the provider grants (`REPLICATION`,
      or RDS's `rds_replication`), and the user guide names each provider's setting for `wal_level=logical`
      (`constr~managed-postgresql-supported~1`).
- [ ] Report the replication lag as the freshness of each replicated data product (ADR-127,
      `measure-the-service-levels-of-every-data-product`).
- [ ] Promote ADR-160, ADR-156 (its proprietary format), and ADR-64 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* dsn~replicable-schemas-share-the-gateways-transaction-log~1
* dsn~transaction-log-in-object-storage~1
* req~replicate-replicable-schemas-to-subscribers~1
* dsn~applied-position-in-subscriber~1

## Planning Audit

Overall: PENDING

Sources read: none yet; the first workflow step of this issue completes the audit.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PENDING | | |
| trace-targets-exist | REQUIRED | PENDING | | |
| dependencies-done | REQUIRED | PENDING | | |
| open-questions-resolved | REQUIRED | PENDING | | |
| scope-stays-in-bounds | FLAG | PENDING | | |
| failure-paths-tested | FLAG | PENDING | | |
| scales-without-architecture-change | FLAG | PENDING | | |
| events-stay-the-source-of-truth | FLAG | PENDING | | |
| built-as-the-gateways-own-client | FLAG | PENDING | | |
