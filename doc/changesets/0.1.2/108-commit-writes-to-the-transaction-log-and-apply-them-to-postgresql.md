# GH-108 Commit Writes to the Transaction Log and Apply Them to PostgreSQL

**Milestone:** OS-1

## Goal

A client writes into an exclusive replicable virtual schema through the gateway: the write is committed to the schema's
proprietary transaction log on object storage, and the PostgreSQL reference and every subscriber apply it in log order,
exactly once.

Context (maintainer, 2026-12-07): an exclusive replicable virtual schema has its own transaction log, in object storage,
written only through the gateway; its PostgreSQL reference and subscribers follow it (ADR-154, ADR-156), on SeaweedFS
(ADR-155). Iceberg comes in OS-2 (maintainer, 2026-12-13).

## Design (proposed, to be confirmed with the maintainer)

* The `TransactionLog` port in `replication` and its proprietary format (ADR-156): a client's transaction is validated
  and committed as one entry, with its idempotency key (ADR-117) and its checksum chained to the previous entry (ADR-80);
  a lost race refuses it with an error code and a mitigation, and a resend is applied once.
* The module `sgc-database-postgresql-transaction-logs`, part of the PostgreSQL provider's distribution: its adapter of the proprietary format
  applies the entries to each database with the processed position in the same transaction (ADR-118) and verifies the
  checksum; a mismatch stops that database's apply as a dead letter (ADR-115) and turns its readiness down.
* **The answer (R4, maintainer, 2026-12-09, after the reference project):** a write is answered with its outcome by
  default (success with the row count per statement, or the failure with its reason, as PostgreSQL would answer), once
  the reference applied it; with `/* sgc: async */` it is answered right after the log commit, without its outcome.
  One use case, `WriteSubmitterUseCase`, submits every write to the log; the PostgreSQL protocol and the gateway's
  WebSocket protocol both call it, so no channel decides on its own.
* A database that lags or is rebuilt replays the log from its start.
* The log's writer, chunk format, and applier are those of `buffer-asynchronous-writes-of-a-schema-in-the-gateway`
  (ADR-149, ADR-156): intake opens no PostgreSQL connection, and the databases see one commit per apply batch.
* **Only committed positions are announced (C5, H7):** the writer announces a position only once a majority holds it
  (ADR-196), never a leader's own position that a leader change could drop (amend ADR-191).
* **The log's identity (H6, R3):** each log carries the identity of its installation and schema and its first
  checksum, and a database refuses an entry of another log, such as a test installation pointed at production's
  bucket.
* **The log's identity (ADR-202):** every entry, chunk, and applied position carries the log's identity, and a foreign
  one is refused; promote ADR-202 with its tests.
* **Chunks, not segments (from the reference project, 2026-12-16):** the leader gathers transactions for up to a
  linger time or a size limit and writes them as one encrypted chunk with a conditional create, and Raft carries only
  the chunk's reference (ADR-156); there are no segments, manifests, or manifest checkpoints. A position leads to its
  chunk and the record inside it, and readers keep a bounded cache of decrypted chunks.
* **Fenced applies (from the reference project, 2026-12-14):** each apply commit also raises the database's fencing token to the leader's term
  (`... WHERE term <= ?`) and moves the applied position only from the position it read. A former leader's write then
  changes no row, and it stops as fenced (ADR-201). A run proves its term before it records anything, bookkeeping
  included.
* **Batches come from the buffered apply (planning audit of GH-108, maintainer, 2026-12-22: "confirm all"):** the
  buffered write log's batched applier (ADR-210), with its fencing and outcomes, runs for each database of the schema,
  the reference and every subscriber, each with its own applied position;
  `batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction` adds what it lacks for a replicable
  schema, and `keep-a-dead-letter-log-of-the-transaction-logs-apply` moves past a refused transaction (maintainer,
  2026-12-14).
* **Apply runs and their gaps:** every run is recorded, for `view-the-log-status-and-apply-history`. A crash between a
  database's commit and the run's record leaves a gap, which the next run records as recovered, only after it proved its
  term.
* **Failure classes (ADR-28):** a data failure halts that database's apply as a dead letter (ADR-115) with a redacted
  reason, the SQLSTATE only, never the statement or its values. A transient failure or a serialization failure
  (`40001`) ends the run, and the next run applies the transaction again; conflicts are counted in a metric. The apply's
  events are published only after its run is recorded.
* **The answer comes from an outcome entry, never from a clock (A4, (handoff of the reference project, maintainer, 2026-12-17: "confirm all")):** each apply commit proposes an outcome
  entry in the instance group: per log transaction its row count per statement, or `DISCARDED` or `DEAD_LETTERED` with
  its reason. An outcome entry causes no commit and is left out of the lag. Every instance answers its waiting client
  from that entry as soon as it arrives, because a commit started before the deadline can end after it; without an
  outcome by the deadline plus one apply attempt, the client is refused with a retryable "outcome not known yet" error
  code that names the transaction ID.
* **A synchronous transaction (A5, (handoff of the reference project, maintainer, 2026-12-17: "confirm all")):** it is committed alone, in log order; a transient failure is retried in the
  run, waiting 200 ms and doubling (`sgc.gateway.journal.apply-retries`, default 2); its deadline is its acceptance
  time plus the timeout recorded with it in the log (`sgc.gateway.journal.synchronous-timeout`, default 30 s, at most
  10 min, refused at start above it); past its deadline it is dead-lettered and never applied; a data error discards it
  with a skip entry and no dead letter, also on a halt table, because its client got the error.
* **Outcomes survive a crash (A6, (handoff of the reference project, maintainer, 2026-12-17: "confirm all")):** the apply keeps each synchronous transaction's row counts in an outcome
  table in the same commit as the applied position; the first run of each leader term proposes the outcomes the
  instance group lacks and then deletes the kept rows. The recovery runs once per term, never per run, which cost a
  round trip every second and a connection outside the run's own write.

* **A synchronous write answered from its outcome (H3, maintainer, 2026-12-18: "confirm all", after a sibling gateway's experience):** once a
  synchronous write goes through the transaction log, its client is answered only from the recorded outcome that every
  instance reads, never from a local timer; without an outcome by its deadline plus one apply attempt, it gets a
  retryable "outcome not known yet" with its transaction ID. A waiting request holds no thread (a future completed by
  the outcome, its deadline a timer on a shared scheduler), and an abort, a lost connection, or a query timeout ends
  only the wait, since a durable transaction cannot be rolled back; the user guide records that difference from the
  database's own driver.

* **The specification (E1, maintainer, 2026-12-22, start of GH-108: "confirm all"):** two groups, one per context: the
  requirement `write-an-exclusive-replicable-virtual-schema-through-its-transaction-log` with the use case
  `exclusive-write-submitter` in statement intake, which commits and answers; and `replicate-replicable-schemas-to-subscribers`
  with `subscriber-applier` in replication, which applies each log transaction to the reference and every subscriber.
  The scenario of `create-an-exclusive-replicable-virtual-schema` that refuses writes until the log is written is
  replaced when the writes go through, so the commit that lifts the refusal changes it.
* **A failing write's answer (E2, maintainer, 2026-12-22, start of GH-108: "confirm all", after the reference project):**
  PostgreSQL's SQLSTATE, so a JDBC driver throws the same exception, with the gateway's message and mitigation, which
  name no value; the constraint and table are `name-the-cause-of-a-dead-letter-in-its-outcome`'s.
* **A constraint violation (E3, maintainer, 2026-12-22, start of GH-108: "confirm all"):** the write is in the log; no
  database keeps a row of it, and the log marks it discarded. A violation seen at intake without the database stays out.
* **The answer by write mode (E4, maintainer, 2026-12-22, start of GH-108: "confirm all"):** as R4 and A4 to A6 above.
* **Sequences (E5, maintainer, 2026-12-22: "confirm all"):** `nextval()` is refused with `E-PG-21` for now; allocating
  sequence values through the log moves to `detect-hidden-non-determinism`.
* **The acceptance time (E6, maintainer, 2026-12-22: "confirm all"):** the instance group gives each transaction its
  acceptance time when it commits it, from the proposing instance's clock raised to just after the previous time
  (ADR-214); the intake draws numbers and UUIDs once and keeps them in the log.
* **Implementation steps (maintainer, 2026-12-22: "confirm all"):** 1. the exclusive schema on the write log and the
  batched applier, per database with its own position; 2. the answer from outcome entries with its deadline; 3.
  structure changes under `SET ROLE`; 4. the constraint-error contract test and the canary test; 5. the log identity
  after a drop, the damaged-chunk halt, and the refusal when object storage is unreachable; 6. the property test. Until
  step 2, an asynchronous exclusive write with a `deadline` is refused (`E-SGC-168`), since each database would
  decide it at its own apply; the acceptance scenarios stay `@pending` until step 3 creates their table through the
  gateway, and step 1 is proven by unit tests. The GH-104 example of teller's write now expects GH-106's membership
  refusal (`E-SGC-166`), which it has answered since GH-106.
* **Step 2 (maintainer, 2026-12-22: "confirm all"):** a synchronous write in autocommit is logged with its deadline
  (`sgc.gateway.journal.synchronous-timeout`, 30 s, at most 10 min, `E-SGC-171` at start above it) and answered from
  the reference's outcome entry: the command tag with its rows, the SQLSTATE that discarded it with `E-SGC-170`, or,
  without an outcome by its deadline and one apply period, `40003` with `E-SGC-169`. The other databases repeat the
  reference's outcome, whatever the deadline, so a deadline is decided once and `E-SGC-168` is gone; a discarded
  write whose client waited is no dead letter. A read waits for the reference's outcome of the session's own writes,
  not for every database. A synchronous write inside a transaction block stays refused (`E-SGC-20`) until a later step
  logs the block at its `COMMIT`. The GH-106 scenario `lets-a-pinnable-write-wait-for-the-log` became
  `keeps-a-pinnable-write-the-same-on-every-database`, which proves the path end to end; the test setup gives the
  subscriber database its apply schema, as the user guide's DBA setup does.
* **Step 3 (maintainer, 2026-12-22: "confirm all"):** a structure change (`CREATE`, `ALTER`, `DROP`) in an exclusive
  schema takes the route `REPLICATE`, is logged unchanged, and is answered with its command tag from the reference's
  outcome. A login may send one only as a member of the schema's owner role (`42501`, `E-SGC-172`; `08001`,
  `E-SGC-173` while the reference cannot be asked). Each database applies an exclusive schema's batch after
  `SET LOCAL ROLE` to the schema's owner role, so the owner role owns what a structure change creates (`E-PG-22` when
  the schema is missing). Synchronous writes inside `BEGIN ... COMMIT` are held and logged at `COMMIT` as one
  transaction, which is answered from its outcome; a read inside the block does not see them. A transaction that writes
  through a log and straight to a database is refused (`0A000`, `E-SGC-174`). The four scenarios whose Background
  creates the table through the gateway are no longer `@pending`, and GH-104's `CREATE TABLE` example is answered.
  Hidden non-determinism such as `DEFAULT now()` stays with `detect-hidden-non-determinism`.
* **Step 4 (maintainer, 2026-12-23: "confirm all"):** the scenario
  `answers-a-constraint-violation-as-postgresql-does` is the contract test: it sends a duplicate key as a plain
  statement, a prepared execution, and the `COMMIT` of a transaction that held it, through the gateway and straight to
  PostgreSQL, and compares the SQLSTATE. Its duplicate id is the canary value that PostgreSQL's error message echoes: it
  appears in neither the answer, the gateway's log, its metrics, nor the apply runs of either database, and no database
  keeps a row of the write while the reference's outcome marks it discarded. GH-104's scenario
  `refuses-writes-until-the-log-is-written` became `routes-statements-into-a-declared-schema`, since it now answers
  a structure change.
* **Steps 5 and 6 (maintainer, 2026-12-23: "confirm all"):** step 5 also un-pends catching up a database that was
  down, fencing a former leader, and the "outcome not known yet" refusal when the reference does not answer; step 6 also
  un-pends applying a resend once and ordering the writes of two instances.
* **Step 5 decisions (maintainer, 2026-12-23: "confirm all"):** D1. a synchronous write whose outcome is not known by
  its deadline is discarded on every database once the reference answers again, and its outcome by ID says so; D2. the
  test stops the reference's apply by taking `LOGIN` from the apply login, and that scenario is `Slow`; D3. a
  batch's commit entry records the SHA-256 of its content, every read from object storage checks it, the reference
  applies from the uploading instance's memory while every other database reads and checks the batch, and a missing or
  changed batch halts the schema's log at its first position, named by readiness, until the object is restored; D4.
  every declaration has its own log identity, kept with its declaration and each logged transaction, `DROP` ends its
  log, whose objects stay for `sgc.gateway.buffer.retention`, and each database keeps its applied position per
  identity.
* **D4 amended (maintainer, 2026-12-23: "confirm all"):** the lean way. Each declaration's log identity is kept on its
  row (`log_identity`, migration V9) and on each logged transaction (batch metadata format 6); `DROP` first ends the
  log through the instance group (`buffered-write-log-ended`, snapshot format 9), so its unapplied transactions are
  never applied, its objects are released for `sgc.gateway.buffer.retention`, its idempotency keys are forgotten, and
  a later transaction of its identity is refused with `55000` and `E-SGC-175`; a drop whose log cannot be ended is
  refused with `57P03` and `E-SGC-176` and keeps the declaration. The new declaration's log goes on from the old
  log's last position, so each database keeps one applied position per schema and no apply table changes. An apply run
  that read the old log before the drop may still commit what it read, as `E-SGC-169` says of a deadline.
* **Port and module (maintainer, 2026-12-23: "confirm all"):** the `TransactionLog` port and the module
  `sgc-database-postgresql-transaction-logs` of the first two design bullets were not built. The log is the buffered
  write log (`LoggedAsynchronousWrites`, the port; `IntakeBatch`, the proprietary format), as the design's bullet on the
  log's writer, chunk format, and applier says, and the PostgreSQL provider's log applier applies it. The chained
  checksum is `verify-every-replicated-transaction-by-a-chained-checksum`'s, the rebuild
  `replay-the-transaction-log-onto-a-new-database`'s, and the module `keep-the-transaction-log-in-iceberg-format`'s,
  which creates it with the Iceberg format's adapter and moves the proprietary format's adapter into it.
* **Step 6:** `ExclusiveLogApplyPropertyTest` runs 20 random sequences of 70 steps against the real write log, its
  reader, and the apply, with database stand-ins that keep their position, term, rows, outcomes, and runs as the
  provider's apply tables do. It appends, refuses poison transactions, makes a database unreachable, changes the leader,
  wakes a paused former leader, crashes the apply, and removes a batch object and restores it. After every step it
  checks that no database applies a transaction twice or out of order, that no position moves back, that a fenced
  leader changes nothing and records nothing, and that a halted log goes no further while its object is missing. At the
  end it checks that every transaction is applied once, in order, with the reference's dead letters on every database,
  and that the runs account for every position. The resend scenario writes the marker the user guide documents
  (`/* sgc: async key='transfer-7' */`). The two-instance scenario runs Ben through a second protocol instance beside
  the shared one, as the declarer's scenario does; `BufferedWritesApplyOnceIT` (`Slow`) proves the same on a group of
  three peers.
* **Step 5, fencing and D3:** the scenario that fences a former leader opens an apply session of its own on the copy
  and applies a transaction with a lower term than the copy recorded: nothing changes. Each batch's commit entry records
  the SHA-256 of its object (batch metadata format 7, snapshot format 10). The reference reads a batch from the memory of
  the instance that uploaded it, or from object storage; every other database reads it from object storage, and every
  such read checks it. A missing or changed object halts the schema's log at its first position through the instance
  group (`buffered-write-log-halt`), so every instance stops at the same entry and its readiness names the halt with
  `E-SGC-177`; each read checks the object again, and the log goes on once it is back as committed. The scenario adds
  that last step.
* **Step 5, first part:** a database that does not answer no longer holds back the reference's outcomes: the
  applied position's entry is keyed with its last outcome, so a newer outcome of a position that did not move takes
  effect, and a synchronous write is answered while a subscriber is down. A write the log does not take because the
  object storage does not answer is refused with `08001` instead of `58000`. ADR-59 keeps role SQL out of the tests,
  so the reference stops applying while a session holds an `ACCESS EXCLUSIVE` lock on the table, instead of D2's
  `NOLOGIN`; an apply attempt that started before the deadline may still commit after the refusal, as `E-SGC-169`
  says, so the scenario releases the lock once those attempts timed out. Catching up a database that was down,
  the object storage refusal, and the "outcome not known yet" refusal (`Slow`) run.

## Dependencies

* `create-an-exclusive-replicable-virtual-schema`
* `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`

## Demo Slice (Rewind Bank)

Rewind Bank's schema `bank` is declared exclusive replicable on `rewind-bank` and `rewind-bank-copy`, and its
`transfers` table is created through the gateway and reaches both databases through the log, owned by the schema's
owner role (moved from `create-an-exclusive-replicable-virtual-schema`, maintainer, 2026-12-20). The teller's transfers,
written through the gateway's PostgreSQL protocol, land in the log in object storage, a directory at the test level, and
then on the reference and the copy with the same `id` and `booked_at`, also when written with `now()` and
`gen_random_uuid()` (moved from `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`). A transfer sent
through `sgc-jdbc` and the log on SeaweedFS are `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`'s,
and the same checksum on both databases is
`verify-every-replicated-transaction-by-a-chained-checksum`'s (maintainer, 2026-12-23: "A").

## Acceptance Criteria

* A constraint violation of a write into an exclusive replicable virtual schema answers PostgreSQL's own SQLSTATE and
  for each statement shape (a plain statement, a prepared execution, the `COMMIT` of held writes), so a JDBC
  driver throws the same exception as without the gateway, with a message that names no value (E2), and no database
  keeps a row of it while the log marks it discarded (E3); a contract test sends each
  shape to plain PostgreSQL and through the gateway and compares (merge review of GH-104, from a sibling gateway's and a client library's handoffs, maintainer, 2026-12-22: "confirm all").
* A structure change of an exclusive replicable virtual schema runs as the apply login under `SET ROLE` of the schema's
  owner role, so every table it creates belongs to the owner role; a scenario checks the owner of a table created
  through the log (DB-18, maintainer, 2026-12-22, plan review of the GH-104 merge).
* A write with `now()`, `random()`, `gen_random_uuid()`, or `nextval()` applies the same rows on
  the reference and on every subscriber, also when replayed from the log's start: the append fills the slots of
  `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated` with the entry's acceptance time, which the
  leader assigns and which never goes backwards; the identity column is `detect-hidden-non-determinism`'s (moved from
  `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`, maintainer, 2026-12-22, review of the GH-104 merge).
* (`Slow`) A write reaches the log once and then every database in order; a resend is applied once; a lost race is
  refused.
* A declared exclusive replicable virtual schema takes writes and structure changes from now on: the refusal of
  `create-an-exclusive-replicable-virtual-schema` ends, and a `CREATE TABLE` enters the log like every other write.
* `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA` keeps the schema's log objects for `sgc.gateway.buffer.retention`, and a
  new `CREATE` of the same name starts a new log with its own identity (moved from
  `create-an-exclusive-replicable-virtual-schema`, maintainer, 2026-12-20).
* Each new handler and producer has a test that redelivers and resends (ADR-115 to ADR-118).
* A damaged or missing chunk halts the log at the chunk's first position, and no reader serves an entry at or after it.
* An unreachable object storage refuses the waiting appends with a retryable error code and its mitigation; closing
  the log never waits for a heartbeat.
* A property test runs random sequences (appends, poison entries, transient failures, leader changes, a paused former
  leader, crashes) and checks after every step: each transaction applied once and in order, the position never moves
  back, a fenced leader changes nothing and records nothing, a halted database applies nothing more, and the recorded
  runs account for every applied position.
* A canary value in a failing transaction, echoed by the database's error message, appears in no log, run, metric,
  event, or answer.
* `DatabaseNeutralityArchitectureTest` keeps PostgreSQL code inside the provider's modules.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [x] Specify the requirement and its scenarios.
- [x] Step 1: take asynchronous exclusive writes into the write log and apply it to every database of the schema.
- [x] Step 2: answer a synchronous write from the reference's outcome, within its deadline and one apply attempt.
- [x] Step 3: log structure changes and synchronous transaction blocks, and apply them as the schema's owner role.
- [x] Step 4: prove the constraint-error contract and the canary value through the gateway and straight to PostgreSQL.
- [x] Step 5: refuse writes while object storage does not answer, catch a database up, discard a write whose outcome
  is not known by its deadline, end the log at a drop, fence a former leader, and halt at a damaged batch.
- [x] Step 6: the property test, a resend applied once, and the writes of two instances in one order.
- [x] Write the port, the proprietary format, the module with its PostgreSQL adapter, and the rebuild: done through the
  buffered write log (see "Port and module" below); the rebuild is `replay-the-transaction-log-onto-a-new-database`'s.
- [x] Add the module to the C4 views, the building block view, and the project's modules: the building block view and
  ADR-156 name the provider's log applier as the proprietary format's adapter in OS-1, and the module moved to
  `keep-the-transaction-log-in-iceberg-format`.
- [x] Run the product discovery review before committing a visible change.
- [x] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
* req~replicate-replicable-schemas-to-subscribers~1
* dsn~exclusive-replicable-virtual-schemas~1
* dsn~transaction-log-in-object-storage~1

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, this changeset, ADR-154, ADR-156, ADR-202, ADR-210, `doc/design/open_issues.md` (empty), the
changesets of GH-70, GH-98 and GH-106, the backlog issues `protect-the-transaction-logs-data-at-rest`,
`give-every-database-the-same-session-values`, `replay-the-transaction-log-onto-a-new-database` and
`batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction`, the write intake and log apply code, and the
reference project's plan and latest merges.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | Each criterion serves ADR-154, ADR-156 or ADR-202; the identity column left the pinning criterion; the requirement and its scenarios are the first task | |
| trace-targets-exist | REQUIRED | PASS | ADR-154 and ADR-156 exist; ADR-202 is proposed and promoted here | |
| dependencies-done | REQUIRED | PASS | GH-104 and GH-106 are merged; the checksum criteria moved to `verify-every-replicated-transaction-by-a-chained-checksum`, the snapshot start to `replay-the-transaction-log-onto-a-new-database`, the master key check to `protect-the-transaction-logs-data-at-rest` (maintainer, 2026-12-22: "confirm all") | |
| open-questions-resolved | REQUIRED | PASS | The buffered write log's batched applier runs for each database; the batch issue adds only what it lacks (maintainer, 2026-12-22: "confirm all") | |
| scope-stays-in-bounds | FLAG | PASS | About twelve criteria, kept whole because the reuse of the buffered apply removes much of the work (maintainer, 2026-12-22: "confirm all") | |
| failure-paths-tested | FLAG | PASS | Lost race, resend, data and transient failures, fencing, unreachable storage, and damage each have a criterion | |
| scales-without-architecture-change | FLAG | PASS | Answers come from outcome entries every instance reads; applies are fenced by the leader's term (ADR-52) | |
| events-stay-the-source-of-truth | FLAG | PASS | The log is the only source; every database follows it | |
| built-as-the-gateways-own-client | FLAG | PASS | Apply runs and dead letters are recorded and replayable | |

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| A constraint violation answers PostgreSQL's own SQLSTATE for a plain statement, a prepared execution, and the `COMMIT` of held writes, names no value, and no database keeps a row while the log marks it discarded | `scn~statement-intake.exclusive-write-submitter-answers-a-constraint-violation-as-postgresql-does~1` (`ExclusiveWriteSubmitterUseCaseAcceptanceTest`, each shape through the gateway and straight to PostgreSQL, the same SQLSTATE, `E-SGC-170` with its mitigation; "neither database keeps a row of the write, and the schema's transaction log marks it discarded") | Verified |
| A structure change runs as the apply login under `SET ROLE` of the owner role, and its table belongs to the owner role | `scn~statement-intake.exclusive-write-submitter-runs-a-structure-change-as-the-owner-role~1` (table `bank.notes` owned by `bank_owner` on both databases) | Verified |
| A write with `now()`, `random()`, `gen_random_uuid()`, or `nextval()` applies the same rows on every database, also when replayed from the log's start, with the leader's acceptance time | `scn~statement-intake.exclusive-write-submitter-answers-a-write-from-its-outcome~1` (the same `id` and `booked_at` on both); `scn~replication.subscriber-applier-catches-up-a-database-that-was-down~1` (replay); `BufferedWriteLogPositionsTest`, `ExclusiveLogApplyPropertyTest` | Verified |
| A write reaches the log once and then every database in order; a resend is applied once; a lost race is refused | `scn~replication.subscriber-applier-applies-the-log-to-every-database-of-an-exclusive-schema~1`, `scn~statement-intake.exclusive-write-submitter-applies-a-resend-once~1`, `scn~statement-intake.exclusive-write-submitter-orders-writes-of-two-instances~1`; the lost race of a key: `BufferedWriteLogPositionsTest.refusesAnotherTransactionUnderALoggedKeyOnEveryPeerInCommitOrder`, `WriteIntakeAsynchronousWritesTest.refusesATransactionUnderAnotherOnesKeyAndCountsIt` | Verified |
| A declared schema takes writes and structure changes, and a `CREATE TABLE` enters the log | `scn~statement-intake.exclusive-schema-declarer-routes-statements-into-a-declared-schema~1` (`CREATE TABLE bank.accounts` on both databases) | Verified |
| A drop keeps the log objects for `sgc.gateway.buffer.retention`, and a new `CREATE` starts a new log with its own identity | `scn~statement-intake.exclusive-write-submitter-starts-a-new-log-after-a-drop~1`; `scn~log-apply.buffered-batch-applier-ends-the-registration-of-a-dropped-schema~1` | Verified |
| Each new handler and producer has a test that redelivers and resends | `ObjectStorageBufferedWriteLogTest.answersAResendWithTheFirstTransactionsIdOnAnyInstance`, `BufferedWriteLogPositionsTest.changesNothingWhenTheEntryThatEndsOrHaltsALogIsDeliveredAgain`, the resend scenario, `ExclusiveLogApplyPropertyTest` | Verified |
| A damaged or missing chunk halts the log at its first position, and no reader serves an entry at or after it | `scn~replication.subscriber-applier-halts-at-a-damaged-chunk~1` (changed and removed, readiness `E-SGC-177`, catch-up after the restore); `ObjectStorageLoggedAsynchronousWritesTest.haltsTheLogAtAChangedOrMissingBatchAndGoesOnOnceItIsRestored`, `BufferedWriteLogPositionsTest` | Verified |
| An unreachable object storage refuses the waiting appends retryably with a mitigation; closing the log never waits for a heartbeat | `scn~statement-intake.exclusive-write-submitter-refuses-a-write-when-object-storage-is-unreachable~1` (`08001`); `WriteIntakeAsynchronousWritesTest` (`08001` only for an unreachable store); `ObjectStorageBufferedWriteLogTest.closingWritesThePendingBatchAtOnceWithoutWaitingForTheFlushInterval` | Verified |
| A property test runs random sequences and checks the invariants after every step | `ExclusiveLogApplyPropertyTest` (20 seeds of 70 steps; applied once and in order, the position never moves back, a fenced leader changes nothing, a halted database applies nothing more, the runs account for every position) | Verified |
| A canary value echoed by the database's error appears in no log, run, metric, event, or answer | `scn~statement-intake.exclusive-write-submitter-answers-a-constraint-violation-as-postgresql-does~1`, its step "the answer, the gateway's log, its metrics, and its apply runs do not contain" | Verified |
| `DatabaseNeutralityArchitectureTest` keeps PostgreSQL code inside the provider's modules | `DatabaseNeutralityArchitectureTest`, green in the recheck (997 gateway unit tests) | Verified |
| The demo slice's documents or generated artifacts exist and are traced | the Demo Slice runs on Rewind Bank's `bank.transfers` in the scenarios above; OpenFastTrace green in the recheck and the document check; `scripts/local-ci.sh --affected` (10.5 min, its one failure fixed in `738b6a8`), then the recheck (997 gateway unit tests, 77 scenarios, `GatewayApplicationIT`, 6.1 min), coverage 92.7% of 37 changed classes, Grype without findings, Sonar with the branch's 30 findings fixed and 8 older ones outside it left | Verified |
