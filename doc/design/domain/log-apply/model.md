# Log Apply Context Model

Bounded context of the `apply` module (spec capability `log-apply`).
Status: specified; the implementation follows in
`implement-apply-transaction-log-use-case` and
`implement-replay-transaction-log-use-case`. See the
[Context Map](../context_map.md) for its relationships.

## Purpose and Module API

Applies the transaction log to every registered PostgreSQL target in position
order, exactly once, the reference database first, and replays it onto
targets registered later from a baseline.

* Inbound: the apply scheduler of every instance (each apply period);
  `POST /api/v1/admin/targets` (role `SGC_GATEWAY_OPERATOR`, a design decision).
* Outbound: `TransactionLogApi.read` (conformist); the `LogApplier`
  dialect port to PostgreSQL (anticorruption layer).
* Module API for log operations: the state of every target.

## Aggregates, Entities, and Value Objects

* **APPLY_TARGET** (aggregate root): a registered target with its kind,
  baseline, state, and halt cause.
* **APPLY_RUN** (aggregate root): one apply attempt over a position range
  with its outcome; the authoritative record that the apply history is
  rebuilt from.
* **APPLY_POSITION** (entity in each PostgreSQL target): the applied position,
  written in the same PostgreSQL transaction as the applied work. The PostgreSQL
  `LogApplier` creates the table in `journal.apply.schema` (default
  `SGC_GATEWAY_APPLY`) and the target's row at position 0 on first use,
  skips a transaction at or before the stored position (exactly once), and
  sets the declared session values of the transaction's declaration version on
  the target connection; it pauses a target whose system-only value differs
  (`SESSION_SETTINGS_MISMATCH`) and reports any other difference.
* **Failure** (value object): failure category, error class, and redacted
  reason.
* **Buffered apply batch** (value object): consecutive asynchronous transactions of one buffered schema's write log,
  in log order, within the batch limits, applied in one PostgreSQL transaction with the applied position
  (`buffer-asynchronous-writes-of-a-schema-in-the-gateway`).
* **Buffered batch apply** (domain service, `dom~buffered-batch-apply~1`): decides what each transaction of a batch
  becomes: applied, skipped as a resend of an applied idempotency key, or a dead letter when PostgreSQL refuses it
  with a data error, rolled back to its own savepoint; a transient error (connection, serialization, deadlock) retries
  the whole batch and dead-letters nothing.
* **Buffered dead letter** (entity, a plain table in the reference database until phase 3): a transaction PostgreSQL
  refused at apply, with its ID, idempotency key, session, SQLSTATE, and redacted message, written in the batch's
  transaction; the client sees it as `W-SGC-97` on its next statement of the session.
* **Reference exclusion** (value object, in the instance group's replicated state and its snapshot): the position of a
  log transaction the reference dead-lettered, kept per log until the dead letter's retention; every follower skips it.
* **Follower halt** (value object): a database that follows its reference stops before a transaction it fails that the
  reference applied, with the position, the SQLSTATE, and a warning code; it keeps no dead letter of its own, tries
  the transaction again in every apply period, and applies on by itself once the copy is repaired.
* **Dead-letter retry** (command `RetryDeadLetter`, `RETRY GATEWAY DEAD LETTER '<transaction ID>'`): appends a dead
  letter's writes as a new log transaction under a key derived from the dead letter's ID, and answers its ID; a
  repeat answers the same ID.
* **Dead-letter retention** (policy): deletes a dead letter and its exclusion after `sgc.gateway.apply.dead-letter-retention`
  and counts those past `sgc.gateway.apply.dead-letter-alert-age` in `sgc.apply.dead-letters.overdue`.
* **Buffered apply position** (entity, a plain table in the reference database until phase 3): the last applied
  position of each buffered schema's log, written in the batch's transaction, so a new leader or a restart continues
  after it and applies each transaction once.
* **Buffered registration end** (value object, `dom~buffered-registration-end~1`): decides that a buffered schema's
  registration ends, once the apply login can no longer use the schema and its log is applied, and names it in
  `W-SGC-119`; the registration is a row of `sgc_gateway_schema` in the configuration database until phase 3.
* **Blocked table** and **Result fingerprint** (value objects, planned, a design decision, a design decision): a subscriber's table that waits
  for its repair, and the count and hash of what a transaction changes.

## Invariants

* Each target applies entries in position order, each log transaction
  exactly once: the applied position is stored in the target in the same
  transaction as the work (`req~apply-each-transaction-exactly-once~1`, `req~periodic-ordered-apply~1`).
* Subscribers never apply beyond the reference database's applied
  position (reference first, `req~apply-global-log-to-subscribers~1`).
* Only the apply master, the leader of the global-log group, applies a
  target; a worker whose position was changed by another is fenced and rolls
  back.
* A halted target applies nothing until the failing transaction is
  skipped; a skip applies to every target and replay.
* Replaying the same log from the same baseline gives the same table
  contents (replay equivalence, `req~replay-transaction-log~3`).
* The transaction log is the only writer of replicated tables
  (`req~journal-only-writer~1`).
* A batch of log transactions is one PostgreSQL transaction with the applied position: a data error rolls back only the
  failing transaction's savepoint, which becomes a dead letter, and the rest of the batch commits (ADR-210).
* The reference decides each transaction of an exclusive schema once: a database that follows it applies what the
  reference applied and skips what it dead-lettered, by the reference's exclusions kept in the instance group's state,
  however far behind it is; a follower's applied position never passes a transaction the reference applied and it did
  not (`req~replicate-replicable-schemas-to-subscribers~1`).
* A dead letter is retried only by a new log transaction at the end of the log, under a key derived from its ID, so a
  retry is applied once, in log order, on every database (`req~retry-a-dead-letter-of-the-transaction-log~1`).
* A dead letter and its exclusion are deleted only after the retention (`req~delete-dead-letters-after-their-retention~1`).
* A subscriber commits a transaction only when its result fingerprint, its row counts and checksum, equals the
  reference's; otherwise it rolls back and blocks the tables the transaction writes. A statement stored
  as rows applies its row changes or key set as stored, and its expected fingerprint comes with the entry.
* A blocked table takes no transaction until it is repaired from a snapshot of the reference at a known position and
  checksums prove it equal; transactions older than the snapshot skip it, and a later transaction that writes or reads
  it waits as a whole.


Business rules of the domain classes, each specified by its dom item:

* each log transaction is applied exactly once, in position order, with its applied position (`dom~apply-position~1`);
* a subscriber never applies beyond the reference (`dom~apply-target~1`);
* only the apply master applies a target, and a fenced worker rolls back (`dom~apply-target~1`);
* a halted target applies nothing until its transaction is skipped (`dom~apply-target~1`);
* a failed batch is applied again without the excluded transaction (`dom~apply-run~1`);
* a blocked table takes no transaction until it is proven equal (`dom~blocked-table~1`);
* a buffered registration ends only when the apply login cannot use its schema and its log is applied
  (`dom~buffered-registration-end~1`).

## Lifecycle

* Target: registered (`baseline ≤ head`) → `APPLYING` ⇄ retrying
  (`TRANSIENT`) → `HALTED` (`REJECTED`, `AUTHORIZATION`, or a data error
  under `HALT`) → `APPLYING` after a skip; `NEEDS_REBASELINE` → rebaseline
  → `APPLYING`.
* Apply run: started → `APPLIED`, `FAILED`, or `HALTED`.
* Table of a subscriber (planned): applying → `DIVERGED` and blocked (a differing result, or a check at a moment of
  a design decision) → repairing from a snapshot of the reference → applying again once checksums prove it equal.

## Domain Events

* Published: `LogTransactionsApplied`, `ApplyRunFailed`, `LogApplyHalted`,
  `ReplayTargetRegistered`.
* Consumed: none; the scheduler reads the log at every period instead of
  waiting for events, so a new entry or a skip entry takes effect at the next period.

## Commands

Every command of the context's EventStorming diagrams, with the actor that issues it, the aggregate
it changes, the published events it leads to, and the failures it ends in.
`CommandArchitectureTest` keeps this table, the diagrams in [use cases](use_cases.md), the
[actors](../actors.md), the published events, and the code the same.

| Command | Issued by | Use case | Aggregate | Events | Fails with |
|---|---|---|---|---|---|
| `ApplyTransactionLog` | Service instance | `periodic-log-applier` | `APPLY_TARGET` | `LogTransactionsApplied`, `ApplyRunFailed`, `LogApplyHalted` | — |
| `RegisterReplayTarget` | Administrator | `transaction-log-replayer` | `APPLY_TARGET` | `ReplayTargetRegistered` | `InvalidBaseline`, `AccessDenied` |

## Policies

None yet: apply reacts to the transaction log's committed transactions inside the transaction log's state machine, not to a
published event; its event-driven reactions arrive with `implement-apply-transaction-log-use-case`.

## Code Mapping

`DomainModelSynchronizationArchitectureTest` compares this table with the code (ADR-18). The backlog issue that implements an element adds its row.

| Model element | Java type | Status | Attributes outside the type |
|---------------|-----------|--------|-----------------------------|
| BufferedApplyBatch | `net.skycomposer.sgc.gateway.logapply.domain.BufferedApplyBatch` | IMPLEMENTED | none |
| BufferedBatchApplyDomainService | `net.skycomposer.sgc.gateway.logapply.domain.BufferedBatchApplyDomainService` | PLANNED | stateless |
| BufferedDeadLetter | `net.skycomposer.sgc.gateway.logapply.domain.BufferedDeadLetter` | IMPLEMENTED | its row in the reference database |
| UnappliedEntryAgeDomainService | `net.skycomposer.sgc.gateway.logapply.domain.UnappliedEntryAgeDomainService` | IMPLEMENTED | the schemas it warned of, in the leader's memory; the acceptance time of each log transaction in the instance group |
| UnchangedWrite | `net.skycomposer.sgc.gateway.logapply.domain.UnchangedWrite` | IMPLEMENTED | its outcome in the apply schema's `apply_batch` and in the instance group |
| WriteDeadline | `net.skycomposer.sgc.gateway.logapply.domain.WriteDeadline` | IMPLEMENTED | the deadline in the batch's object; a passed one in the apply schema's `dead_letter` |
| BufferedRegistrationEnd | `net.skycomposer.sgc.gateway.logapply.domain.BufferedRegistrationEnd` | IMPLEMENTED | the registration's row in the configuration database |
| BufferedBatchApplierUseCase | `net.skycomposer.sgc.gateway.logapply.application.service.BufferedBatchApplierUseCase` | IMPLEMENTED | the applied position in the reference database |
| DeadLetterPurgerUseCase | `net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterPurgerUseCase` | IMPLEMENTED | the dead letters in each database's apply schema; the exclusions in the instance group |
| DeadLetterRetrierUseCase | `net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterRetrierUseCase` | IMPLEMENTED | the dead letter's writes in the reference's apply schema; the retry in the schema's transaction log |

## Specifications and Requirements

* Requirements and the scenarios that prove them: [feature](feature.md) (`feat~log-apply~1`).
* Use cases, actors, and their scenarios: [use cases](use_cases.md).
* Notes: `req~same-session-values-everywhere~2` is owned here for setting the declared session values on the target
  connection.

## Glossary, Entity Model, and Use Cases

* [Glossary](glossary.md): the ubiquitous language of this context.
* [Entity Model](entity_model_relationship.md): its ER diagram and entity
  attributes.
* [Use Cases](use_cases.md): its use cases with their EventStorming
  diagrams and specifications.
