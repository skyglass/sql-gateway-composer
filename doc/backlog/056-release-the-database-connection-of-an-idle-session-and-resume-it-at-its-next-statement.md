# Release the Database Connection of an Idle Session and Resume It at Its Next Statement

**Milestone:** OS-2

## Goal

Every client session holds its own PostgreSQL connection for its whole life (`sgc.gateway.protocol.max-sessions`), so
clients that wait for minutes between statements use up `max_connections` while doing nothing. An idle session gives
its connection back and gets a new one, with its own login and its state, at its next statement, so many more sessions
share the database's connections (article review, maintainer, 2026-12-24: "confirm").

## Design (proposed, to be confirmed with the maintainer)

* A session releases its connection after `sgc.gateway.protocol.idle-release-after` when it is outside a transaction
  and holds no state bound to the connection: no temporary table, session advisory lock, `LISTEN`, or cursor
  `WITH HOLD`; a session that holds one keeps its connection.
* At its next statement it connects again with its own login (a token login renewed from Keycloak when needed), and
  the gateway restores what it tracked: `search_path`, the role, the settings the client `SET`, and its prepared
  statements, prepared again before the statement runs.
* A decision of its own starts as a `proposed` ADR: which session state is tracked, and what is refused instead of
  silently lost.

## Scope

* The release and the resume for PostgreSQL's protocol and the gateway's own protocol.
* A gauge of released sessions and a timer of the resume, in the user guide.

## Out of Scope

* Sharing one connection between different logins: each database connection keeps one client's own login (ADR-58).

## Dependencies

* `define-and-prove-the-products-quality-goals-on-load-profiles`

## Acceptance Criteria

* An idle session outside a transaction releases its connection and answers its next statement with the same
  `search_path`, role, settings, and prepared statements; a scenario shows the database's connection count fall and
  the next statement answered.
* A session with a temporary table, a session advisory lock, `LISTEN`, or a held cursor keeps its connection.
* A session whose login can no longer connect at its resume is refused with an error code and its mitigation, never
  answered with another login.
* A benchmark measures the resume time and the connections saved on a load profile of
  `define-and-prove-the-products-quality-goals-on-load-profiles`.

## Tasks

- [ ] Write the proposed ADR of the tracked session state.
- [ ] Release and resume a session's connection, with the setting in the user guide.
- [ ] Write the scenarios and the benchmark.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* none yet; the proposed ADR of this issue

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
| contract-derived-before-code | FLAG | PENDING | | |
| quality-goals-reachable | FLAG | PENDING | | |
