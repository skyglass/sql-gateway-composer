# Serve Many Sessions with Few Database Connections

**Milestone:** OS-1

## Goal

Serve many client sessions in parallel with few database connections, pooled per login identity, with token logins transparent.

## Design (proposed, to be confirmed with the maintainer)

* `ConnectionPool` per login identity in `intake`, opened with that identity's own login (ADR-85); reuse between transactions with `DISCARD ALL`; pinned sessions keep their connection.
* Sessions on virtual threads with bounded pools and an accept queue (ADR-86); pool waits, sizes, and resets are metrics.
* PostgreSQL checks a token only at login, so a pooled connection of a token login is never reused after its token
  expires, and a refused admission closes the pool of that identity (ADR-169, P1, maintainer, 2026-12-10).

## Dependencies

* `log-in-with-an-openid-token-through-the-postgresql-protocol`

## Demo Slice (Rewind Bank)

Many `bank-app` sessions share a few connections of role `bank_app`.

## Acceptance Criteria

* The scenarios of `connection-pooler` pass.
* A pooled connection of a token login is not reused after its token expires, and a client refused at admission loses
  its pool (ADR-169).
* A session that gets another pooled connection after `DISCARD ALL` gets back its `search_path`, role, the settings it
  `SET`, and its prepared statements before its next statement runs; a scenario prepares a statement, waits idle, and
  runs it on another connection (article review, maintainer, 2026-12-24: "confirm all").
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the pools and the pinning rules.
- [ ] Promote ADR-85 and ADR-86 to `draft`.
- [ ] Update ADR-181's sizing and the user guide's row of `sgc.gateway.protocol.max-sessions`: with pooled
      connections a session no longer holds a database connection of its own, so the limit is sized by the pools, not
      by `max_connections` (P3, maintainer, 2026-12-10).
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~serve-many-sessions-with-few-database-connections~1
* dsn~connections-pooled-per-identity~1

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
