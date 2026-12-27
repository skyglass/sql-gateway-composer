# Read a Replicable Schema's Transaction Log from a Position

**Milestone:** OS-1

## Goal

Let a client subscribe to a replicable schema's transaction log from a position and receive every later entry once, in
log order, with its position, its acceptance time, its transaction ID, its idempotency key, and its statements with
their filled parameters, so event handlers of the client library follow the log instead of polling tables
(cross-project handoff, maintainer, 2026-12-25: "confirm all, 060 in OS-1").

## Design (proposed, to be confirmed with the maintainer)

* **A gateway command on PostgreSQL's protocol:** `READ GATEWAY LOG '<schema>' AFTER <position> LIMIT <count>
  [WAIT '<duration>']`, in the family of `SHOW GATEWAY OUTCOME` and `RETRY GATEWAY DEAD LETTER`, so any client and
  any driver reads it, the database's own included (maintainer, 2026-12-25: "confirm all"). It answers a batch of
  entries in log order, from the per-log objects and then from the entries not yet compacted; the client keeps its own
  position.
* **A wait for the next entry:** with `WAIT`, a read that finds no entry waits up to the duration for the next one the
  reference decides, so a handler needs no tight polling.
* **Only decided entries, with their outcome:** the reader serves entries up to the reference's applied position, each
  marked applied, or a dead letter with its SQLSTATE and its `retried_as`, so a handler never takes a refused write
  for a change.
* **The log's identity and its earliest position:** each entry names its log identity, and the answer gives the log's
  earliest position; a position of a dropped declaration's log is refused with an error code and its mitigation.
* **Each entry as it was accepted:** the position, the acceptance time in microseconds, the transaction ID, the
  idempotency key, the `search_path`, and each statement with its parameters, the gateway's pinned values filled from
  the stored acceptance time, the same for every reader (ADR-214). A dead letter of the reference is marked with its
  SQLSTATE, so a reader skips what no database applied.
* **Logged with the login:** every read is logged with the login that ran it, as the retry of a dead letter is.
* **Order across logs:** positions order one log only; the acceptance times rise strictly across every log of an
  instance group, so a client may merge several logs by them, without a transaction across schemas.
* **Schema changes:** a DDL statement of an exclusive schema is an entry of its log, so a reader sees a model version
  switch at its position.
* **Authorization by the database (ADR-58):** reading the log goes around the database's own checks of each statement,
  so the gateway lets a login read a schema's log only when the database grants it `SELECT` on every table of the
  schema, checked at the subscription and again when the grants change; a refusal has an error code with its
  mitigation.
* **The chain checked by the reader:** each entry carries its chained checksum (ADR-80), so a client can see a gap or
  a changed entry.
* **Security:** the exposure of the log to a reader is recorded as a threat with this decision
  (`maintain-security-requirements`).

## Scope

* The `READ GATEWAY LOG` command, the reader from the kept log with its wait, the outcome of each entry, the
  authorization check, and the read's log line.

## Out of Scope

* Consumer groups, segment claims, processed marks, and the translation of entries into domain events, which the
  client library owns (`group-event-handlers-into-consumer-groups`, `apply-every-event-once-per-handler`).
* The rows a statement changed; an entry gives the statements as accepted
  (`record-the-rows-each-applied-statement-changed`).

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

* A reader from position 0 sees every applied entry of Rewind Bank's `bank` once, in order, and its checksum chain
  verifies.
* A dead letter of the reference is read with its SQLSTATE and its `retried_as`, and no entry the reference has not
  decided is read.
* A reader waiting with `WAIT` is answered within one apply period of a commit.
* A position of a dropped declaration's log is refused with an error code and its mitigation, and every answer gives
  the log's identity and its earliest position.
* Every read is logged with its login.

* A client subscribed from a position receives every later entry of Rewind Bank's `bank` once, in log order, with
  its position, acceptance time, transaction ID, idempotency key, and statements with filled parameters, also for
  entries older than `sgc.gateway.buffer.retention`.
* A login without `SELECT` on a table of the schema is refused with an error code and its mitigation, and a login
  whose grant is revoked stops receiving entries.
* A subscriber that reconnects from its last position receives no entry twice and misses none, with two gateway
  instances (ADR-52).
* A changed per-log object stops the stream at its first position with an error code, never a partial history.

## Trace Targets

* A new requirement of the replication context, with its scenarios, `Status: proposed` until implemented.

## Tasks

- [ ] Write the requirement and its scenarios, `@pending`, and the grammar of `READ GATEWAY LOG` with its answer's
      columns.
- [ ] Implement the reader with its wait, the outcomes, the authorization check, and the read's log line; red glue
      first.
- [ ] Prove the two-instance reconnect in an integration test, and document the subscription in the user guide.
