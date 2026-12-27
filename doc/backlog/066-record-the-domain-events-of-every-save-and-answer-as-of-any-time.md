# Record the Domain Events of Every Save and Answer as of Any Time

**Milestone:** OS-1

## Goal

The gateway's own part of phase 3 of the build order: a client application that saves its aggregates with Semantic
Graph Composer through the gateway finds the domain events of every save in the schema's transaction log, replays them,
and reads its schema as of any past time, with nothing but the gateway, S3-compatible storage, and its database
(maintainer, 2026-12-09 and 2026-12-17; 2026-12-27: "confirm all").

## Design (proposed, to be confirmed with the maintainer and the client library)

* **The client library owns the elements:** aggregates, entities, value objects, domain events, their annotations,
  their tables, and their SQL are Semantic Graph Composer's; the event-sourcing framework planned in this project's own
  composer moved to OS-2 as superseded (maintainer, 2026-12-27). This issue adds only what the gateway must do.
* **Events in the log:** a save is one SQL transaction of an exclusive replicable virtual schema; its event rows are
  entries of the log with the save's acceptance time, so they are replayed and read from a position
  (`read-a-replicable-schemas-transaction-log-from-a-position`) like any entry.
* **As of any time:** a read names a past acceptance time, and the gateway answers it from a database rebuilt from the
  log up to that time (`replay-the-transaction-log-onto-a-new-database`), or from the client library's own history
  tables where it has them; which of the two, and what a client writes to ask, is decided with the client library.
* **What the client library needs is asked first:** consumer groups and handlers, snapshots of aggregates, history and
  point-in-time tables, deadlines, and corrections are its own unless its answer to the consultation of 2026-12-27
  asks the gateway for support; each such request becomes a criterion here or its own issue.

## Scope

* The gateway's support for the client library's domain events: in the log, replayed, read from a position, and as of
  a time.

## Out of Scope

* Generating aggregates, repositories, and their SQL, which is the client library's.

## Dependencies

* `read-a-replicable-schemas-transaction-log-from-a-position`
* `replay-the-transaction-log-onto-a-new-database`

## Acceptance Criteria

* A Rewind Bank save through Semantic Graph Composer appears in the log as one entry with its event rows, and a reader
  from a position receives it once, in log order.
* A read as of a past time shows the balances that held then, also after later saves and a correction.
* Every request of the client library's answer is a criterion here or a backlog issue of its own.

## Trace Targets

* A requirement of the gateway's reads as of a time, with its scenarios, written in this issue's gap review.

## Tasks

- [ ] Take the client library's answer to the consultation of 2026-12-27 into the design.
- [ ] Write the scenarios, `@pending`, then the support; red first.
- [ ] Prove the as-of read on Rewind Bank.
