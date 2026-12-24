# GH-113 Keep a Dead-Letter Log of the Transaction Log's Apply

**Milestone:** OS-1

## Goal

Let the apply move past a log transaction the reference refused, instead of halting until an administrator skips it,
by recording the exclusion durably, so the rest of its batch commits again and every database skips the same
transaction (after the reference project's next issue, maintainer, 2026-12-14).

## Design (proposed, to be confirmed with the maintainer)

* **What exists (GH-108, GH-111):** a data error on the reference rolls back only its transaction's savepoint and keeps
  it in the apply schema's `dead_letter` table, the rest of its batch commits, and a database that follows the
  reference applies or discards each transaction as the reference's recorded outcome says. This issue makes that
  decision last however far a follower is behind, keeps a follower from deciding on its own, and adds the retention and
  the retry (gap review of GH-113, maintainer, 2026-12-24: "confirm all").
* **The exclusions outlive the outcome window (G1, as the reference project's state machine keeps its skipped
  transactions):** the instance group's state keeps, per log, the positions the reference dead-lettered, in its
  snapshot too, removed only by the retention. A follower treats every position up to the reference's applied
  position as applied unless it is excluded, so a subscriber that was down while more than the 100,000 kept outcomes
  were applied still catches up, and a busy schema never pushes out a quiet schema's decisions.
* **A follower never decides on its own (G2):** on a database that follows its reference, a data error the reference
  did not have halts that database's apply of the schema at that position, with a warning code and its mitigation,
  instead of a dead letter of its own, so the databases never silently differ (ADR-80, ADR-115). It tries the
  transaction again in every apply period, warns once per position, and applies on in log order by itself once the
  copy is repaired; no halt state and no resume command in OS-1 (maintainer, 2026-12-24: "confirm a"), and an
  administrator's resume stays with `dead-letter-a-replicated-transaction-and-park-its-key`.
* **Only data errors become dead letters (A2):** an outage, an outdated fence, or any other error class never does,
  and a run that cannot keep its dead letter stops as transient. A dead letter is stored only if absent, so a repeat
  keeps one, and each one is signalled by the warning and a metric tagged by reference and error code.
* **Retry by appending (G4):** `RETRY GATEWAY DEAD LETTER '<transaction ID>'` appends the dead letter's writes as a new
  transaction at the end of the log, under an idempotency key derived from the dead letter's ID, so a second retry adds
  nothing and every database applies the retry in log order like any other transaction.
* **Retention and alert (A3):** a dead letter, the buffered dead letters of GH-70 included, and its kept exclusion are
  deleted after a retention (default 7 days); a gauge counts the ones older than an alert age (default 3 days), to
  alert on above 0, and an alert age not shorter than the retention is refused at start.
* **Contract of a follower's halt (G2):**
  * *Precondition:* the database follows the schema's reference, and the reference applied the transaction at
    position p.
  * *Postcondition:* the follower's position stays at p - 1, no row of p is kept, no dead letter of its own is
    recorded, and the warning names the database, the schema, p, and the SQLSTATE; the other databases go on.
  * *Invariant:* a follower's applied position never passes a transaction the reference applied and it did not.
  * *Interruption:* a crash after the rollback and before the warning halts at p again at the next run, which warns
    once more; every later run tries p again and warns no more until the follower got past p.
* **Contract of a retry (G4):**
  * *Precondition:* the transaction is a dead letter of the reference, and its key derived for the retry is not in
    the log.
  * *Postcondition:* one new log transaction holds the dead letter's writes under that key, and the answer names its
    ID; the dead letter itself is unchanged, and its outcome names the retry.
  * *Interruption:* a crash after the append and before the answer leaves the retry in the log; the administrator's
    second retry finds the key and answers the same ID, so the writes are never appended twice. A lost answer never
    means the retry did not happen.
* **Security of a retry:** the retry is a write into the schema, so it is admitted like the client's own write: only a
  login that may write the exclusive schema (a member of a writer role, ADR-214) may retry, the database checks its
  grants, and the retry's writes then run under the owner role like every applied transaction; a login that may not
  write the schema gets the same refusal as for a direct write, and every retry is logged with the login that ran it.
* Until phase 3 the dead letters are plain tables; then they move onto an aggregate (ADR-77).
* **Security:** the operations document. The buffered dead letters of GH-70 keep PostgreSQL's message and the writes
  with their values, because a retry needs them after the write log's retention removed the batch; this log's dead
  letters share that table and its reasoning (plan review of GH-70, maintainer, 2026-12-16).
* **Moved to `dead-letter-a-replicated-transaction-and-park-its-key`:** the halt tables
  (`sgc.gateway.journal.apply.halt-tables`) and the halt of only the failing client's query on one database (A1 and
  A2 of the reference project's handoff, maintainer, 2026-12-17), with its pending `data-error-policy-applier`
  scenarios; OS-1 needs only G2's halt of a follower.

## Out of Scope

* The stage times of `SHOW GATEWAY OUTCOME` moved to `view-the-log-status-and-apply-history`, which keeps each
  database's applied position and time in the instance group (maintainer, 2026-12-24: "confirm c").

## Dependencies

* `batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction`

## Demo Slice (Rewind Bank)

A deposit that violates a key on the reference becomes a dead letter; the deposits after it reach the reference and
the subscriber, and both skip the same deposit.

## Acceptance Criteria

* A transaction the reference refuses with a data error is a dead letter, the deposits after it commit, and every
  database skips it.
* A subscriber that was down while more transactions were applied than the outcomes the instance group keeps catches
  up, skips the same dead letters, and applies everything else; the exclusions survive a restart from the snapshot (G1).
* A subscriber that fails a transaction the reference applied halts its apply of the schema at that position with a
  warning code and its mitigation, keeps no dead letter of its own, tries it again in every apply period, and applies
  on from it once the copy is repaired (G2).
* An outage or an outdated fence never makes a dead letter; a repeated dead letter is kept once (A2).
* `RETRY GATEWAY DEAD LETTER` applies a repaired dead letter's writes once on every database, in log order; a second
  retry adds nothing (G4).
* Dead letters older than the retention are deleted with their exclusions, the overdue gauge counts those past the
  alert age, and a start with an alert age not shorter than the retention is refused (A3).

## Tasks

- [x] Specify the dead letter and its exclusion; write the scenarios.
- [x] Keep the reference's exclusions per log in the instance group's state and snapshot, and follow them on every
      database.
- [x] Halt a follower at a failure the reference did not have, and apply on once the copy is repaired.
- [x] Retry a dead letter by appending its writes.
- [x] Delete dead letters after the retention.
- [x] Run the product discovery review before committing a visible change.
- [x] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~apply-each-transaction-exactly-once~1 (A2, the first criterion)
* req~replicate-replicable-schemas-to-subscribers~1 (G1, G2)
* req~retry-a-dead-letter-of-the-transaction-log~1 (G4)
* req~delete-dead-letters-after-their-retention~1 (A3)

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| A transaction the reference refuses with a data error is a dead letter, the deposits after it commit, and every database skips it | `scn~log-apply.buffered-batch-applier-dead-letters-a-failing-transaction~1`; `scn~replication.subscriber-applier-applies-the-log-to-every-database-of-an-exclusive-schema~1`; `PostgresqlLogApplierIT.keepsAFailingTransactionAsADeadLetter` (9 of 9) | Verified |
| A subscriber that was down past the kept outcomes catches up, skips the same dead letters, and applies everything else; the exclusions survive a restart from the snapshot (G1) | `scn~replication.subscriber-applier-catches-up-past-the-kept-outcomes~1` (five transfers, a restart from the snapshot); `BufferedBatchApplierUseCaseTest.aFollowerDecidesByTheReferencesExclusionsAloneOnceTheOutcomesAreForgotten`; `BufferedWriteLogPositionsTest.keepsTheReferencesExclusionsBeyondTheKeptOutcomesAndInItsSnapshot` (snapshot format 11) | Verified |
| A subscriber that fails a transaction the reference applied halts at that position with a warning code and its mitigation, keeps no dead letter of its own, tries it again every apply period, and applies on once repaired (G2) | `scn~replication.subscriber-applier-halts-a-database-at-a-failure-the-reference-did-not-have~1` (one `W-SGC-180`, no dead letter on the copy); `scn~replication.subscriber-applier-resumes-a-halted-database~1`; the subscriber-applier feature, 8 of 8 | Verified |
| An outage or an outdated fence never makes a dead letter; a repeated dead letter is kept once (A2) | `scn~log-apply.exactly-once-applier-makes-no-dead-letter-of-an-outage~1` (both causes: the database does not answer, a former leader's apply); `scn~log-apply.exactly-once-applier-keeps-a-repeated-dead-letter-once~1`; the exactly-once feature, 7 of 7 | Verified |
| `RETRY GATEWAY DEAD LETTER` applies a repaired dead letter's writes once on every database, in log order; a second retry adds nothing (G4) | the four scenarios of `dead-letter-retrier` (`scn~log-apply.dead-letter-retrier-applies-a-repaired-dead-letter-once-on-every-database~1`, `-adds-nothing-on-a-second-retry~1`, `-keeps-a-failed-retry-as-a-dead-letter-of-its-own~1`, `-refuses-a-login-that-may-not-write-the-schema~1`); `DeadLetterRetrierUseCaseTest`; `ReplicatedWritePinnerUseCaseTest.admitsARetrysWritesAsTheAdministratorsOwnAndAppendsThemUnderItsKey`; `AntlrGatewayStatementParserTest.recognizesTheRetryOfADeadLetter` | Verified |
| Dead letters older than the retention are deleted with their exclusions, the overdue gauge counts those past the alert age, and a start with an alert age not shorter than the retention is refused (A3) | the three scenarios of `dead-letter-purger` (`scn~log-apply.dead-letter-purger-deletes-a-dead-letter-older-than-the-retention~1`, `-counts-the-dead-letters-past-the-alert-age~1`, `-refuses-an-alert-age-not-shorter-than-the-retention~1`, `E-SGC-183`); `DeadLetterPurgerUseCaseTest`; `DeadLetterPurgeJobTest`; `BufferedWriteLogPositionsTest.forgetsAnExclusionOnlyOnceEveryDatabaseAppliedPastIt`; `PostgresqlLogApplierIT` (delete and count) | Verified |

Checks: `scripts/local-ci.sh --affected` ran once (9.4 min) and stopped at one Cucumber error of 267, an existing race of the grant
read interval; after the fix, the recheck passed: 1023 unit tests, every non-`Slow` integration test of the three modules,
267 Cucumber scenarios; the unit coverage of the 23 changed classes is 91.4% (gate 90%); Grype found no vulnerability;
Sonar's 15 findings of the pull request's code are fixed, and its last analysis has 0 open issues and 0 hotspots.

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, `PLAN.md`, `doc/design/open_issues.md`, `doc/design/resolved_issues.md`, this changeset,
`dead-letter-a-replicated-transaction-and-park-its-key`, the changeset of GH-111, `BufferedBatchApplierUseCase`,
`PostgresqlLogApplier`, `BufferedWriteLogPositions`, `InstanceGroupDeadLetters`, `BufferedDeadLetter`, the scenarios of
`subscriber-applier`, `data-error-policy-applier`, `exactly-once-applier`, and `asynchronous-outcome-reporter`, the user
guide's apply and outcome sections, and the reference project's dead-letter log and its pass over every exclusion.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | every criterion maps to a trace target: the two new requirements carry the retry and the retention | |
| trace-targets-exist | REQUIRED | PASS | the two new requirements exist as `proposed` with `@pending` scenarios and their use cases | |
| dependencies-done | REQUIRED | PASS | GH-111 is merged | |
| open-questions-resolved | REQUIRED | PASS | `open_issues.md` is empty; the gap review's six findings are confirmed (2026-12-24) | |
| scope-stays-in-bounds | FLAG | PASS | the halt tables and the per-client halt moved to `dead-letter-a-replicated-transaction-and-park-its-key` | |
| failure-paths-tested | FLAG | PASS | each criterion names its failure: a follower far behind, a follower's own failure, an outage, a fence, a repeated retry | |
| scales-without-architecture-change | FLAG | PASS | the exclusions live in the instance group's replicated state and snapshot, never in one instance's memory (ADR-52) | |
| events-stay-the-source-of-truth | FLAG | PASS | the exclusion is decided once on the reference and recorded in the log's state; a retry is a new log transaction | |
| built-as-the-gateways-own-client | FLAG | PASS | dead letters stay plain tables until phase 3 (ADR-77) | |
| contract-derived-before-code | FLAG | PASS | the design holds the contracts of the follower's halt and the retry, with their interruption points | |
| quality-goals-reachable | FLAG | N/A | OS-1 issue | |
