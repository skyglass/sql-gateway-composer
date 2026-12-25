# Write Intake Context Model

Bounded context of the `writeintake` module of `sgc-gateway` (spec capability `write-intake`).
Status: the intake validation of a buffered schema's writes is implemented (`intake-validator`); the submission of
logged writes follows in `implement-submit-write-statement-use-case` and the issues before it. See
the [Context Map](../context_map.md) for its relationships.

## Purpose and Module API

Accepts SQL write statements from producers, decides whether they are
logged with fixed values and where they belong (partition bucket or global log), and
appends each accepted submission to the transaction log as one log
transaction. Nothing is executed in PostgreSQL while a request is answered.

* Inbound: `POST /api/v1/statements:submit` (role `SGC_GATEWAY_PRODUCER`).
* Inbound from the statement intake: the shared port `IntakeChecks`, which the statement intake calls for every write of a
  buffered schema and the write intake implements; outbound: the shared port `ReferenceCatalogs`, which the statement
  intake implements with each reference's catalog login (ADR-206). Both live in the shared kernel, so the write intake
  depends on no other module.
* Outbound: `TransactionLogApi.append` of the transaction log
  (customer / supplier); the `StatementClassifier` dialect port to PostgreSQL
  metadata (anticorruption layer).

## Aggregates, Entities, and Value Objects

* **Intake validation** (domain service, `dom~intake-validation-domain-service~1`): checks the names of a write of a
  buffered schema, and the types and literals it assigns to its columns, against the structures of its reference
  database and refuses only what the database certainly refuses, with the database's SQLSTATE (ADR-208).
* **Intake refusal** (value object): the check that refused a write, the name it refused, the SQLSTATE, and the message
  with its error code and mitigation.
* **Structure lookup** (value object): what the catalog answered for one name: found, missing, or unknown when it could
  not answer in time; an unknown name is never judged.
* **Structure view** (domain port): the structures of one reference as one check reads them, from the cache of the
  catalog login's reads (ADR-206), with the columns' types, the catalog's assignment casts, and the database plugin's
  rules for literals; derived, never a source of truth (ADR-52).

* **WRITE_STATEMENT** (per-request command, not persisted): the submitted
  statements with their typed parameters, the declaration version of the session context, and the
  producer from the token.
* **SCHEMA CONFIGURATION** (value object, `dom~schema-configuration~1`): `JOURNALED`, `BUFFERED`, or `UNCONFIGURED`, with
  no default write mode (maintainer, 2026-12-14), read through the logged scope: a replicable virtual schema is a replicable virtual schema declared with
  `CREATE REPLICABLE VIRTUAL SCHEMA` in the transaction log, `RECONCILING` until the reference matches it; a buffered
  schema is declared by no statement: the gateway registers a schema the client may write at its first asynchronous
  write (ADR-149); a schema declared neither way is unconfigured
  (delegate only, synchronous); a replicable virtual schema is asynchronous by default until the synchronous answer exists.
* **Replicable schema statement** (value object, an earlier issue): a parsed `CREATE` or `DROP REPLICABLE VIRTUAL SCHEMA`, with
  its schema, its connections (the reference first), and whether it carries `/* sgc: async */`.
* **Replicable schema state** (value object, an earlier issue): `RECONCILING` until the reference matches the declaration, then
  `READY`.
* **Replicable schema statement kind** (value object, an earlier issue): `CREATE` declares a schema, `DROP` ends its declaration.
* **Gateway facts** (value object, an earlier issue): what the gateway knows without PostgreSQL: an open transaction and the
  declarations of the access model and of earlier statements.
* **Reference facts** (value object, an earlier issue): what the reference shows: the schema, its tables, and the client's write
  privilege.
* **Declaration refusal** (value object, an earlier issue): a refusal of a replicable schema statement with its reason and what it
  names.
* **Gateway statement parser** (port, an earlier issue): recognizes the gateway's own statements, which PostgreSQL does not know.
* **Reference schema facts** (port, an earlier issue): the reference's dictionary, read by the checking user.
* **Replicable schema declarations** (port, an earlier issue): the declarations as logged configuration commands of the kind
  `REPLICABLE_SCHEMA`, each change conditional on the version it read.
* **Replicable schema declaration** (value object, an earlier issue): one schema's declaration: its connections, state, structure
  version, and the version and journal position of its latest change.
* **Replicable schema declaration domain service** (`dom~replicable-schema-declaration-domain-service~1`, an earlier issue): decides a replicable schema statement from the facts the
  use case gathers (an open transaction, the known connections, the access model's declarations, the client's write
  privilege, the reference's schema and its tables), in the order of the rule under "Invariants".
* **Write mode marker:** specified in the statement intake's model (`dom~write-mode-marker~1`), where the router reads
  it; a driver that strips comments sets `sgc.write_mode` and `sgc.idempotency_key` with `SET LOCAL` instead (ADR-150).
* **Asynchronous transaction** (value object): what intake takes of one asynchronous transaction of a buffered schema:
  its writes with their bound parameters, the idempotency key if any, the session's `search_path` and role at intake,
  and its size in bytes (`buffer-asynchronous-writes-of-a-schema-in-the-gateway`).
* **Asynchronous write acceptance** (domain service, `dom~asynchronous-write-acceptance~1`): decides whether intake
  takes a write asynchronously: only `INSERT`, `UPDATE`, `DELETE`, and `MERGE` with literals or parameters, no view,
  within `sgc.gateway.buffer.max-transaction-size`, the write mode of the transaction's first write, a schema that
  exists and whose tables the apply login may write (registered at its first asynchronous write; otherwise `42501`
  and `E-SGC-98`, one refusal for both), and a backlog below `sgc.gateway.buffer.max-backlog`; each refusal has its SQLSTATE and error code (`E-SGC-93` to
  `E-SGC-95`, `E-SGC-98`), after the intake validation's checks of names, types, and values, bound parameters included.
* **Buffer acceptance** (value object): what a client is answered: the transaction's ID in the write log and whether it
  was a resend of an earlier key, which gets the first answer again.
* **Buffered write log** (port): takes asynchronous transactions of any schemas, gathers them into a batch, and answers
  each once the batch is durable in object storage and its metadata committed in the instance group (ADR-149, GH-54's
  format). The metadata names each transaction's ID, schema, and idempotency key, so that every peer gives the
  transactions their positions per schema log in commit order and answers a resend of a logged key with the first
  transaction's ID, as the reference project's journal does; a batch is written early before its metadata outgrows the
  group's entry. It reaches the instance group through the shared ports `InstanceGroupEntries` and
  `InstanceGroupEntryApplier`, and without the group or object storage it refuses every asynchronous transaction
  (`E-SGC-107`). It knows each schema's backlog of committed, unapplied transactions (planned, with the batched apply).
* **Route domain service** (`dom~route-domain-service~1`): decides each write's route from its classification and,
  for its schema, the configuration with the transaction's write mode: `JOURNAL` on a replicable virtual schema, `DELEGATE` for
  a buffered schema's synchronous write and an unconfigured schema's write, `BUFFER` for a buffered schema's
  asynchronous write; a route whose path does not exist yet is
  refused with `ROUTE_NOT_AVAILABLE`. Its input is a **routed statement** per statement (classification, the configurations
  of the schemas it names, marker); its result is a **route decision**: the **route path** (the route with the write mode) or the
  refusal with the refused statement's position.
* **Buffered schema registration** (value object): the gateway's internal record of a schema it buffers, made at the
  schema's first asynchronous write in `sgc_gateway_schema` with mode `BUFFERED`, once, also when two instances make
  it at the same time; it is never declared by a statement (ADR-173), and `SHOW GATEWAY SCHEMAS` lists it.
* **CLASSIFICATION** (value object): a route (`JOURNAL`, `DELEGATE`, `BUFFER`, or `REJECT`) and
  a statement class, per statement and per transaction (glossary); only
  `BATCHABLE` and `ORDERED` are logged, and only `REJECTED`, `DDL`, `DEFINITION`, and `SYSTEM` are refused: DDL and
  definitions always with `DDL_NOT_ACCEPTED`, and system statements always with
  `SYSTEM_STATEMENT_NOT_ACCEPTED` without repeating their text, before anything else, also in a direct schema
  and whatever a statement policy allows, and a transaction holding one is refused as a whole. The PostgreSQL `StatementClassifier`
  builds a typed statement model with its ANTLR grammar and
  classifies conservatively.
* **Partition value** (value object): the ordered tuple of a statement's
  journal partition-column values, taken only from literals and typed
  parameters.
* **Transaction partition value** (value object): the ordered tuple selected
  for a logged transaction, or `null` when its main table is unrecognized
  or no safe value is available; `null` selects the global log.
* **Correlation ID** (value object): the producer's idempotency key of a
  submission.
* **Partition routing** (value object): the cached mapping for one immutable
  table identity, with its routing version and a pending change's switch
  position. It is read from committed metadata; it is not configured locally.

* **Table structure** (value object, `TableMetadata`): what intake caches of a reference table, with its
  columns (`ColumnType`, `NOT NULL`), keys, and foreign keys; **statement write** and **written value** (value
  objects): what one statement writes, as the parser finds it; **validation outcome** (value object): accepted with
  warnings, or refused with one reason, statement index, and object name, never a value.
* **Intake validation** (domain service): the checks of a design decision on the table structures.

## Invariants

* A pass-through statement on a buffered or unconfigured schema runs on PostgreSQL as the client's PostgreSQL user once the route
  allows it; PostgreSQL's grants decide it, with no statement policy or schema role of the gateway, and its answer is
  PostgreSQL's own, unchanged (`req~pass-statements-through-to-postgresql~1`, a design decision).
* A client's session on PostgreSQL is opened with the client's own PostgreSQL login, unchanged, so PostgreSQL authenticates it and
  chooses its user; a login PostgreSQL refuses leaves no session open (`req~open-client-sessions-with-their-own-login~1`).

* One transaction has one write mode and writes schemas of one configuration, all logged, all buffered, or all
  unconfigured: a later write that asks for the other write mode is refused with `WRITE_MODE_CHANGED`, and one to a
  schema of another configuration with `CONFIGURATIONS_MIXED`, because the transaction log, the buffer, and PostgreSQL cannot commit
  one transaction together. A logged transaction reads only replicable virtual schemas, within its global apply; a buffered or
  unconfigured one may read any schema; an asynchronous transaction reads nothing, because it is answered before its
  writes are applied (`READ_IN_ASYNCHRONOUS_TRANSACTION`) (`req~route-each-statement-by-its-schemas-configuration~1`,
  maintainer, 2026-12-04); and an asynchronous write that reads a view is refused (`VIEW_IN_ASYNCHRONOUS_WRITE`),
  because it is acknowledged from the grant snapshot before PostgreSQL runs it, and the snapshot cannot always tell what a
  view reads (EX-26); a synchronous one is decided by PostgreSQL with the client's own login (an earlier issue;
  `support-views-in-asynchronous-writes`, OS-2).

* On a replicable virtual schema, a session statement may only repeat a value of the session parameters declaration, which
  changes nothing; another value, an execution-only parameter, or an unknown parameter is a session parameter refusal,
  and the transaction is refused as a whole (`req~same-session-values-everywhere~2`, a design decision).
* The intake validation refuses only what PostgreSQL certainly refuses: a value it cannot judge, such as an expression
  or an untyped string for a date, passes; an empty string is `NULL` in a character column.

* A submission is appended only if its transaction is classified
  `JOURNAL` (`BATCHABLE` or `ORDERED`); a statement outside the grammar or
  with a function outside the allowlist and the closed list of a design decision is never logged
  (`req~accept-non-deterministic-statements~2`). A transaction that writes is
  never delegated at once: it gets a drained class. How the endpoint answers
  a delegated route belongs to `implement-submit-write-statement-use-case`.
* A logged statement holds its submitted and its rewritten text: pinned and generated values
  differ per attempt, so idempotency compares the submitted text, and targets get the rewritten one.
* A pinned local time comes from the reference's time zone rules through the port
  `SessionTimeZoneRules` (`rulesOf`, `databaseTimeZone`, `systemTimeZone`), never from Java's (a design decision, EX-7).
  The port `TableCatalog` answers `metadataOf` and `policyOf` without a database round trip. Until the rules of a zone are known, its
  statements are rejected with `TIME_ZONE_RULES_NOT_KNOWN`; a zone PostgreSQL does not know gets
  `UNKNOWN_TIME_ZONE`.
* What a statement's text does not show is handled like a visible function: defaults of omitted columns and of `DEFAULT`, identity columns,
  an order of rows the statement does not fix, and views and system tables it reads. `RejectionReason` stays flat, and `RejectionDetail` names the case. A write that
  needs metadata not known yet is rejected with `TABLE_METADATA_NOT_KNOWN`. The details are `GENERATED_VALUE`, `IDENTITY_COLUMN`, `UNORDERED_RESULT`, and `VIEW_VALUE`.
* Statement times come from the log: the classifier turns every clock function into a slot of the entry's
  acceptance time, a typed marker or, where PostgreSQL accepts no parameter (EX-1), a placeholder that holds the
  transaction's random seed, and stores the offsets of the zones the slots follow for a window around the submission;
  a zone whose rules do not cover the window gets `TIME_ZONE_RULES_NOT_KNOWN`. Only `DBTIMEZONE` keeps a value from
  intake. No table can keep a clock function or accept differences.
* Identity values come from the global log: an identity column that an `INSERT ... VALUES` or
  `INSERT ... DEFAULT VALUES` leaves to PostgreSQL gets a marker per row, and the classified statement's identity target
  names the column, its explicit literals, and the producer parameters bound to it. `ClassifiedStatement.identityUse`
  turns it into the transaction log's identity column use. `IdentityCounterService` refuses with `TABLE_METADATA_NOT_KNOWN`
  until the column's counter is started from `IdentityStartingValues`, the larger of PostgreSQL's counter and the
  column's maximum on the reference.
* One rejected statement rejects the whole transaction.
* The producer comes from the token, never from the request body.
* A submission is acknowledged only after its whole transaction is
  committed in the log, and a retry with the same correlation ID returns
  the original acknowledgement without a second append
  (`req~producer-contract~3`).
* A transaction is routed to a partition bucket only if the partitioning
  safety rules hold; otherwise it goes to the global log
  (`req~safe-partitioning~2`).
* Partition resolution reads configured columns in their stored order and
  produces one transaction partition value or `null`
  (`req~resolve-transaction-partition~1`).
* An affected submission carries the routing version that selected its bucket.
  A stale-version refusal refreshes the committed routing and retries before
  the producer receives an outcome; correlation-ID lookup happens before
  routing, so it returns the original acknowledgement after a change. A
  concurrent retry committed in another log is a no-op when consolidation
  merges it into the global order (`req~partition-column-changes~1`).


Business rules of the domain classes, each specified by its dom item:

* the intake validation refuses what is known to fail before an acknowledgement, and says which rows a write names (`dom~intake-validation-domain-service~1`);
* a classified statement keeps its submitted and its rewritten text, and binds its fixed values in their positions (`dom~classified-statement~1`, a design decision);
* a column refuses only a value it certainly cannot store (`dom~column-type~1`);
* an identity target knows its largest value and the highest explicit value (`dom~identity-target~1`);
* the key requirement applies to every table but the exempted ones (`dom~key-requirement~1`);
* each non-deterministic function is pinned, generated per row, or taken from the settings (`dom~non-deterministic-function~1`);
* the statement clock gives each clock function its zone, kind, and precision (`dom~statement-clock~1`);
* in a character column, NULL and an empty string count as NULL (`dom~written-value~1`).
* a rejection reason says whether the client may repeat the refused transaction unchanged: only a refusal that waits for the gateway itself (`TABLE_METADATA_NOT_KNOWN`, `TIME_ZONE_RULES_NOT_KNOWN`, `REPLICABLE_SCHEMA_RECONCILING`) is retryable (`dom~rejection-reason~1`, an earlier issue).

* A replicable virtual schema is declared with `CREATE REPLICABLE VIRTUAL SCHEMA` and ended with `DROP REPLICABLE
  VIRTUAL SCHEMA`, each a logged configuration command at one journal position, and checked in this order:
  outside an open transaction (`VIRTUAL_SCHEMA_STATEMENT_IN_TRANSACTION`); only connections the gateway knows, the
  reference until `add-postgresql-database-subscriptions` (`REPLICABLE_SCHEMA_DATABASE_UNKNOWN`); a schema the access model
  does not declare (`REPLICABLE_SCHEMA_ALREADY_DECLARED`); a schema the reference does not hold is created in the
  client's own session, where PostgreSQL decides; a client whose PostgreSQL user holds `INSERT`, `UPDATE`, or `DELETE` on it
  (`VIRTUAL_SCHEMA_STATEMENT_NOT_PERMITTED`, a design decision); and an empty schema (`REPLICABLE_SCHEMA_NOT_EMPTY`). The
  declaration starts at structure version 1 in the state `RECONCILING` and is `READY` once the reference matches it;
  `CREATE` answers once it is `READY`, or once it is in the transaction log with `/* sgc: async */`.

## Lifecycle

A write statement exists only during its request: received → classified →
routed → appended (acknowledged with `202`) or rejected (`422`, or `503` while time zone
rules are not known yet, nothing logged), or refused (`401`, `403`).

## Domain Events

* Published: none. An accepted submission is an entry of the transaction log, which
  publishes no event.
* Consumed: none.

## Commands

Every command of the context's EventStorming diagrams, with the actor that issues it, the aggregate
it changes, the published events it leads to, and the failures it ends in.
`CommandArchitectureTest` keeps this table, the diagrams in [use cases](use_cases.md), the
[actors](../actors.md), the published events, and the code the same.

| Command | Issued by | Use case | Aggregate | Events | Fails with |
|---|---|---|---|---|---|
| `SubmitWriteStatement` | Producer | `write-submitter` | `LOG_TRANSACTION` | — | `Delegated`, `AccessDenied` |

## Policies

None: intake answers requests and reacts to no event.

## Named Rows and Log Formats

The intake validation says which rows each write names (**Named rows**): an `INSERT ... VALUES` names its rows and
values; an `UPDATE` or `DELETE` whose `WHERE` compares exactly the columns of the table's enabled primary key with
constants names its rows, at most one per key, and an `UPDATE` with only constant values also names its values; every
other write names no rows. A schema whose **Accepted writes** are `NAMED_ROWS` refuses a write that does not name its
rows and values with `ROWS_NOT_NAMED` (`req~accept-only-writes-that-name-their-rows~1`). The log format of each write is planned: canonical SQL when it is proven, rows when the reference must capture them, or a refusal with
`ROW_LIMIT_EXCEEDED` or `NOT_CHECKSUMMABLE`. A table without an enabled primary key takes no row
change, so a write to it stays SQL, and one that could only be stored as rows is refused with `ROWS_NOT_NAMED`.

The **Checksum classification domain service** (`dom~checksum-classification-domain-service~1`) gives every logged
write of an accepted transaction its **Checksum class** (value): `NAMED` when it names its rows and values, with the
exact row count of an `INSERT ... VALUES` and the named keys of an `UPDATE` or `DELETE`, whose actual count the reference
gives; `COMPUTED` for every other logged write, its checksum and count taken from the reference at apply; `CAPTURED`
has no write before row capture. A logged write that intake cannot describe gets the **Not checksummable reason**
`UNLISTED_FORM`. The **Write checksum** (value) carries it in the validation outcome; it refuses nothing, and the
checksum function and any refusal follow the strategy that a design decision selects (`compute-a-result-fingerprint-on-the-reference`).

## Code Mapping

`DomainModelSynchronizationArchitectureTest` compares this table with the code (ADR-18). The backlog issue that implements an element adds its row.

| Model element | Java type | Status | Attributes outside the type |
|---------------|-----------|--------|-----------------------------|
| IntakeValidationDomainService | `net.skycomposer.sgc.gateway.writeintake.domain.IntakeValidationDomainService` | IMPLEMENTED | stateless |
| IntakeRefusal | `net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal` | IMPLEMENTED | none |
| Bufferability | `net.skycomposer.sgc.gateway.writeintake.domain.Bufferability` | IMPLEMENTED | BUFFERABLE, NOT_BUFFERABLE, UNKNOWN |
| StructureLookup | `net.skycomposer.sgc.gateway.writeintake.domain.StructureLookup` | IMPLEMENTED | none |
| StructureView | `net.skycomposer.sgc.gateway.writeintake.domain.StructureView` | IMPLEMENTED | the cached catalog reads behind it |
| IntakeValidatorUseCase | `net.skycomposer.sgc.gateway.writeintake.application.service.IntakeValidatorUseCase` | IMPLEMENTED | none |
| AsynchronousTransaction | `net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction` | IMPLEMENTED | none |
| AsynchronousWriteAcceptanceDomainService | `net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousWriteAcceptanceDomainService` | IMPLEMENTED | stateless; the form of a write (`E-SGC-93`) and the backlog limit (`E-SGC-95`) |
| BufferAcceptance | `net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance` | IMPLEMENTED | none |
| RememberedKey | `net.skycomposer.sgc.gateway.writeintake.domain.RememberedKey` | IMPLEMENTED | the remembered keys of the instance group's state |
| ProducerSessions | `net.skycomposer.sgc.gateway.writeintake.domain.ProducerSessions` | IMPLEMENTED | the producer sessions of the instance group's state |
| ProducerMark | `net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark` | IMPLEMENTED | the producer of a batch's entry in the instance group |
| KnownTransaction | `net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction` | IMPLEMENTED | the last 100,000 asynchronous transactions of the instance group's state |
| RecordedOutcome | `net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome` | IMPLEMENTED | the apply's record of a transaction's row counts or SQLSTATE |
| AsynchronousOutcome | `net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousOutcome` | IMPLEMENTED | a row of `SHOW GATEWAY OUTCOME` |
| OutcomeReport | `net.skycomposer.sgc.gateway.writeintake.domain.OutcomeReport` | IMPLEMENTED | the answer to `SHOW GATEWAY OUTCOME`, its wait and refusals |
| AsynchronousOutcomeReporterUseCase | `net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousOutcomeReporterUseCase` | IMPLEMENTED | `uc~write-intake.asynchronous-outcome-reporter~1` |
| BufferedWriteLog | `net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog` | IMPLEMENTED | the batches in object storage and their metadata in the instance group; the backlog follows |
| TransactionLogCompaction | `net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.TransactionLogCompaction` | IMPLEMENTED | the per-log objects of an exclusive log, the switch of its index, and its rebuild (ADR-156) |
| AsynchronousWriteAcceptorUseCase | `net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousWriteAcceptorUseCase` | IMPLEMENTED | the registration check of a schema; the write log follows |

## Specifications and Requirements

* Requirements and the scenarios that prove them: [feature](feature.md) (`feat~write-intake~1`).
* Use cases, actors, and their scenarios: [use cases](use_cases.md).
* Notes: `req~safe-ddl~5` covers the classification of DDL; log apply
  runs the scripts at their markers on each database.

## Glossary, Entity Model, and Use Cases

* [Glossary](glossary.md): the ubiquitous language of this context.
* [Entity Model](entity_model_relationship.md): its ER diagram and entity
  attributes.
* [Use Cases](use_cases.md): its use cases with their EventStorming
  diagrams and specifications.
