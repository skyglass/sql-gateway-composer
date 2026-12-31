# Keep Events as the Only Source of Truth

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Enforce strict event sourcing: the event table is append-only in the database itself, every state can be rebuilt by replaying, also up to a past time, and a state that differs from its events is found and repaired.

## Design (proposed, to be confirmed with the maintainer)

* The generated DDL adds a trigger refusing `UPDATE`, `DELETE`, and `TRUNCATE` on each event table (ADR-76), with an error code in its message.
* The repository gets `replay(id)`, `replay(id, upTo Instant)`, `rebuildAll()`, and `verify()`: replay builds the state in memory from events; `rebuildAll` rewrites the state table (a new validity history) in one transaction; `verify` compares the stored state with a replay and names the differing fields.
* Analysts read the state as of `t` with `WHERE valid @> t`, and a test proves it equals `replay(id, t)`.

## Dependencies

* `save-and-load-an-aggregate-with-a-generated-repository`

## Demo Slice (Rewind Bank)

`@integration`: `show-a-balance-as-it-was` by SQL and by replay passes.

## Acceptance Criteria

* The scenarios of `event-history-guard`, `state-rebuilder`, and `aggregate-state-reader` pass.
* The demo slice works at its test level, and its scenarios are no longer `@pending`.

## Tasks

- [ ] Add the trigger, `replay`, `rebuildAll`, `verify`.
- [ ] Write the tests; promote ADR-76 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~keep-events-as-the-only-source-of-truth~1
* req~query-aggregate-state-with-sql~1
* dsn~append-only-event-log-enforced-by-object-storage~1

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
