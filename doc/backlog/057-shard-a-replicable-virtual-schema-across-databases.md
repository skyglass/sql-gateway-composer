# Shard a Replicable Virtual Schema Across Databases

**Milestone:** OS-3

## Goal

Scale a replicable virtual schema past what one database holds and writes by splitting its rows by a shard key into
shards, each on its own group of databases, a reference with its subscribers, which stores and replicates only that
shard. The partitions that today only parallelize the buffering of writes
(`order-client-transactions-in-partitions-of-their-aggregate-roots`) then also decide where the data lives. As the
unsharded schemas come in two kinds, so do the sharded ones (maintainer, 2026-12-24):

* a **sharded replicable virtual schema** (`CREATE SHARDED REPLICABLE VIRTUAL SCHEMA`): each shard is a replicable
  virtual schema, whose writes through the gateway are logged and applied in its shard's journal order;
* a **sharded exclusive replicable virtual schema** (`CREATE SHARDED EXCLUSIVE REPLICABLE VIRTUAL SCHEMA`): each shard is
  an exclusive replicable virtual schema, written only through the gateway, through its own transaction log (ADR-154,
  ADR-160).

Either kind is offered only for a schema whose owner guarantees that no query and no transaction will ever need more
than one shard, such as a global analytical query; every other schema stays unsharded.

## Design (proposed, to be confirmed with the maintainer)

* **The concept:** both kinds are declared with a shard key, a column of every table, usually the aggregate root's ID,
  and a fixed number of shards. The gateway maps a key to its shard by a stable hash, so every instance and every replay
  places a row the same way (ADR-52); each shard names its reference database and its subscribers. A shard keeps every
  rule of its unsharded kind: the sharded kind changes only where a row lives and which log carries it.
* **One transaction log per shard:** the schema's single global transaction log splits into one log per shard, each
  with its own order, chained checksum, dead letters, and apply (ADR-80); a shard's databases apply only its log, so no
  database stores or replicates another shard's rows.
* **What the two kinds differ in:** in a sharded exclusive replicable virtual schema only the gateway writes, so every
  row is where its key says; in a sharded replicable virtual schema a login may also write a shard's database
  directly, which the gateway does not route, so the readiness checks each shard for rows of another shard's keys and
  names the first one it finds, and the user guide says that only writes through the gateway keep the placement.
* **One shard per transaction and per query:** the gateway routes a write and a read by its shard key, and refuses a
  transaction or a query that touches more than one shard, or names no shard key, with an error code and a mitigation
  that names the shard key; there is no cross-shard transaction, join, or aggregate, and the refusal says so.
* **When it fits:** the declaration states that the schema never needs global analytical queries; the user guide shows
  how to answer them instead (one query per shard and a merge in the client, or an analytical copy outside the
  gateway), and why a schema that needs them stays unsharded.
* **Fixed shards first:** the number of shards and their placement are fixed at the declaration; moving or splitting a
  shard, and rebalancing, are a later issue.
* **Open for the ADR of this issue (cross-project handoff, maintainer, 2026-12-24: "confirm all"):** tables copied to every shard (written once through the gateway and
  applied by every shard's databases, either on a log of their own or on each shard's log), so a join of a sharded
  table to shared reference data runs on one shard; and a placement of a named partition (a bounded context, an owner,
  a tenant) on a chosen shard besides the stable hash of the shard key, so a whole subgraph stays on one shard.
* **Not chosen:** hidden sharding that spreads one global log over the databases, which keeps cross-shard queries but
  makes every database a part of every transaction; and federated queries across the shards by default, which need a
  global model the gateway does not keep. Both trade the isolation the sharding is for; a federated read by explicit
  request is researched in `research-federated-queries-over-the-shards-of-a-sharded-schema`.

## Scope

* The declarations of a sharded replicable virtual schema and a sharded exclusive replicable virtual schema, their
  shard key, and their shards, with their glossary entries beside the unsharded kinds.
* One transaction log per shard, and the routing of writes and reads to their shard.
* The refusal of a cross-shard transaction or query, and the user guide's section on when to shard.

## Out of Scope

* Moving, splitting, or rebalancing shards.
* Cross-shard queries, transactions, or a global analytical view.
* Sharding a captured replicable schema, or the gateway's own configuration schema.

## Dependencies

* `order-client-transactions-in-partitions-of-their-aggregate-roots`
* `define-and-prove-the-products-quality-goals-on-load-profiles`

## Acceptance Criteria

* A sharded exclusive replicable virtual schema and a sharded replicable virtual schema, each declared by its shard key
  into two shards, store each row written through the gateway only on the databases of its shard, and each shard's
  subscriber replicates only that shard's log.
* A row written directly into a shard's database of a sharded replicable virtual schema under another shard's key is
  named by the readiness; a sharded exclusive replicable virtual schema refuses direct writes as its unsharded kind does.
* A transaction or a query whose rows all share one shard runs on that shard's reference; one that spans two shards or
  names no shard key is refused with an error code and a mitigation, and changes nothing.
* Each shard's log keeps its own order, checksum, and dead letters, and a replay of one shard rebuilds only its rows.
* The user guide explains when a schema may be sharded, the guarantee its owner gives, and how to answer a question
  that spans the shards without the gateway.
* An `UPDATE` that changes a row's shard key is refused with an error code and a mitigation (a delete and an insert as
  two transactions, or a move by request in the later rebalancing issue), and changes no shard; a write that names a
  partition or shard the declaration does not have is refused, never created on the fly (cross-project handoff, maintainer, 2026-12-24: "confirm all").
* The apply's gauges, such as `sgc.buffer.apply.oldest-unapplied-age`, exist per shard, so a shard's owner watches its
  own shard's lag (cross-project handoff, maintainer, 2026-12-24: "confirm all").

## Tasks

- [ ] Write a proposed ADR of the two sharded kinds: the shard key, the stable mapping, one log per shard, the refusal
      across shards, and the check of a direct write's placement.
- [ ] Write the requirement, the scenarios, and the glossary entries of a sharded replicable virtual schema and a
      sharded exclusive replicable virtual schema.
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
