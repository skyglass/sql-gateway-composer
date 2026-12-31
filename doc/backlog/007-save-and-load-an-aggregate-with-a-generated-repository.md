# Save and Load an Aggregate with a Generated Repository

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Generate a domain repository per aggregate that appends new events to the aggregate's log in object storage with an expected version and an idempotency key, has the state and checkpoints applied to PostgreSQL from that log, and loads the aggregate from its checkpoint, its state, and the log after it (ADR-204, maintainer, 2026-12-13: "OS-1 phase 3 too").

## Design (proposed, to be confirmed with the maintainer)

* The aggregate root records pending events (`AggregateRoot<ID>` of `sgc-model`: `apply(event)`, `pendingEvents()`, `version()`); the developer writes `@EventSourcingHandler` methods such as `on(MoneyDeposited)`, the domain rules stay in the aggregate (ADR-19).
* **Log first (ADR-204, maintainer, 2026-12-13):** a save goes to the gateway, which gathers it with other saves into one batch object of the aggregate's log in object storage (linger time or batch size, a few batches in flight); the Raft leader (ADR-196) checks the expected version and the idempotency key against the stream versions of its replicated state and gives the batch its positions; the save is answered once the object is written and the Raft entry committed. Until 2026-12-13 this issue planned an event table, a stream row, and an outbox in one SQL transaction (gap review G1, 2026-12-09); that plan is replaced.
* `SqlDialect` gains the statements of the applier and the load, so no SQL of a database is written outside its plugin (`constr~database-neutral-core~1`): `closeState`, `openState`, `recordAppliedPosition`, `selectAppliedPosition`, `selectState`, `selectCheckpoint` (G2).
* A hand-written runtime `EventSourcedRepository<A, ID>` in `sgc-client` holds the JDBC, the JSON of payloads (Jackson), and the transaction; the generated `<Aggregate>Repository(DataSource)` extends it and supplies only the dialect's statements, the payload mapping of its events, and its event-sourcing handlers, so no generated repository repeats that code (ADR-2; a new ADR, proposed, then `draft` with this issue) (G3).
* The leader-only applier applies the saves of a batch in one PostgreSQL transaction: it closes each state's validity period, opens the next one, and records the applied position (ADR-71, ADR-118); a read after a save waits for its position.
* `save` returns `SaveResult(version, globalPosition, recordedAt)` (ADR-69); a conflict throws `ConcurrencyConflictException` with both versions; a known idempotency key returns the stored result.
* The expected version is an `ExpectedVersion`: an exact version, `NO_STREAM`, `STREAM_EXISTS`, or `ANY` (ADR-69, E2).
* Every event gets an `event_id` (a UUID derived from the save's idempotency key and the event's index), the key of
  the processed marks of ADR-117; ADR-70 and the dialect's event table gain the column together (E1).
* A declared terminal event ends the stream, and every later save to it is refused (ADR-198, E3).
* `load(id)` reads the latest checkpoint and the state as applied, then the stream's events after the applied position from the log, and replays them into the root through its event-sourcing handlers; absent when there are no events.
* `AggregateTransactionIT` joins the smoke set of `scripts/affected-tests.py`.
* **Reference reads (C2):** a command may declare the versions of other aggregates it read (`@ReadsAggregate`); the save
  checks them in the same transaction, without a lock, and refuses when one changed, as with the expected version
  (ADR-70); for example, interest credited with a rate whose version changed since it was read.
* **Invariants checked, not only sampled:** the generated aggregate checks its declared invariants after every event it
  applies, in the save and in every replay, and refuses an event that breaks one; a property test runs random sequences
  of commands against each aggregate and checks the invariants and the permitted transitions after each step
  (`contract-derived-before-code`).
* **Refuse, never cut silently:** a value that a column cannot hold without loss (a fraction of a second, a scale, a
  time zone, a text the collation changes) is refused with its error, or a test proves the database keeps it; the
  generated save never rounds or truncates silently.
* **Idempotency keys from identity and version (C8, (handoff of a client library of the gateway, maintainer, 2026-12-17: "confirm all")):** every save writes the loaded version plus one; an
  asynchronous save carries `/* sgc: async key='<Aggregate>:<identity>:<version>' */` on its first write, with the
  identity percent-encoded, so a resend of the same save is applied once; a Spring transaction that mixes asynchronous
  and synchronous aggregates is refused before any statement is sent.

## Dependencies

* `pass-postgresql-statements-through-with-the-clients-own-login`
* `generate-the-event-state-and-outbox-tables-in-the-dialect-of-a-plugin`
* `remove-the-event-and-outbox-tables-from-the-generated-ddl`
* `keep-objects-in-s3-compatible-storage-behind-one-port`
* `run-one-raft-group-over-the-gateways-instances`
* `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` (the log's writer and applier)

## Demo Slice (Rewind Bank)

`@integration`: `save-every-change-as-events` and `manage-accounts` pass directly on PostgreSQL, in `sgc-demo` standing
in for `bank-app` (`run-the-first-orientation-scenario-with-rewind-bank`), and the same saves through the gateway with
the bank's own login (moved here from `pass-postgresql-statements-through-with-the-clients-own-login`, G1, maintainer,
2026-12-09).

## Acceptance Criteria

* The scenarios of `aggregate-saver` and `aggregate-loader` pass against PostgreSQL.
* A save is all or nothing (ADR-43): Rewind Bank's `Withdraw`, which records `MoneyWithdrawn` and `FeeCharged`, fails
  on the fee's check and leaves no event in the log, no change of state or version, and no idempotency key, and
  its retry with the same key takes effect once (G4; a failed transfer between two accounts moves to
  `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`).
* `AggregateTransactionIT` passes through the gateway, with the log on SeaweedFS (ADR-204; until 2026-12-13 also directly against PostgreSQL, G1).
* Two concurrent "open account" commands with `NO_STREAM`: one opens the account, the other is refused (E2).
* A deposit into a closed Rewind Bank account is refused with an error code and a mitigation (ADR-198, E3).
* Every stored event has its `event_id`, and a resent save stores no event twice (E1).
* PostgreSQL receives no event row: only the applied state, its history, the checkpoints, and the applied position (ADR-204).
* The demo slice works at its test level, and its scenarios are no longer `@pending`.

## Tasks

- [ ] Write `AggregateRoot`, the dialect's save and load statements, `EventSourcedRepository`, and the repository
      generator; write the ADR of the runtime repository.
- [ ] Add `FeeCharged` to Rewind Bank's `Withdraw` (model and event storming).
- [ ] Write `AggregateTransactionIT` (smoke set).
- [ ] Add `event_id` to the log's entries, the expected-version modes, and the terminal event.
- [ ] Promote ADR-43, ADR-69, ADR-71, ADR-198 to `draft`.
- [ ] Add `AggregateTransactionIT` to the smoke set.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~save-an-aggregate-with-a-generated-repository~1
* req~load-an-aggregate-from-its-events~1
* dsn~save-answer~1
* dsn~state-applied-from-the-event-log~1
* dsn~events-appended-to-a-log-in-object-storage~1
* dsn~generated-repositories-extend-a-runtime-repository~1
* dsn~ended-streams-refuse-appends~1


## Planning Audit

Overall: FAIL

Re-audit needed (2026-12-13): ADR-204 moved the events into a log in object storage; the dependencies it added are not
done, and the demo slice, which ran directly on PostgreSQL, now needs the gateway. The table below is the audit of
2026-12-09, before that decision.

Sources read: `AGENTS.md`, `PLAN.md`, this changeset, `doc/design/domain/composition/requirements/save-an-aggregate-with-a-generated-repository/`
and `load-an-aggregate-from-its-events/` (requirements and scenarios), `doc/design/domain/composition/model.md`,
`doc/design/architecture_decisions.md` (ADR-2, ADR-43, ADR-69, ADR-70, ADR-71, ADR-72, ADR-81, ADR-176),
`doc/design/postgresql_database_issues.md` (DB-7), `doc/demo/rewind-bank/model.md` and its scenarios `save-every-change-as-events`
and `manage-accounts`, the GH-21 changeset, and the composer and dialect code.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | `aggregate-saver`'s four scenarios, the all-or-nothing save included, cover the save; `aggregate-loader`'s two the load; `AggregateTransactionIT` and the demo slice the rest | |
| trace-targets-exist | REQUIRED | PASS | `req~save-an-aggregate-with-a-generated-repository~1`, `req~load-an-aggregate-from-its-events~1`, ADR-69, ADR-71, ADR-176 exist | |
| dependencies-done | REQUIRED | PASS | GH-21 merged | |
| open-questions-resolved | REQUIRED | PASS | `open_issues.md` is empty; G1 to G5 confirmed | |
| scope-stays-in-bounds | FLAG | PASS | the demo slice runs directly on PostgreSQL in `sgc-demo`; the gateway path stays with its own issue | |
| failure-paths-tested | FLAG | PASS | conflict, repeated key, absent aggregate, and the failed save that leaves nothing behind | |
| scales-without-architecture-change | FLAG | PASS | the stream row locks one stream only; saves of different aggregates never wait for each other | |
| events-stay-the-source-of-truth | FLAG | PASS | the state is written in the events' transaction and a load replays the events | |
| built-as-the-gateways-own-client | FLAG | PASS | the repository is what the gateway's own aggregates will use (ADR-77) | |
