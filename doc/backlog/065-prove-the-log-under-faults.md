# Prove the Log under Faults

**Milestone:** OS-1

## Goal

Show that the gateway's log loses no acknowledged write and applies none twice when its parts fail, so a team can
trust the gateway, the object storage, and the database as a distributed database without a message broker
(ADR-216, maintainer, 2026-12-27: "confirm").

## Design (proposed, to be confirmed with the maintainer)

* **A fault-injection suite, tagged `Slow`:** three gateway instances, the shared PostgreSQL, and the object storage
  run a steady load of keyed asynchronous writes to Rewind Bank's exclusive schema while a controller injects one fault
  at a time, at random moments:
  * an instance is killed, also the leader, and restarted;
  * the network between instances is partitioned, and healed;
  * object storage refuses or delays writes, and loses an object written but not yet indexed;
  * a database is stopped during an apply, between its commit and the report of its applied position;
  * the clock of one instance jumps.
* **What it checks after every run:** every acknowledged write is in the log once, in one order every peer reads the
  same, with an unbroken checksum chain; every database holds the reference's rows at its applied position; a resent
  write with its key adds nothing; nothing unacknowledged appears; and every refusal or dead letter names its cause.
* **Property tests of the apply:** random sequences of entries, drops, redeliveries, restarts, and foreign or
  out-of-order positions leave every database at a position the log has, with the reference's rows.
* Each run prints its seed, so a failing schedule is replayed exactly.

## Scope

* The write path and the apply of an exclusive replicable virtual schema, with three instances.

## Out of Scope

* Faults of the captured schema's capture, which follow with `replicate-a-replicable-schema-to-a-subscriber-database`.

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

* The suite runs each fault of the design at least a hundred times in the daily build, and every check passes.
* A failing schedule is replayed from its seed and fails the same way.
* The property tests of the apply pass for ten thousand generated sequences.
* The user guide states which faults are proven and what a client sees during each.

## Trace Targets

* `dsn~one-source-of-truth-per-replicable-schema~1` (ADR-216) and `dsn~transaction-log-in-object-storage~1`, with
  `itest` evidence.

## Tasks

- [ ] Write the fault controller and the checks, with a seed per run.
- [ ] Write the property tests of the apply.
- [ ] Fix every lost, doubled, or reordered write the suite finds, each with its own regression test.
- [ ] Document the proven faults in the user guide.
