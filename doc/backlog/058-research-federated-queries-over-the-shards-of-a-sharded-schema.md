# Research Federated Queries over the Shards of a Sharded Schema

**Milestone:** OS-3

## Goal

A sharded replicable virtual schema and a sharded exclusive replicable virtual schema
(`shard-a-replicable-virtual-schema-across-databases`) refuse every query and transaction that spans shards, so they fit
only schemas that never need a global question. Federated sharding keeps the physical shards for scale and adds, on an
explicit request, a logical federation that composes the shards under one query interface. This research issue finds
how the gateway could offer such a federated query by request without weakening a shard's isolation, and proposes the
design, its limits, and its cost (maintainer, 2026-12-24).

## Design (proposed, to be confirmed with the maintainer)

* **Only by request:** a federated query is never the default; a client asks for it explicitly, for example with a
  marker such as `/* sgc: federated */` or a statement of its own, and a query without the request keeps the refusal
  across shards.
* **Read-only first:** the research covers federated reads; a write across shards stays refused, and a transaction
  across shards is out of scope.
* **Questions to answer with measurements:**
  * what a federated read sees: each shard's state at its own applied position, or one consistent cut across the shard
    logs, and what a consistent cut costs (waiting for the slowest shard, or reading as of a position per shard);
  * which queries can be pushed to every shard and merged in the gateway (filters, projections, `UNION ALL`, counts,
    sums, `ORDER BY` with `LIMIT`) and which cannot without moving rows (joins across shard keys, `DISTINCT`,
    windows), and whether those are refused or answered by a staged plan;
  * how a shard that does not answer is shown: a refusal, or a partial answer that names the missing shards, never a
    silently incomplete result;
  * how the database still authorizes: each shard checks the client's own login and grants (ADR-58, ADR-61);
  * the memory and time of a merge in the gateway on the load profiles of
    `define-and-prove-the-products-quality-goals-on-load-profiles`, and the limits and backpressure it needs.
* **Alternatives to compare:** merging in the gateway; a federation in the database (a foreign-data wrapper over the
  shards); and an analytical copy of all shards outside the gateway, which keeps the gateway free of global queries.

## Scope

* A report in `doc/design/` with the measured prototypes of the alternatives, and a proposed ADR of the chosen one.
* A backlog issue that implements it, if the maintainer confirms it.

## Out of Scope

* Writes and transactions across shards.
* Implementing the federation in the product before the report is confirmed.

## Dependencies

* `shard-a-replicable-virtual-schema-across-databases`

## Acceptance Criteria

* The report answers each question of the design with a measurement or a prototype on two shards, names what a
  federated read sees, which queries it answers or refuses, and how a missing shard is shown.
* The report compares the three alternatives by consistency, cost, and complexity, and recommends one with its limits.
* A proposed ADR records the recommendation, and the maintainer's decision is recorded with it.

## Tasks

- [ ] Prototype a federated read by request on two shards for each alternative, and measure it.
- [ ] Write the report and the proposed ADR.
- [ ] Run the trace and document check.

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
