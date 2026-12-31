# Route Reads of the PostgreSQL Wire Protocol to Subscribers

**Milestone:** after OS-1

## Goal

A client that keeps PostgreSQL's own driver reads from a caught-up subscriber as an `sgc-jdbc` client does, with the
same read floor, boundary, and accepted lag (maintainer, 2026-12-27: "confirm all", gap review of GH-117).

## Design (proposed, to be confirmed with the maintainer)

* A wire-protocol session is a relay to one database connection, with its named prepared statements, portals,
  settings, and temporary tables. A read moved to a subscriber needs a second connection with the same state: the
  named statements prepared there again from their text, the tracked settings set the same, and a session with a
  temporary table or an open portal kept on the reference.
* The read boundary goes to the client as a `ParameterStatus`, which PostgreSQL's driver keeps for the application.
* The router of `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo` decides, as for `sgc-jdbc`.

## Dependencies

* `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`

## Acceptance Criteria

* A prepared read of PostgreSQL's own driver runs on a caught-up subscriber with the session's settings, and its
  boundary is a `ParameterStatus`.
* A session with a temporary table or an open portal reads from the reference.

## Trace Targets

* `req~route-reads-to-subscribers-and-writes-to-the-reference~1` and `dsn~read-write-routing~1`.

## Tasks

- [ ] Prepare named statements again on the subscriber, and mirror the tracked settings.
- [ ] Send the read boundary as a `ParameterStatus`.
