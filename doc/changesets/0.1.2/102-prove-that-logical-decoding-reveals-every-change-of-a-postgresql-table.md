# GH-102 Prove That Logical Decoding Reveals Every Change of a PostgreSQL Table

**Milestone:** OS-1

## Goal

Before replicable schemas are built, prove how the gateway can see every change of a table, also one made directly on
PostgreSQL and not through the gateway, so a replicable schema can refuse or record writes it did not journal.

## Design (proposed, to be confirmed with the maintainer)

* Questions answered by tests on PostgreSQL 18: does logical decoding (`pgoutput`, a publication of the schema) report
  every `INSERT`, `UPDATE`, `DELETE`, `TRUNCATE`, and `COPY`, with the commit time (`track_commit_timestamp`)? What
  does it miss (DDL, sequences, large objects)? What does an event trigger capture of DDL? What does a replication slot
  cost while nobody reads it?
* **Tell the gateway's own writes from foreign ones (G1):** `pgoutput` does not report the committing role. Can a
  replication origin that the apply login sets (`pg_replication_origin_session_setup`) mark the gateway's own commits,
  so the decoded transaction carries its origin and a publication with `origin = none` leaves them out? The committing
  role is answered as found, not assumed.
* **The cheaper detector of the reference project (G2):** with `track_commit_timestamp`, does comparing the newest
  commit time of a table's rows with the one recorded after the gateway's last apply catch every direct write,
  `DELETE`, `TRUNCATE`, and `COPY` included? The probe compares both detectors by what they miss and what they cost.
* **Rights and cost of a slot (G4):** which login holds the `REPLICATION` attribute a slot needs, and the threat of
  granting it (`maintain-security-requirements`); whether `max_slot_wal_keep_size` bounds the write-ahead log a slot
  nobody reads keeps, and what a slot lost by it reports; what a managed PostgreSQL needs for logical decoding, in the
  DBA's guide.
* **Where the probe runs (G5):** the shared test database (`SharedTestDatabase`) starts with `wal_level=logical`,
  `track_commit_timestamp=on`, and a few replication slots, so the probe runs in the scoped check, not `Slow`; each
  probe drops its slot and publication.
* Results to `doc/experiments/change-visibility.md` and `doc/design/postgresql_database_issues.md`; the probe decides how
  `replicate-a-replicable-schema-to-a-subscriber-database` detects foreign writers.

## Plugin Interfaces (maintainer, 2026-12-20: "confirm all in this pull request")

Change capture is three optional parts of a `DatabaseProvider` (ADR-213), so that another database plugs in its own
solution for each, and the PostgreSQL plugin implements all three:

* `NativeTransactionLogReader` opens a capture of a schema with the gateway's capture login; its session starts the
  capture (PostgreSQL: a publication of the schema and a logical replication slot, created when missing, also by two
  instances at once), reads the committed transactions after the acknowledged position in commit order, each with its
  position, commit time, the mark of the session that committed it, and its row changes (`INSERT`, `UPDATE`, `DELETE`,
  `TRUNCATE`, with the column values as text), acknowledges a position, reports its health (active, lost, missing, and
  how much log it keeps), gives a fingerprint of the schema's structure for the detection of table changes, and stops
  the capture.
* `OwnCommitMarker` marks the commits of a session of the gateway's own (PostgreSQL: a replication origin), so that the
  capture tells them from direct writes, and removes the mark.
* `CaptureReadiness` checks before a capture starts that the database can capture the schema, and names each problem
  with its error code and mitigation: logical decoding off, a capture login without the right to capture, an unbounded
  log kept by a slot, a missing publication the login may not create, and a table without a key for `UPDATE` and
  `DELETE`.

The two configurations use the same parts: an **exclusive replicable virtual schema** watches each of its databases
for changes without the gateway's mark, which stop its apply there by default or are repaired when the schema chose
`repair` (ADR-212, `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema`,
`verify-every-replicated-transaction-by-a-chained-checksum`, `find-and-repair-differences-between-databases`); a
**captured replicable schema** builds its transaction log from the reference's capture and starts only when its
readiness reports no problem (`replicate-a-replicable-schema-to-a-subscriber-database`).

### Contract

* **Precondition:** the capture login may read the database's log (PostgreSQL: `REPLICATION`), and the readiness
  reports no problem.
* **Postcondition of `read`:** every transaction committed after the acknowledged position that changed the schema's
  tables, complete, in commit order, nothing of another schema, none twice in one answer.
* **Invariants:** a transaction is delivered again until its position is acknowledged, also after a restart of the
  gateway or of the session; an acknowledged transaction is never delivered again; a transaction carries the mark of
  the session that committed it, or none.
* **Interruption:** a gateway that stops after reading and before acknowledging reads the same transactions again, so
  the caller appends them idempotently by position; a slot lost while nobody read it fails the read with the
  database's error and reports `LOST`, and its database needs a new baseline (ADR-212).

## Dependencies

* `share-one-postgresql-container-across-test-jvms`

## Demo Slice (Rewind Bank)

A direct `UPDATE` by Dana on `accounts` is seen by the probe as a write without the gateway's origin, with its commit
time, while the gateway's own write to the same table is told apart.

## Acceptance Criteria

* Each question has its answer backed by a test (`ChangeVisibilityProbeIT`, on the shared test database, not `Slow`;
  the lost slot in `SlotRetentionProbeIT`, `Slow`, on a server of its own, because the bound is the server's).
* The probe tells the gateway's own writes from foreign ones, or records why it cannot.
* The threat of a login with `REPLICATION` is recorded with its decision.
* The detection of foreign writers for replicable schemas is decided with the maintainer from the result.
* The demo slice's documents or generated artifacts exist and are traced.
* `NativeTransactionLogReader`, `OwnCommitMarker`, and `CaptureReadiness` are optional parts of `DatabaseProvider`
  with the capability `CHANGE_CAPTURE`, and the PostgreSQL plugin implements them (ADR-213).
* `ChangeCaptureCompatibilityKit` proves the contract for any provider, and `PostgresqlChangeCaptureIT` runs it on the
  shared test database: every row change in commit order with its commit time, the gateway's own commits told apart,
  redelivery until acknowledged also after a restart, a table change seen in the structure, the health from start to
  stop, and a table without a key reported by the readiness.

## Tasks

- [x] Write the probe tests and the experiment document.
- [x] Start the shared test database with logical decoding and commit timestamps.
- [x] Record the database issues found, and the threat of a login with `REPLICATION`.
- [x] Add the three plugin interfaces and the capability to `sgc-database-spi`, and their PostgreSQL implementation.
- [x] Write the compatibility kit of change capture and run it on PostgreSQL; unit-test the decoder and the readiness.
- [x] Add ADR-213, the error codes, and the DBA's settings to the user guide.
- [x] Run the product discovery review before committing a visible change.
- [x] Run the probe and the trace; record the acceptance evidence.

## Acceptance Evidence

| Acceptance criterion | Evidence | Status |
|---|---|---|
| Each question has its answer backed by a test | `ChangeVisibilityProbeIT`, 6 of 6 on the shared test database (row kinds with commit times, no role, DDL and sequences and large objects missed, the origin, the commit times of rows, event triggers, the right to a slot); `SlotRetentionProbeIT`, 1 of 1 on a server of its own (a lost slot, `55000`); `doc/experiments/change-visibility.md`; DB-13 to DB-17 | Verified |
| The probe tells the gateway's own writes from foreign ones | `aReplicationOriginMarksTheGatewaysOwnCommitsSoDecodingCanLeaveThemOut`; the kit's `tellsTheGatewaysOwnCommitsFromDirectWrites` in `PostgresqlChangeCaptureIT` | Verified |
| The threat of a login with `REPLICATION` is recorded with its decision | `thrt~a-capture-login-reads-every-change-past-the-grants~1`, mitigated by ADR-212 in the mitigations table; `SecurityAssessmentArchitectureTest` | Verified |
| The detection of foreign writers is decided with the maintainer | ADR-212 `dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1` (maintainer, 2026-12-20: "confirm all"; stop by default, repair when chosen), `draft` with `Needs: impl, utest, itest`; the criteria of 033.2.5, 019, 019.2, and 018 | Verified |
| The demo slice's documents exist and are traced | `req~rewind-bank.see-a-direct-change-of-an-account~1` with `scn~rewind-bank.sees-a-direct-update-of-an-account-with-its-commit-time~1` (`@pending` until 033.2.5 reports direct writes); the trace | Verified |
| The three parts are optional parts of `DatabaseProvider` with `CHANGE_CAPTURE`, implemented by PostgreSQL | ADR-213 `dsn~change-capture-through-provider-parts~1`, `draft`; `SpiDefaultsTest`, `NativeTransactionLogReaderTest`, `PostgresqlDatabaseProviderTest`, `PgoutputDecoderTest`, `PostgresqlCaptureReadinessTest`, `PostgresqlChangeCaptureTest`; unit coverage of the 10 changed classes 98.2% | Verified |
| `ChangeCaptureCompatibilityKit` proves the contract, and `PostgresqlChangeCaptureIT` runs it | `PostgresqlChangeCaptureIT`, 9 of 9 (the kit's 6, an origin held by one session, a published table without a key refuses updates, the DBA's missing rights); the scoped check's `verify` and the recheck: build, coverage, and Grype green | Verified |

## Trace Targets

* dsn~replicable-schemas-share-the-gateways-transaction-log~1 (ADR-160, the `NativeTransactionLogReader`)
* dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1 (ADR-212)
* dsn~change-capture-through-provider-parts~1 (ADR-213)
* req~journal-only-writer~1 (fed by this probe, implemented by `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema`)

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, `PLAN.md`, `doc/design/open_issues.md` (none open), ADR-80, ADR-160,
`doc/backlog/033.2.5-refuse-direct-writes-to-an-exclusive-replicable-virtual-schema.md`, `SharedTestDatabase`, the
reference project's journal-only writer boundary and its commit-time detection of direct writes.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | each criterion is answered by the probe's tests, the experiment document, or the threat | |
| trace-targets-exist | REQUIRED | PASS | ADR-160 and `req~journal-only-writer~1` exist; was: G3, a wire-protocol ADR unrelated to capture | |
| dependencies-done | REQUIRED | PASS | `share-one-postgresql-container-across-test-jvms` is changeset 011 | |
| open-questions-resolved | REQUIRED | PASS | G1 to G5 confirmed (maintainer, 2026-12-20: "confirm all") | |
| scope-stays-in-bounds | FLAG | PASS | a probe and its document; detection itself is `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema` | |
| failure-paths-tested | FLAG | PASS | a slot nobody reads, a lost slot, and a login without `REPLICATION` are questions with tests | |
| scales-without-architecture-change | FLAG | PASS | the probe compares a slot with the slot-free commit-time check, so the choice can follow the load | |
| events-stay-the-source-of-truth | FLAG | PASS | nothing is stored; the gateway's transaction log stays the source (ADR-160) | |
| built-as-the-gateways-own-client | FLAG | PASS | a probe has no state of the gateway's own | |
