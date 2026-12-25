# Read a Replicable Schema's Transaction Log from a Position

**Milestone:** OS-1

## Goal

Let a client subscribe to a replicable schema's transaction log from a position and receive every later entry once, in
log order, with its position, its acceptance time, its transaction ID, its idempotency key, and its statements with
their filled parameters, so event handlers of the client library follow the log instead of polling tables
(cross-project handoff, maintainer, 2026-12-25: "confirm all, 060 in OS-1").

## Design (proposed, to be confirmed with the maintainer)

* **A subscription from a position:** a client of the gateway's protocol asks for the entries of one schema after a
  position, and the gateway streams them in log order, from the per-log objects and then from the entries not yet
  compacted, with backpressure; the client keeps its own position.
* **Each entry as it was accepted:** the position, the acceptance time in microseconds, the transaction ID, the
  idempotency key, the `search_path`, and each statement with its parameters, the gateway's pinned values filled from
  the stored acceptance time, the same for every reader (ADR-214). A dead letter of the reference is marked with its
  SQLSTATE, so a reader skips what no database applied.
* **Authorization by the database (ADR-58):** reading the log goes around the database's own checks of each statement,
  so the gateway lets a login read a schema's log only when the database grants it `SELECT` on every table of the
  schema, checked at the subscription and again when the grants change; a refusal has an error code with its
  mitigation.
* **The chain checked by the reader:** each entry carries its chained checksum (ADR-80), so a client can see a gap or
  a changed entry.
* **Security:** the exposure of the log to a reader is recorded as a threat with this decision
  (`maintain-security-requirements`).

## Scope

* The subscription in the gateway's protocol, the reader from the kept log, the authorization check, and the client
  side in the JDBC driver's protocol module.

## Out of Scope

* Consumer groups, segment claims, processed marks, and the translation of entries into domain events, which the
  client library owns (`group-event-handlers-into-consumer-groups`, `apply-every-event-once-per-handler`).
* The rows a statement changed; an entry gives the statements as accepted.

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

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

- [ ] Write the requirement and its scenarios, `@pending`, and the design of the subscription in the gateway's
      protocol (`design-rest-endpoint` is not needed; the protocol's own document is).
- [ ] Implement the reader, the authorization check, and the client side; red glue first.
- [ ] Prove the two-instance reconnect in an integration test, and document the subscription in the user guide.
