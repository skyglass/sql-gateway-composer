# Decide a Write Right After Its Grant from the New Grant

**Milestone:** OS-1

## Goal

A write a client sends right after the DBA granted its role the privilege is decided from the new grant, never refused
with `E-SGC-122` by an older state, also under load and with several instances (ADR-52, ADR-146) (maintainer,
2026-12-25: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **The rules (ADR-215, `dsn~refuse-only-on-grants-read-after-arrival~1`, maintainer, 2026-12-27: "confirm"):** a
  write is refused only on grants read after it arrived; PostgreSQL's own privilege functions decide every accepted
  write at apply, for the client's role in the apply transaction; and the instance group keeps only the newest
  snapshot per schema.
* **What was seen:** in three of five full acceptance runs of GH-115 under load, and once in GH-113, one scenario of
  `buffered-batch-applier` was refused with `E-SGC-122` right after its Background recreated the teller's grants.
* **Where the current code predicts from before the write:** a refused write joins a read already running
  (`GrantSnapshotRefresherUseCase.decideAgain`); within `snapshot-min-interval` the snapshot's refusal stands
  (`FreshGrantReads.mayRead`); and `recordGrants` does not compare read times, so an older read, or the leader's
  refresh, can replace a newer snapshot. Which of the three caused the refusal is found first, in a focused test.

## Scope

* The decision of a refused asynchronous write from the grants (`GrantSnapshotRefresherUseCase`, `FreshGrantReads`,
  the recorded snapshots) and its tests.

## Out of Scope

* The grant snapshot's intervals and their defaults.

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

* A scenario grants the privilege and sends the write at once, a hundred times under load, and none is refused.
* An integration test with two instances shows that an older snapshot never replaces a newer one on either instance.
* A scenario revokes the privilege and sends the write within `snapshot-max-age`: the write is accepted, and its
  apply ends in a dead letter with PostgreSQL's refusal, its rows unchanged.
* ADR-215 is promoted to `draft` with its evidence.

## Trace Targets

* `dsn~refuse-only-on-grants-read-after-arrival~1` (ADR-215), `dom~fresh-grant-reads~1`, and
  `dsn~grant-snapshot-as-events~1`, with the scenarios of the write right after its grant and right after its revoke.

## Tasks

- [ ] Reproduce the refusal in a focused test, and find which of the three places caused it.
- [ ] Write the scenarios, `@pending`, then the fix; red first.
- [ ] Decide each accepted write at apply by PostgreSQL's privilege functions for the client's role.
- [ ] Keep only the newest snapshot per schema, and prove two instances in an integration test.
- [ ] Promote ADR-215 with its evidence.
