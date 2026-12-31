---
orphan: true
---

# Accept Functions and Triggers in an Exclusive Replicable Virtual Schema

**Milestone:** OS-1

## Goal

The migrations Semantic Graph Composer generates run through the gateway into an exclusive replicable virtual schema
unchanged, its version guards included, so a demo's `@AsynchronousWrites` aggregates work there (maintainer,
2026-12-31: "confirm a", GH-117). Today the gateway refuses every statement outside its grammar in such a schema with
`E-SGC-20`: `CREATE FUNCTION`, `CREATE TRIGGER`, `DROP TRIGGER`, and `DO` blocks.

## Design (proposed, to be confirmed with the maintainer)

* A function, a trigger, and a `DO` block of an exclusive schema go into its transaction log like any structure change,
  and every database applies them as the schema's owner role, with the session's search path.
* A `DO` block may write rows, so the log keeps what it changed the same on every database, or the gateway refuses the
  block when it cannot tell (ADR-214).
* A function the schema's triggers call lives in the schema; one outside it is refused, since a subscriber may lack it.

## Dependencies

* `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`

## Acceptance Criteria

* Semantic Graph Composer's generated migrations of Money Trail, version guards included, run through the gateway into
  an exclusive replicable virtual schema, and both databases hold the same tables, functions, and triggers.
* A `DO` block whose effect the gateway cannot keep the same on every database is refused with a mitigation.
* A trigger that calls a function outside the schema is refused with a mitigation.

## Trace Targets

* `req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1`.

## Tasks

- [ ] Classify `CREATE FUNCTION`, `CREATE TRIGGER`, `DROP TRIGGER`, and `DO` as structure changes of the schema they
      name.
- [ ] Apply them as the owner role on every database, and prove it with the generated migrations.
- [ ] Refuse a `DO` block whose effect cannot be kept the same, and a trigger on a function outside the schema.
