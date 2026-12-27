# Record the Rows Each Applied Statement Changed

**Milestone:** after OS-1

## Goal

Let a reader of a replicable schema's transaction log see the rows each applied statement changed (the key, and the
values before and after), recorded by the apply or the database provider, so no client parses SQL and an
application's own statements become change events too (cross-project handoff, maintainer, 2026-12-25: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **Recorded by the provider:** the apply of the reference captures each changed row in the transaction's own commit,
  for example by `RETURNING` or by a provider's change capture, and the gateway keeps it with the log entry; a
  subscriber's apply records nothing.
* **Read with the entry:** `READ GATEWAY LOG` gives each statement's changed rows with the entry
  (`read-a-replicable-schemas-transaction-log-from-a-position`).
* **Bounded:** a statement that changed more rows than a configured limit is marked as such instead of listing them.
* **Security:** the changed values are data of the schema and are read only with its grants; nothing of them reaches a
  log line or a metric.

## Scope

* The capture by the PostgreSQL provider, its storage with the entry, and its reading.

## Out of Scope

* The translation of changed rows into typed events, which the client library owns.

## Dependencies

* `read-a-replicable-schemas-transaction-log-from-a-position`

## Acceptance Criteria

* A reader of Rewind Bank's `bank` sees, for each applied `INSERT`, `UPDATE`, and `DELETE`, the key and the values
  before and after of every row it changed, the same on every gateway instance.
* A statement above the limit is marked, and no changed value appears in a log line or a metric.

## Trace Targets

* A new requirement of the replication context with its scenarios, `Status: proposed` until implemented.

## Tasks

- [ ] Write the requirement and its scenarios, `@pending`, and a proposed ADR for the capture.
- [ ] Implement the capture, its storage, and its reading; red glue first.
