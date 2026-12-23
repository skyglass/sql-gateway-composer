# Verify Every Replicated Transaction by a Chained Checksum

**Milestone:** OS-1

## Goal

Make the replicated event log tamper-evident: every journal entry carries a checksum chained to the previous one, and each subscriber verifies it from the rows it applied.

## Design (proposed, to be confirmed with the maintainer)

* `SqlDialect.canonicalRow` gives the canonical text of a row; `TransactionChecksum` is SHA-256 over the previous checksum and the transaction's canonical rows in key order (ADR-80).
* The subscriber computes the checksum in the apply transaction and stops at the first difference, with the entry and the differing rows; the reference and its clients are not affected.
* An unreachable subscriber does not delay saves; it catches up in order.
* **Phase 2 of the build order** (maintainer, 2026-12-09): no dependency on `detect-state-changes-by-a-hashdiff-of-each-state-row`, which come with event sourcing in phase 3; the checksum covers each transaction of the log and the rows it changed, without the state rows of event sourcing.
* **Any number of databases, in any zone, identical (maintainer, 2026-12-11):** the chained checksum proves that every
  database applied every transaction the same; two more checks prove the data itself is the same:
  * **The same canonical form for every engine (R2):** the canonical text of a value is defined by the domain type,
    not by the dialect, so a PostgreSQL reference and an object-storage subscriber compute the same checksum (amend
    ADR-80, whose canonical text is now the dialect's).
  * **Comparing the state, not only the transactions (R1):** each database computes a tree of hashes over its
    canonical rows by key range at a log position, and comparing the roots with the reference's finds a difference,
    such as a write that bypassed the log, in a few rounds without copying the data; a database that differs stops
    serving reads and is rebuilt.

## Dependencies

* `replicate-a-replicable-schema-to-a-subscriber-database`

## Demo Slice (Rewind Bank)

`@component`: `replicate-every-transaction` passes, with the direct write detected.

## Acceptance Criteria

* The scenarios of `transaction-checksum-verifier` pass.
* The demo slice works at its test level, and its scenarios are no longer `@pending`.
* A checksum difference on a database of an exclusive replicable virtual schema stops the apply to that database
  before its next transaction, by default, or repairs it from the transaction log when the schema chose `repair`
  (ADR-212); the schema's other databases go on.
* A tampered entry of the transaction log stops the database that finds it, and a rebuilt subscriber equals the
  reference by checksum (moved from `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`, planning audit of GH-108, maintainer, 2026-12-22: "confirm all").

## Tasks

- [ ] Write the canonical form, the checksum, and the verification.
- [ ] Promote ADR-80 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~verify-every-replicated-transaction-by-its-checksum~1
* dsn~chained-transaction-checksum~1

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
