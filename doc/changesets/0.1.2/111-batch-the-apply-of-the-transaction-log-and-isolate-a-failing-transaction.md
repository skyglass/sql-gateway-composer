# GH-111 Batch the Apply of the Transaction Log and Isolate a Failing Transaction

**Milestone:** OS-1

## Goal

Apply many small log transactions of a replicable schema in one database commit, so a database carries one commit per
batch and not per client transaction, and cost a failing or conflicting transaction only itself (ADR-210, after the
reference project's batched apply, maintainer, 2026-12-14).

## Design (proposed, to be confirmed with the maintainer)

* Consecutive batchable log transactions share one commit within `sgc.gateway.buffer.apply.max-transactions` (100),
  `max-statements` (1,000), and `max-bytes` (8 MiB); any other transaction keeps a commit of its own. GH-108 already
  applies an exclusive schema's log in these batches, with a savepoint per member, the conflict count, and the batch
  statistics; what is left is the changed-row limit, the session kept for the leader's term, the age of the oldest
  unapplied entry, and the demo slice on the exclusive schema (gap review of GH-111, maintainer, 2026-12-23: "confirm all").
  `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` already runs the buffered apply's batches for
  each database; this issue adds the limits of a replicable schema, the changed-row limit, and the batch statistics
  (planning audit of GH-108, maintainer, 2026-12-22: "confirm all").
* The applier, the savepoint per member, the conflict rule, the fence once per commit, and the batch statistics are
  those of the buffered apply (`buffer-asynchronous-writes-of-a-schema-in-the-gateway`, ADR-210), shared, not copied.
* The changed-row limit is checked per log transaction, also inside a batch; the one over it is named like a failing
  one.
* A data error commits the ones before it, and the reference records the failing transaction as a dead letter, which
  every subscriber repeats, so the position moves past it on every database (as GH-108 built it (gap review of GH-111, maintainer, 2026-12-23: "confirm all")).
* The batch statistics are recorded with the apply run (the run's repository records them; one repository per
  aggregate) and measured in `sgc.buffer.apply.*`, tags in lower case.
* **Contract of the session kept for the leader's term (ADR-52, after the reference project's GH-273):**
  * *Precondition:* the instance leads the instance group in term `t` and holds the database's apply session and its
    applied position, read in term `t`.
  * *Invariant:* a run uses the held session and position only while the term is still `t` and the last run on it
    succeeded; otherwise it closes the session, opens a new one, and reads the position from the database. The fence
    of every batch's commit still checks the term, so a held copy never decides alone.
  * *Interruptions:* the term ends mid-run: the next commit is refused by the fence, the session is closed, and
    nothing is recorded; the connection is lost between runs: the next run fails once, reads everything again, and
    retries the batch; a restart: nothing is held, so the first run reads everything. An instance that no longer
    leads keeps its idle session until it leads again in a later term, which closes it, or until it stops.
  * *Evidence:* `keeps-its-session-for-the-leaders-term` shows one session through three runs and a new one after
    the DBA ends it; a term change cannot be staged in the shared test context without fencing its running apply, so
    `BufferedBatchApplierUseCaseTest` proves the new term, the failed and fenced runs, and one commit per later write.
* **Security:** the operations document (a redacted reason, never values, in the statistics); no new threat.

## Dependencies

* `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`
* `buffer-asynchronous-writes-of-a-schema-in-the-gateway`

## Demo Slice (Rewind Bank)

200 asynchronous deposits into the buffered schema `transfers` reach `rewind-bank` in fewer commits than deposits, and a
deposit that violates a key becomes a dead letter while the others are applied. Deposits into the exclusive schema
`bank` reach `rewind-bank` and `rewind-bank-copy` once each, also after a failed commit, a stopped instance, or a former
leader's apply (maintainer, 2026-12-24: "confirm all").

## Acceptance Criteria

* Consecutive batchable log transactions are applied in one commit within the limits; the position moves once per
  batch, to the last committed member, with the fence check.
* A data error commits the members before it with no repeat and becomes a dead letter on the reference that every
  subscriber repeats; a conflict at a later member commits the ones before it and retries from it in the next run,
  counted in a metric.
* A log transaction that changes more rows than the changed-row limit is refused at apply like a failing one and named,
  also inside a batch; the members before it commit (gap review of GH-111, maintainer, 2026-12-23: "confirm all").
* A property test (as in `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`) keeps each transaction
  applied once and in order under batches, failures, conflicts, crashes, and leader changes.
* ADR-210 is `draft` with its unit tests.
* A metric shows the age of each schema's oldest unapplied entry, and a warning code with a mitigation is logged once
  it passes a configurable limit, so a stuck apply is seen before clients ask (cross-project PR handoff at the merge review of GH-108, maintainer, 2026-12-23: "confirm all").

## Tasks

- [x] Share the batched applier of the buffered apply with the transaction log's apply (GH-108).
- [x] Record and measure the batch statistics with the apply run (GH-108: `apply_batch` and `sgc.buffer.apply.*`).
- [x] Add the changed-row limit per log transaction, with its setting in the user guide.
- [x] Remove `@pending` from the four exactly-once scenarios with their glue, and promote
      `req~apply-each-transaction-exactly-once~1` to `draft`; a batch's record shares the commit of its work, so a crash
      leaves no applied transfer unrecorded.
- [x] Write the glue of the three new `buffered-batch-applier` scenarios, red first.
- [x] Keep the target's session and position for the whole term of the apply leader, refused at the next write after
      the term ends, and count the commits per synchronous write in a unit test (merge review of GH-100, from another
      gateway's handoff, maintainer, 2026-12-20: "confirm all").
- [x] Add the metric of the oldest unapplied entry's age and its warning, with the limit's setting in the user guide.
- [x] Fix the 8 Sonar findings left outside GH-108, among them the quoting of the change capture's publication name,
      which did not double an embedded quote (maintainer, 2026-12-23: "fix them in the next pr").
- [x] Run the product discovery review before committing a visible change.
- [x] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~apply-each-transaction-exactly-once~1
* req~apply-buffered-writes-in-batches~2
* dsn~batched-apply-isolates-a-failing-transaction~1

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| Consecutive batchable log transactions are applied in one commit within the limits; the position moves once per batch, to the last committed member, with the fence check | `PostgresqlLogApplierSessionTest.appliesEachMemberInASavepointWithItsSearchPathAndMovesThePositionInTheCommit`; `BufferedBatchApplierUseCaseTest` (24 tests, among them `keepsOneSessionForTheLeadersTermAndCommitsEachLaterWriteOnceWithoutReadingThePositionAgain` and `closesTheSessionOfAFencedRunAndEverySessionItHoldsWhenItCloses`); `scn~log-apply.exactly-once-applier-records-a-run-after-a-crash~1` (the recorded batches cover transfers 11 to 15 once, with no gap); the demo slice's `scn~log-apply.buffered-batch-applier-applies-many-transactions-in-one-commit~1` (`Slow`, 200 deposits, in the daily build); `scripts/local-ci.sh --affected` green in 8.6 min (1009 unit tests, 254 scenarios), coverage 92.3% of the 14 changed classes, Grype no vulnerabilities, Sonar 0 issues and 0 hotspots with the quality gate passed | Verified |
| A data error commits the members before it with no repeat and becomes a dead letter on the reference that every subscriber repeats; a conflict at a later member commits the ones before it and retries from it in the next run, counted in a metric | `scn~log-apply.buffered-batch-applier-dead-letters-a-failing-transaction~1`; the subscriber-applier feature (5 scenarios); `PostgresqlLogApplierSessionTest.aConflictStopsTheBatchAtItsMemberAndCommitsTheOnesBefore`, `aConflictAtTheFirstMemberCommitsNothing`; `MicrometerApplyMetricsTest.measuresEveryBatchByItsOutcomeAndCountsItsTransactionsAndConflicts` | Verified |
| A log transaction that changes more rows than the changed-row limit is refused at apply like a failing one and named, also inside a batch; the members before it commit | `scn~log-apply.buffered-batch-applier-refuses-a-transaction-over-the-changed-row-limit~1` (`E-PG-23`, SQLSTATE `54000`, deposits 44 and 45 applied); `PostgresqlLogApplierSessionTest.aTransactionOverTheChangedRowLimitIsRolledBackAndKeptAsADeadLetter`; `scn~domain-buffered-apply-batch_refuses-a-changed-row-limit-below-one~1` | Verified |
| A property test keeps each transaction applied once and in order under batches, failures, conflicts, crashes, and leader changes | `ExclusiveLogApplyPropertyTest` (passes, and since the halt fix of `BufferedWriteLogPositions.committedAfter` without a false `W-SGC-114`); the four exactly-once scenarios (`exactly-once-applier`, a failed commit, a stopped instance, a former leader, the recorded batches) | Verified |
| ADR-210 is `draft` with its unit tests | `dsn~batched-apply-isolates-a-failing-transaction~1` `Status: draft`, `Needs: impl, utest, itest`; the trace check passes with no defects | Verified |
| A metric shows the age of each schema's oldest unapplied entry, and a warning code with a mitigation is logged once it passes a configurable limit | `scn~log-apply.buffered-batch-applier-warns-of-an-old-unapplied-entry~1` (`sgc.buffer.apply.oldest-unapplied-age`, one `W-SGC-178` naming `transfers`, 0 once applied); the three scenarios of `dom~unapplied-entry-age-domain-service~1` (`E-SGC-179` for a limit that is not positive); `MicrometerApplyMetricsTest.reportsTheAgeOfEachSchemasOldestUnappliedTransactionInSeconds`; `ObjectStorageLoggedAsynchronousWritesTest.namesWhenTheInstanceGroupAcceptedTheOldestTransactionItsReferenceHasNotApplied` | Verified |

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, this changeset, ADR-210, the changesets of GH-70 and GH-108, `doc/design/open_issues.md`
(empty), the requirements `apply-each-transaction-exactly-once` and `apply-buffered-writes-in-batches` with their
scenarios, the log apply code (`BufferedBatchApplierUseCase`, `BufferedApplyBatch`, `PostgresqlLogApplier`,
`MicrometerApplyMetrics`), the backlog issues `keep-a-dead-letter-log-of-the-transaction-logs-apply` and
`replay-the-transaction-log-onto-a-new-database`, and the reference project's plan and its GH-273 (the apply's round
trips per run).

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | Each criterion has a scenario: three new ones in `buffered-batch-applier` (`req~apply-buffered-writes-in-batches~2`, now a trace target), and the four exactly-once scenarios rewritten for Rewind Bank's exclusive schema, to lose `@pending` with their glue (maintainer, 2026-12-23: "confirm all") | |
| trace-targets-exist | REQUIRED | PASS | Both targets exist; ADR-210 is `draft` | |
| dependencies-done | REQUIRED | PASS | GH-70 and GH-108 are merged | |
| open-questions-resolved | REQUIRED | PASS | No open issue; the data error follows GH-108's dead letter (gap review, maintainer, 2026-12-23) | |
| scope-stays-in-bounds | FLAG | PASS | Narrowed to four additions by the gap review | |
| failure-paths-tested | FLAG | PASS | Data error, conflict, over-limit transaction, lost term, and crash each have a criterion | |
| scales-without-architecture-change | FLAG | PASS | The held session is fenced by the leader's term; the age metric is read from the log every instance shares (ADR-52) | |
| events-stay-the-source-of-truth | FLAG | PASS | The log stays the only source | |
| built-as-the-gateways-own-client | FLAG | PASS | Runs, batches, and dead letters are recorded and replayable | |
| contract-derived-before-code | FLAG | PASS | The session kept for the leader's term has its precondition, invariant, and interruption points in the Design | |
