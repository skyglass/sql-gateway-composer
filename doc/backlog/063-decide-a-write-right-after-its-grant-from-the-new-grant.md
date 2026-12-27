# Decide a Write Right After Its Grant from the New Grant

**Milestone:** OS-1

## Goal

A write a client sends right after the DBA granted its role the privilege is decided from the new grant, never refused
with `E-SGC-122` by an older state, also under load and with several instances (ADR-52, ADR-146) (maintainer,
2026-12-25: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **What was seen:** in three of five full acceptance runs of GH-115 under load, and once in GH-113, one scenario of
  `buffered-batch-applier` was refused with `E-SGC-122` ("lacks USAGE on schema transfers", "lacks INSERT on
  transfers.transfer") right after its Background recreated the teller's grants, each run in another scenario; waiting
  twice `sgc.gateway.authorization.snapshot-min-interval` before the write did not help.
* **What to find out first:**
  * whether the catalog read of a refused write can see an older state of the grants;
  * whether a leader's grant snapshot read before the grant, recorded after a fresh read, overrides the fresh read;
  * whether a refused write within `snapshot-min-interval` after the last read should wait for the next read instead
    of being refused.
* **The fix follows the cause:** a snapshot is never replaced by one read earlier (ordered by its read time), and a
  refused write is decided from a read that started after the write arrived.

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
* The cause is recorded in `doc/design/postgresql_database_issues.md` when it lies in PostgreSQL's catalog reads.

## Trace Targets

* `dom~fresh-grant-reads~1` and `dsn~grant-snapshot-as-events~1`, with the scenario of the refused write right
  after its grant.

## Tasks

- [ ] Reproduce the refusal in a focused test, and find which of the three causes it is.
- [ ] Write the scenario, `@pending`, then the fix; red first.
- [ ] Prove two instances in an integration test.
