# Query with Raw SQL in a Domain Repository

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Let a client application read with raw SQL in its domain repositories, with generated implementations that bind parameters and map rows.

## Design (proposed, to be confirmed with the maintainer)

* A repository interface declares query methods with `@SqlQuery("SELECT ...")` and named parameters; the composer generates the implementation, run read-only, mapping rows to records (ADR-83).
* A parameter on the validity period gives the state as of a time.

## Dependencies

* `save-and-load-an-aggregate-with-a-generated-repository`

## Demo Slice (Rewind Bank)

`AccountRepository.findByOwner(owner)` runs raw SQL.

## Acceptance Criteria

* The scenarios of `repository-query-runner` pass.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the query generation and its tests.
- [ ] Promote ADR-83 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~query-with-raw-sql-in-a-domain-repository~1
* dsn~repositories-read-with-raw-sql~1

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
