# Shard a Replicable Virtual Schema Across Databases

**Milestone:** OS-3

## Goal

Scale an exclusive replicable virtual schema past what one database holds and writes: a **sharded replicable virtual
schema** splits its rows by a shard key into shards, and each shard lives on its own group of databases, a reference
with its subscribers, which stores and replicates only that shard. The partitions that today only parallelize the
buffering of writes (`order-client-transactions-in-partitions-of-their-aggregate-roots`) then also decide where the data
lives. It is offered only for schemas whose owner guarantees that no query and no transaction will ever need more than
one shard, such as a global analytical query; every other schema stays unsharded (maintainer, 2026-12-24).

## Design (proposed, to be confirmed with the maintainer)

* **The concept:** a sharded replicable virtual schema is an exclusive replicable virtual schema (ADR-154, ADR-160)
  declared with a shard key, a column of every table, usually the aggregate root's ID, and a fixed number of shards.
  The gateway maps a key to its shard by a stable hash, so every instance and every replay places a row the same way
  (ADR-52); each shard names its reference database and its subscribers.
* **One transaction log per shard:** the schema's single global transaction log splits into one log per shard, each
  with its own order, chained checksum, dead letters, and apply (ADR-80); a shard's databases apply only its log, so no
  database stores or replicates another shard's rows.
* **One shard per transaction and per query:** the gateway routes a write and a read by its shard key, and refuses a
  transaction or a query that touches more than one shard, or names no shard key, with an error code and a mitigation
  that names the shard key; there is no cross-shard transaction, join, or aggregate, and the refusal says so.
* **When it fits:** the declaration states that the schema never needs global analytical queries; the user guide shows
  how to answer them instead (one query per shard and a merge in the client, or an analytical copy outside the
  gateway), and why a schema that needs them stays unsharded.
* **Fixed shards first:** the number of shards and their placement are fixed at the declaration; moving or splitting a
  shard, and rebalancing, are a later issue.
* **Not chosen:** hidden sharding that spreads one global log over the databases, which keeps cross-shard queries but
  makes every database a part of every transaction; and federated queries across the shards, which need a global
  model the gateway does not keep. Both trade the isolation the sharding is for.

## Scope

* The declaration of a sharded replicable virtual schema, its shard key, and its shards.
* One transaction log per shard, and the routing of writes and reads to their shard.
* The refusal of a cross-shard transaction or query, and the user guide's section on when to shard.

## Out of Scope

* Moving, splitting, or rebalancing shards.
* Cross-shard queries, transactions, or a global analytical view.
* Sharding a schema that is not exclusive, or the gateway's own configuration schema.

## Dependencies

* `order-client-transactions-in-partitions-of-their-aggregate-roots`
* `define-and-prove-the-products-quality-goals-on-load-profiles`

## Acceptance Criteria

* A schema declared sharded by its shard key into two shards stores each row only on the databases of its shard, and
  each shard's subscriber replicates only that shard's log.
* A transaction or a query whose rows all share one shard runs on that shard's reference; one that spans two shards or
  names no shard key is refused with an error code and a mitigation, and changes nothing.
* Each shard's log keeps its own order, checksum, and dead letters, and a replay of one shard rebuilds only its rows.
* The user guide explains when a schema may be sharded, the guarantee its owner gives, and how to answer a question
  that spans the shards without the gateway.

## Tasks

- [ ] Write a proposed ADR of sharded replicable virtual schemas: the shard key, the stable mapping, one log per shard,
      and the refusal across shards.
- [ ] Write the requirement, the scenarios, and the glossary entry of a sharded replicable virtual schema.
- [ ] Declare, route, and apply the shards, and refuse cross-shard work.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* none yet; the proposed ADR and the requirement of this issue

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
