# Statement Intake Domain Model

Module: sgc-gateway (`intake`). Statement Intake serves the wire protocol of the reference database (the PostgreSQL protocol v3 for now, through the database plugin), opens each session with the client's own login, passes every SQL statement through unchanged, so that clients use their usual drivers and tools and change only the host, and translates event-sourcing messages into the same SQL the generated repositories run.

Status: specified; the routing by schema configuration and the PostgreSQL pass-through with the client's own login are implemented. The building blocks follow ADR-20 (hexagonal layers) and ADR-42 (jMolecules); use cases coordinate and the rules live in the domain model (ADR-19).

## Building Blocks

See the [glossary](glossary.md) for every term and the [entity model](entity_model_relationship.md) for their relationships.

**Own asynchronous writes** (value object, `dom~own-asynchronous-writes~1`): what a session keeps of its asynchronous
transactions whose apply it has not seen yet, the last write-log position per schema; a read or a synchronous statement
waits for the schemas it names, outside any transaction of the configuration database, until the applied position that
the instance group carries to every instance reaches it, and after `sgc.gateway.buffer.read-your-writes-timeout` a read
runs with `W-SGC-120` and any other statement is refused with `E-SGC-121` (ADR-180,
`read-your-asynchronous-writes-in-the-same-session`).

**Read floor** (value object, `dom~read-floor~1`): the lowest position a session's next read of an exclusive
replicable virtual schema may come from, raised by its writes and its read boundaries and never lowered; a database
admits a read at or past it and within the session's accepted lag. The statement router tries the subscribers first for
a session of the gateway's protocol whose login it can open again, and the reference for any other
(`route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`).

**Write mode marker** (value object, `dom~write-mode-marker~1`): the leading `sgc:` comment of a statement that
chooses its transaction's write mode, `SYNCHRONOUS` or `ASYNCHRONOUS`, and may carry its idempotency key; the router
takes the write mode with the schemas' configurations (maintainer, 2026-12-14: the marker lives with the router, and
the write intake reads the key from what intake passes on).

**Exclusive declaration** (value object, decided by `dom~schema-declaration-domain-service~1`): the outcome of
`CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA`, decided from one database inspection per database the statement names:
either the schema declared with each database's state and the warnings of its change capture, or the refusal of the
first unfit database. A database inspection is read through the reference's catalog login and the declarer's own
session; the declaration is a row of `sgc_gateway_schema` with one row per database (ADR-173, ADR-77).

**Pinned write** (value object): a write into an exclusive replicable virtual schema as intake decided it, from the
database provider's rewrite (ADR-214): its rewritten text with a typed slot per pinned value, the pinned values in slot
order, the table it writes with the privileges it needs, its route, and the session's settings; or the refusal of what
cannot be kept the same, with its rule (`dom~replicated-write-pinner-domain-service~1`). Every clock
function of one transaction shares the slot of its acceptance time; a preview answers it as one row
(`keep-replicated-writes-the-same-on-every-database`, maintainer, 2026-12-22, start of GH-106).

**Exclusive write** (value object): a pinned write, or a structure change, of an exclusive replicable virtual schema on
its way into the schema's transaction log: its pinned write, its write mode (answered from its outcome, or with
`/* sgc: async */` once the log holds it), its idempotency key, and its deadline. It is answered only from the outcome
every instance reads, never from a local timer
(`write-an-exclusive-replicable-virtual-schema-through-its-transaction-log`, E1 to E4, maintainer, 2026-12-22, start of
GH-108).

**Long read** (entity, `dom~long-read~1`): a read a client submitted to run later and fetches by its query ID
(`run-long-reads-asynchronously-and-fetch-their-results-later`, ADR-144). It is a row of a plain table of the gateway's
configuration schema, written through its own transaction log (ADR-77), so every instance reports and fetches it; its
result is an unlogged table of the schema `sgc_results`, owned by the submitting login. It runs on a session of the
client's own login, kept for it by the instance that holds its lease; its states are `submitted`, `running`,
`completed`, `failed`, `cancelled`, and `expired`. The `long-read-runner` use case submits, follows, fetches, and
cancels it; the rules live in the entity (ADR-19).

## Code Mapping

`DomainModelSynchronizationArchitectureTest` compares this table with the code (ADR-18). `PLANNED` rows have no type yet; the issue that adds a type changes its row to `IMPLEMENTED`.

| Model element | Java type | Status | Attributes outside the type |
|---------------|-----------|--------|-----------------------------|
| ClientSession | `net.skycomposer.sgc.gateway.intake.domain.ClientSession` | IMPLEMENTED | client login and connection, held by the plugin's relay |
| ReferenceDatabase | `net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase` | IMPLEMENTED | certificate |
| DatabaseProviderCatalog | `net.skycomposer.sgc.gateway.intake.domain.DatabaseProviderCatalog` | IMPLEMENTED | decided at startup |
| ProviderDiscovery | `net.skycomposer.sgc.gateway.intake.domain.ProviderDiscovery` | IMPLEMENTED | Found, Broken |
| DatabaseProviderFinder | `net.skycomposer.sgc.gateway.intake.application.service.DatabaseProviderFinderUseCase` | IMPLEMENTED | find at startup, providers |
| DatabaseProvider | `net.skycomposer.sgc.database.spi.DatabaseProvider` | IMPLEMENTED | name, capabilities, open, optional parts |
| ProviderSession | `net.skycomposer.sgc.database.spi.ProviderSession` | IMPLEMENTED | execute, batch, prepare, metadata, transactions, cancel |
| LoginCredentials | `net.skycomposer.sgc.database.spi.LoginCredentials` | IMPLEMENTED | Password, Token |
| ClientSessionOpener | `net.skycomposer.sgc.gateway.intake.application.service.ClientSessionOpenerUseCase` | IMPLEMENTED | open, references |
| StatementForwarder | `net.skycomposer.sgc.gateway.intake.application.service.StatementForwarderUseCase` | IMPLEMENTED | admit |
| WireProtocolServer | `net.skycomposer.sgc.database.spi.WireProtocolServer` | IMPLEMENTED | name, application protocols, open, serve, logins |
| ConnectionOpening | `net.skycomposer.sgc.database.spi.ConnectionOpening` | IMPLEMENTED | step, consumed, answer |
| ProtocolSession | `net.skycomposer.sgc.database.spi.ProtocolSession` | IMPLEMENTED | reference TLS, threads, login timeout, open, references, refusal, admit token login |
| LoginForwarder | `net.skycomposer.sgc.database.spi.LoginForwarder` | IMPLEMENTED | forward |
| ReferenceEndpoint | `net.skycomposer.sgc.database.spi.ReferenceEndpoint` | IMPLEMENTED | name, host, port, database |
| MessageTranslator | `net.skycomposer.sgc.gateway.intake.application.service.MessageTranslatorUseCase` | PLANNED | translate, store |
| ConnectionPool | `net.skycomposer.sgc.gateway.intake.domain.ConnectionPool` | PLANNED | login identity, bound, idle connections |
| StatementRoute | `net.skycomposer.sgc.gateway.intake.domain.StatementRoute` | PLANNED | statement class, session's last write position, target database |
| PublishedDomainSchema | `net.skycomposer.sgc.gateway.intake.domain.PublishedDomainSchema` | PLANNED | schema, version (an event-sourced aggregate) |
| ReadFloor | `net.skycomposer.sgc.gateway.intake.domain.ReadFloor` | IMPLEMENTED | per session of the gateway's protocol |
| StatementRouterDomainService | `net.skycomposer.sgc.gateway.intake.domain.StatementRouterDomainService` | IMPLEMENTED | route |
| StatementRouter | `net.skycomposer.sgc.gateway.intake.application.service.StatementRouterUseCase` | IMPLEMENTED | route a read of an exclusive schema, through `ReadRouter`; the applied positions through `ReadPositions` |
| SchemaConfiguration | `net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration` | IMPLEMENTED | schema, mode, reference |
| SchemaDeclaration | `net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration` | IMPLEMENTED | configuration, declared by, declared at, database states |
| GatewayStatement | `net.skycomposer.sgc.gateway.intake.domain.GatewayStatement` | IMPLEMENTED | removed (create, drop), show, declare exclusive, end exclusive |
| ListedSchema | `net.skycomposer.sgc.gateway.intake.domain.ListedSchema` | IMPLEMENTED | configuration, declared by (only to the declarer), declared at |
| SchemaListing | `net.skycomposer.sgc.gateway.intake.domain.SchemaListing` | IMPLEMENTED | listed, refused |
| SessionFacts | `net.skycomposer.sgc.gateway.intake.domain.SessionFacts` | IMPLEMENTED | role, in transaction, usable schemas |
| SchemaDeclarationDomainService | `net.skycomposer.sgc.gateway.intake.domain.SchemaDeclarationDomainService` | IMPLEMENTED | refuse, list, declare exclusive, state, end |
| SchemaDeclarer | `net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase` | IMPLEMENTED | refuse a removed declaration |
| SchemaLister | `net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase` | IMPLEMENTED | list |
| GatewayAnswer | `net.skycomposer.sgc.database.spi.GatewayAnswer` | IMPLEMENTED | completed, rows, refused |
| ClientSessionAccess | `net.skycomposer.sgc.database.spi.ClientSessionAccess` | IMPLEMENTED | facts |
| SchemaMode | `net.skycomposer.sgc.gateway.intake.domain.SchemaMode` | IMPLEMENTED | PASS_THROUGH, BUFFERED, REPLICABLE, EXCLUSIVE_REPLICABLE |
| DatabaseInspection | `net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection` | IMPLEMENTED | database, answered, schema held, declarer may declare, tables, other writers, capture problems |
| DatabaseState | `net.skycomposer.sgc.gateway.intake.domain.DatabaseState` | IMPLEMENTED | READY, UNREACHABLE, DEVIATING |
| ExclusiveDeclaration | `net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration` | IMPLEMENTED | declared (states per database, warnings), refused |
| ExclusiveSchemaDeclarer | `net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase` | IMPLEMENTED | declare, end, check readiness |
| PinnedWrite | `net.skycomposer.sgc.gateway.intake.domain.PinnedWrite` | IMPLEMENTED | rewritten statement, pinned values, table, privileges, route, session settings |
| PinnedValue | `net.skycomposer.sgc.gateway.intake.domain.PinnedValue` | IMPLEMENTED | slot, kind, what it replaces, session value |
| PinDecision | `net.skycomposer.sgc.gateway.intake.domain.PinDecision` | IMPLEMENTED | pinned write, or refusal with its rule |
| ReplicatedWritePinnerDomainService | `net.skycomposer.sgc.gateway.intake.domain.ReplicatedWritePinnerDomainService` | IMPLEMENTED | decide, authorize |
| ReplicatedWritePinner | `net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase` | IMPLEMENTED | preview |
| ExclusiveWrite | `net.skycomposer.sgc.gateway.intake.domain.ExclusiveWrite` | PLANNED | pinned write, write mode, idempotency key, deadline |
| ExclusiveWriteSubmitter | `net.skycomposer.sgc.gateway.intake.application.service.ExclusiveWriteSubmitterUseCase` | PLANNED | submit, answer from the outcome |
| ProtocolSessions | `net.skycomposer.sgc.gateway.intake.domain.ProtocolSessions` | IMPLEMENTED | open sessions and drain start, held by the keeper |
| ProtocolSessionKeeper | `net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase` | IMPLEMENTED | lease, drain, end due, resume |
| NeutralProtocolAdmission | `net.skycomposer.sgc.gateway.intake.domain.NeutralProtocolAdmission` | IMPLEMENTED | allowed origins and served protocol versions |
| NeutralProtocolSessionServer | `net.skycomposer.sgc.gateway.intake.application.service.NeutralProtocolSessionServerUseCase` | IMPLEMENTED | log in, then the session's commands on the provider |
| JdbcDriver | `net.skycomposer.sgc.jdbc.SgcDriver` | IMPLEMENTED | connect by URL; the connection, statements, results, and metadata over the neutral protocol, on the client |
| SessionLease | `net.skycomposer.sgc.database.spi.SessionLease` | IMPLEMENTED | refusal, end, in transaction, close |
| Route | `net.skycomposer.sgc.gateway.intake.domain.Route` | IMPLEMENTED | PASS_THROUGH, BUFFER, REPLICATE, REFUSE |
| WriteMode | `net.skycomposer.sgc.gateway.intake.domain.WriteMode` | IMPLEMENTED | SYNCHRONOUS, ASYNCHRONOUS |
| WriteModeMarker | `net.skycomposer.sgc.gateway.intake.domain.WriteModeMarker` | IMPLEMENTED | mode, idempotency key, producer, deadline |
| OwnAsynchronousWrites | `net.skycomposer.sgc.gateway.intake.domain.OwnAsynchronousWrites` | IMPLEMENTED | committed, awaited by, applied, late answer |
| RouteDecision | `net.skycomposer.sgc.gateway.intake.domain.RouteDecision` | IMPLEMENTED | route, reference, refusal |
| StatementRouteResolver | `net.skycomposer.sgc.gateway.intake.application.service.StatementRouteResolverUseCase` | IMPLEMENTED | resolve |
| StatementAnalyzer | `net.skycomposer.sgc.database.spi.StatementAnalyzer` | IMPLEMENTED | name, analyze |
| StatementAnalysis | `net.skycomposer.sgc.database.spi.StatementAnalysis` | IMPLEMENTED | kind, relations |
| LongRead | `net.skycomposer.sgc.gateway.intake.domain.LongRead` | IMPLEMENTED | query ID, key, login, SQL, state, start, end, row count, lease |
| LongReadState | `net.skycomposer.sgc.gateway.intake.domain.LongReadState` | IMPLEMENTED | SUBMITTED, RUNNING, COMPLETED, FAILED, CANCELLED, EXPIRED |
| LongReadAdmission | `net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission` | IMPLEMENTED | the limit per login, a resend by its key, a changed role |
| LongReadLease | `net.skycomposer.sgc.gateway.intake.domain.LongReadLease` | IMPLEMENTED | the instance that runs a read, until its lease ends |
| StoredLongRead | `net.skycomposer.sgc.gateway.intake.domain.StoredLongRead` | IMPLEMENTED | a read with its reference, its result's columns, and whether its result was dropped |
| LongReadRunner | `net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase` | PLANNED | submit, status, result, cancel, expire |
