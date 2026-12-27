# Resolved Issues

## Considered and not pursued

* From the review of an actor runtime on Kubernetes (maintainer, 2026-12-24): releasing an idle session's connection is
  owned by `serve-many-sessions-with-few-database-connections`, which pools connections per login. Separate stores by their rate of change,
  secrets kept outside the workload, verified content, and an explicit sync or async durability are already covered
  (ADR-77, ADR-58, the chained checksum, ADR-149); VM-grade sandboxes do not apply, since the gateway runs no client
  code.

* **Virtual and external schemas served by the gateway.** Out of scope; reads are the database's own SQL (ADR-83).
* **An object-relational mapper.** Repositories and DDL are generated at build time from the domain model (ADR-72).
* **Commands sent as messages to the gateway.** Messages carry events with an expected version; commands stay in the
  application's aggregates (`publish-domain-schemas-and-translate-event-sourcing-messages`).
* **Extension syntax such as `AS OF TIMESTAMP` in OS-1.** Plain SQL on validity periods comes first; the syntax is
  OS-3 (`query-state-as-of-a-time-with-extension-syntax`).
* **Logical types over serialization formats (Avro, Protobuf, JSON), a separate catalog of definitions, and federated
  reads across different stores** (Robert Yokota, "The Streamhouse as a Logical Database", 2026-12-23). The gateway
  stores SQL and passes it through unchanged, its definitions live in the configuration tables (ADR-77), and reads
  stay the database's own SQL; adopted instead: the read boundary and freshness contract, a subscriber added by one
  declaration, and stable column identities (maintainer, 2026-12-23: "confirm all").

## Decided: the gap review of GH-113 (2026-12-24)

* The reference's exclusions outlive the instance group's outcome
  window, a follower halts at a failure the reference did not have, a dead letter is retried by appending its writes,
  and the dead letters have a retention (`keep-a-dead-letter-log-of-the-transaction-logs-apply`); the halt tables and
  the per-client halt moved to `dead-letter-a-replicated-transaction-and-park-its-key`, and the per-database checksum
  stays with ADR-80's issue.
* **Stage times of `SHOW GATEWAY OUTCOME`:** moved from GH-113 to `view-the-log-status-and-apply-history`, because
  the gateway keeps one applied position for all databases of a schema and the stage times need each database's applied
  position and time in the instance group (maintainer, 2026-12-24: "confirm c").

## Reviewed: Microservice Design and Event-Driven Architecture (2026-12-07)

Two chapters of a book on cloud application architecture, confirmed by the maintainer. The client and the gateway are
not split into microservices, but every context works as one would.

* Event Storming derives each context's model from its scenarios (ADR-122): the `reconcile-domain-model` skill and
  `generate-the-aggregate-model-from-the-domain-specification`.
* The timeline maps to generated, annotated code, including the bases of policies (ADR-82): `sync-domain-model`,
  `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`, `group-event-handlers-into-consumer-groups`.
* Contexts work as microservices (`constr~contexts-work-as-microservices~1`, ADR-126); Rewind Bank has the contexts
  `accounts`, `transfers`, and `notifications`: `keep-every-bounded-context-ready-to-run-as-its-own-service`.
* The Event API is generated per context as an AsyncAPI document (ADR-123), and published messages are thin
  projections (ADR-125): `publish-the-event-api-of-each-context`.
* An anti-corruption layer guards every foreign boundary (ADR-124): `publish-domain-schemas-and-translate-event-sourcing-messages`.
* Sizing and domain services: the `design-domain-architecture` and `specify-domain-classes` skills.
* A correction can be previewed before it is applied: `preview-a-correction-before-applying-it`.
* Not pursued: separate deployables, several event backbones with bridges, a choice of message broker (the outbox and
  channels decide it, ADR-78), synchronous orchestration between contexts (ADR-47), and new words for event notifiers
  and reactive components (the skills map them onto channels, consumer groups, policies, and process managers).

## Reviewed: Data Mesh foundations (2026-12-07)

The four principles (domain ownership, data as a product, a self-serve platform, federated computational governance),
confirmed by the maintainer. The composer and the gateway are the self-serve platform: one annotated model gives each
context its data product.

* Data products per context with declared ports, service levels, and lineage (ADR-127), and a catalog served as SQL
  and kept as events (ADR-129): `describe-every-context-as-a-data-product-in-a-catalog`, with Rewind Bank's
  `reporting` context and `daily-balances`.
* A versioned SQL schema of published views per context (ADR-128): `publish-a-versioned-sql-schema-of-each-context`.
* Business time beside recorded time (ADR-130): `record-the-business-time-of-every-event`, and as-of on both axes in
  `answer-as-of-queries-across-aggregates-from-point-in-time-tables`.
* Measured service levels: `measure-the-service-levels-of-every-data-product`, with the replication lag in
  `replicate-a-journaled-schema-to-a-subscriber-database`.
* Governance as code for personal data (`constr~personal-data-can-be-forgotten~1`, ADR-131):
  `forget-personal-data-in-an-append-only-log` (OS-2).
* Not pursued: a central data lake or warehouse (replicas and published ports serve it), a separate analytics
  platform, and team or organization changes.

## Decided: the web server and the platform of the gateway (2026-12-07)

* The gateway runs on embedded Jetty with HTTP/2 behind Traefik, as already accepted from a measured evaluation, not on
  Tomcat (ADR-132). The wire protocol goes through Traefik's own TCP entry point with TLS passed through to a protocol
  connector on each instance's Jetty (ADR-133, `pass-postgresql-statements-through-with-the-clients-own-login`), and
  Keycloak's tokens reach the REST API on Jetty through Traefik with HTTP/2, with a separate audience for the protocol
  (ADR-61, `log-in-with-an-openid-token-through-the-postgresql-protocol`).
* The Spring Modulith event registry, the module documentation, the API documentation, and the general architecture
  tests come with `adopt-the-spring-platform-and-the-general-architecture-tests` (001.1); tests of domain and REST code
  join the issues that first add that code.

## Decided: secrets, the testing framework, and the planning gaps of 001.1 (2026-12-07)

* Every secret is a secret reference read from Vault with an AppRole login, rotated without a restart (ADR-137,
  `read-every-secret-through-secret-references-from-vault`, 001.2).
* The integration tests use the reference testing framework: groups by Docker environment (`Keycloak`,
  `ReverseProxy`), `BuildLock` and `OncePerBuildPurge` in `target/`, `TestNetwork`, `DatabaseCollisions`,
  `FreshDatabaseSetup`, and `Canary` (ADR-35; issues 002, 001.1, 012).
* Module events use Spring Modulith's publication registry as the one agreed exception until the generated outbox
  replaces it (ADR-134, superseded in 006); JVM defaults and sensitive data get their decisions (ADR-135, ADR-136).
* An application may log in with its client ID and client secret, which the gateway exchanges with Keycloak and never
  stores (ADR-58, `log-in-with-an-openid-token-through-the-postgresql-protocol`).

## Reversed: asynchronous writes and buffering (2026-12-07)

Earlier not pursued ("a buffered transaction log with asynchronous SQL in the gateway"); the maintainer changed the
decision: a schema may use the gateway as a durable buffer for asynchronous writes, chosen per transaction
(`buffer-asynchronous-writes-of-a-schema-in-the-gateway`, `write-synchronously-and-asynchronously-with-three-clients`),
and long reads run asynchronously with results fetched later (`run-long-reads-asynchronously-and-fetch-their-results-later`,
ADR-144).
Replication still reads committed transactions (ADR-62, ADR-80); a buffered schema is not journaled for replication.

## Decided: Keycloak authorization, the test environment, and the demo (2026-12-07)

After the reference setup the maintainer named: Keycloak admits clients by the role `sgc-gateway-client`, and
PostgreSQL alone authorizes by each client role's grants, with no delegation role (`authorize-clients-with-keycloak-roles-and-postgresql-grants`,
superseded in part on the same day, below); realm roles for the administration API
(`secure-the-administration-api-with-keycloak-roles`); one realm file for the tests and the demo, a shared reused
Keycloak, and Vault in the test environment (`share-a-real-keycloak-and-vault-in-the-test-environment`); Keycloak with
that realm and Vault in the demo (`run-the-first-orientation-scenario-with-rewind-bank`).

## Decided: the plan-wide review of the merge of GH-1 (2026-12-07)

* P1: the decisions of 014.5 and 031 exist as ADR-138 to ADR-143 (`proposed`).
* P2: the protocol connector has its own thread pool and session limit (012).
* P3: a draining instance stops accepting protocol connections, because Traefik's TCP probe sees only the port
  (ADR-133, 012, 025).
* P4: the demo and the deployment view include Vault (025).
* P5: 012 depends on `read-every-secret-through-secret-references-from-vault`.

## Decided: follow the reference path for PostgreSQL first, event sourcing afterwards (2026-12-07)

The maintainer: the gateway delegates authorization to the database and uses Keycloak as the authorization server, as the
reference setup finished, and the plan follows its finished path for PostgreSQL before the event-sourcing side starts.

* `PLAN.md` names the next issues in that order: the platform, secrets, the test environment, error codes, the threat
  model, degraded operation, the REST foundation, the administration API's roles, the HTTP/2 proof on Jetty through
  Traefik, secret rotation, leader-only jobs, the schema configuration, the driver probe, the pass-through, the
  readiness grant check, the OpenID login probe, the token login, admission, DBA fixtures, and the change-visibility
  probe.
* PostgreSQL authorizes and the DBA grants; Keycloak issues tokens and admits; no delegation role and no `SET ROLE`
  (ADR-58, ADR-61, ADR-145). The grant snapshot is needed only for asynchronous writes (ADR-146, 014.7).
* The target after that: replicable schemas, as the reference aims, with annotations that turn a replicable schema into
  a time-series schema powered by event sourcing (the composer issues from `describe-aggregates-with-annotations-and-
  compile-a-domain-schema` on, and `replicate-a-journaled-schema-to-a-subscriber-database`).

## Decided: the JDBC driver first, over pluggable database providers (2026-12-07)

* High priority: the gateway's own JDBC driver with Keycloak login, a thin driver over a database-neutral protocol on
  WebSocket, as the reference setup does for its database (ADR-152, ADR-153, superseding ADR-107), right after the
  probes of the drivers and of PostgreSQL's OpenID login.
* Every database interaction, the OpenID login included, is a pluggable provider (ADR-151); PostgreSQL is the first.
* OS-2: Apache Iceberg keeps the event history, and PostgreSQL is its analytical backup
  (`keep-the-event-history-in-iceberg-through-any-rest-catalog`).

## Decided: Iceberg through any REST catalog, and the consistency audit of GH-1 (2026-12-07)

* Iceberg is reached only through the REST Catalog specification, with multi-table transactions required; the gateway
  is the SQL engine (Calcite); writes are buffered and batched; the data lives in object storage (S3, SeaweedFS), never on
  EBS (ADR-154). Issue 033 is split into the catalog probe and four slices (033 to 033.4).
* Audit A1 to A6: the C4 views and the building blocks follow ADR-151 to ADR-153 and show Traefik, Jetty, and Vault;
  `DomainClassCucumberTest` belongs to 005.1 and `GatewayCucumberIT` to 011.1; the smoke set names when each test
  arrives; `AGENTS.md` describes the driver, the authorizing database, and the providers; 001.2 replaces the
  environment credentials.

## Decided: the gateway as the Iceberg catalog, and state checkpoints (2026-12-07)

* The gateway is the Iceberg catalog, with its pointers in the analytical PostgreSQL database; a save writes its files to
  object storage, then commits the pointer swaps, the state, the idempotency keys, and the outbox in one PostgreSQL
  transaction; the gateway is the only engine and reader; permissions mirror the analytical tables' grants; no history
  copy in PostgreSQL; the analytical schema is replicable. External catalogs, Iceberg's JDBC catalog, and Spark or DuckDB
  as clients are rejected (ADR-154, issues 033 to 033.5, 001.3).
* State checkpoints are written by the partition's owner by the aggregate's policy, committed like a save, each with the
  event position it covers (ADR-110, issues 009.7, 009.4, 028, 033.4, the glossary).

## Decided: object storage behind one port (2026-12-07)

* As on the reference path: the filesystem in unit and integration tests, SeaweedFS in Testcontainers tests and the local
  Compose environment, Amazon S3 in the AWS demo, one contract test across the three; MinIO is not used (ADR-155, issue
  033).

## Decided: replicable virtual schemas based on a customer's Iceberg installation (2026-12-07)

* Replaces the gateway-as-catalog design recorded earlier the same day: the customer's REST catalog keeps the tables,
  `CREATE REPLICABLE VIRTUAL SCHEMA ... BASED ON ICEBERG` copies a snapshot into the PostgreSQL reference and
  subscribers, the Iceberg transaction log decides every write, and the PostgreSQL databases follow it in log order
  with chained checksums (ADR-154).
* The demo works in OS-1, after the PostgreSQL path: issues 033 to 033.3 (OS-1), 033.4 (OS-2). The demo and container
  tests run Apache Polaris on SeaweedFS. The gateway's own SQL engine and the read-only catalog for external engines are
  dropped, because the customer's catalog already serves its own engines.

## Decided: replicable virtual schemas with their own transaction log (2026-12-07)

* Replaces the previous entry of the same day: `BASED ON ICEBERG` only copies a customer's namespace once; the schema has
  its own transaction log in object storage, written only through the gateway, in the proprietary format (the first
  demo) or the Iceberg-compatible format with the gateway's own catalog; the PostgreSQL adapters of both formats form the
  module `sgc-database-postgresql-transaction-logs` of the PostgreSQL provider's distribution (ADR-154, ADR-156).
* The proprietary log is also the log of journaled schemas (`replicate-a-journaled-schema-to-a-subscriber-database`);
  ADR-62 is superseded. Issues 033 to 033.4 (OS-1), 033.5 (OS-2).

## Decided: review of Cloud Application Architecture Patterns, chapters 6 and 7 (2026-12-08)

* Event-driven architecture and cloud-native storage are already covered by ADR-53, ADR-73, ADR-78, ADR-84, ADR-93,
  ADR-101, ADR-109, ADR-110, ADR-114 to ADR-118, ADR-123, ADR-125, ADR-126, ADR-128, ADR-139, and ADR-151.
* G1: ADR-161 gets a `gateway` mode for managed databases, whose server key the operator never holds (012).
* G2: `constr~managed-postgresql-supported~1`: no superuser, no `ALTER SYSTEM`, no server key (012, 018).
* G3: `constr~configuration-database-durable-on-failover~1`: a synchronous standby in production (001.4).
* G4: ADR-53: no policy depends on the order of the listeners of its event.
* G5: ADR-162: process steps run at least once and take effect once, with the guarantees of a BPMN engine and no engine
  (010.2).
* S1: a database role per bounded context of the gateway (014.6).
* Not pursued: separate brokers and enterprise backbones, document, key-value, and graph databases, and broker
  retention.

## Decided: OWASP review, and security findings become threats (2026-12-08)

The maintainer asked for an OWASP check that adds every missing security concern. The OWASP Top 10 (2021) and API
Security Top 10 (2023) are mapped to the assessment areas (ADR-167, `OwaspMappingArchitectureTest`), with two new
threats covered by existing decisions (an altered replicated transaction, ADR-80; a client exhausting the gateway's
resources, ADR-86 and ADR-143) and open threats owned by existing backlog issues. A finding of a security check that
is not a confirmed false positive becomes a threat with its decision (ADR-168, kept by the merge review). The trace
rules are ADRs with their own tests (ADR-166, `TraceRulesArchitectureTest`; ADR-9; ADR-165, `SecretScanArchitectureTest`).

## Decided: every decision and threat traces upward (2026-12-08)

The maintainer replaced the interim rule that threats are root items: a threat covers what it endangers (a security
requirement, a constraint, or the ADR whose protection it attacks), a decision covers a requirement, constraint, threat,
or broader ADR, a constraint is the root and covers nothing, and every covered item lists the covering type in its
`Needs` (ADR-166). An ADR has its `Covers` from the start and gains its evidence needs when promoted to `draft`. The six
threats now cover two security requirements and three constraints; `constr~architecture-decision-evidence~1` needs only
its decisions, and its tests trace to ADR-166. Applied in this pull request instead of a backlog issue (maintainer). A draft or approved ADR needs at least one of `utest` or `itest`, and `impl` only where production code carries the
decision, never as a placeholder: ADR-7 now needs `scn, utest`, proven by `CucumberSuitesArchitectureTest`, and its
`impl` tags left the test runners.

## Decided: requirements, threats, and decisions as trace rules (2026-12-08)

The maintainer set the trace rules of `AGENTS.md`: a requirement lives in its context, in `requirements/global/`, or in
`requirements/security/`, and needs `scn` plus `dsn` when a decision covers it; a constraint and a threat need `dsn`;
a decision covers at least one requirement, constraint, or threat, never nothing. The old rule that a decision never
covers a requirement is gone. The security assessment became nine documents of one shape (ADR-163), checked by
`SecurityAssessmentArchitectureTest`, with a threat model row per threat; its mitigations are ADRs (ADR-161, ADR-35,
ADR-58, ADR-145, ADR-136, and the new ADR-164 and ADR-165), and the skill is `maintain-security-requirements`
(`constr~every-change-is-security-assessed~1`). No requirement had to move: every existing one belongs to a context.

## Decided: TLS in both directions, security considerations, and secret scanning (2026-12-08)

* The test environment has its own CA, the shared PostgreSQL accepts TLS only, and the driver probe proves `verify-full`
  on both sides of the relay (ADR-35, ADR-161, issue 012.2); issue 012 follows right after 012.2.
* Token logins use Percona's validator with a database-only scope in place of the audience check (012.2).
* Security requirements are documents of their own: `doc/design/security_considerations.md` with nine areas, threats as
  `thrt~` items that mitigations cover, kept current by `maintain-security-requirements` and completed by 001.3.
* gitleaks scans staged changes in the pre-commit hook and the branch's commits before a merge
  (`constr~no-secrets-in-the-repository~1`); an OWASP ZAP baseline scan of the REST API goes to 001.5.

## Decided: the pass-through slice of issue 012 (2026-12-09)

The gap review of `pass-postgresql-statements-through-with-the-clients-own-login`, confirmed by the maintainer (G1 to
G8): its demo slice is plain SQL through the gateway, and `AggregateTransactionIT` through the gateway moves to 007;
references are settings (`sgc.gateway.references.<name>.url`) chosen by the startup `database` parameter; the session's
schema is asked from the database after the login and after every change of the search path; a refused route answers
with SQLSTATE `0A000`, `E-SGC-20` or `E-SGC-21`, and discards until `Sync`; Traefik, the session limit and drain, key
store rotation, and the `gateway` channel-binding mode move to the new 012.5
`serve-the-postgresql-protocol-through-traefik-and-drain-it`, after 013; `FreshDatabaseSetup` and the managed-PostgreSQL
settings move to 013.4; a canary test keeps secrets in statements out of every output, and one conformance corpus runs
directly and through the gateway, with the user guide's page "Works exactly as with PostgreSQL".

## Decided: the gap review of `declare-gateway-schemas-with-sql` (2026-12-09)

The maintainer confirmed all nine findings of the gap review of issue 012.1 (GH-29), answered from the reference
project's implementation where it had one:

* G1: the gateway's own ANTLR grammar recognizes its statements (ADR-66, promoted by this issue); the plugin hands each
  simple query and `Parse` to `ProtocolSession.gatewayStatement` and answers in PostgreSQL's format, in the simple and
  the extended protocol.
* G2: the owner or the DBA, decided in the client's own session with `pg_has_role(current_user, nspowner, 'MEMBER')`;
  a refusal answers `42501`.
* G3: a schema that does not exist yet is created in the client's own session.
* G4: a gateway statement inside a transaction is refused with `25001`.
* G5: `AT` names the session's own reference, or is left out.
* G6: migration `V4` makes the audit's `mode_after` and `reference_after` nullable, so a drop is audited.
* G7: a second declaration is refused with `42710`, a drop of an undeclared schema with `3F000`.
* G8: only pass-through declarations become SQL; `BUFFERED` and `REPLICABLE` declarations stay fixture rows until their
  issues, as the reference project did.
* G9: `SHOW GATEWAY SCHEMAS` answers `schema`, `mode`, `reference`, `declared_by`, and `declared_at`; the requirement
  `req~declare-each-schemas-configuration~1` has the use cases `schema-declarer` and `schema-lister`.

## Reviewed: time-series database patterns (2026-12-09)

The maintainer asked to use the established patterns of time-series databases. Read: the InfluxDB 3 storage-engine
documentation and system-architecture article. Not read, because their hosts refused automated downloads: Snodgrass,
*Developing Time-Oriented Database Applications in SQL*, and Dunning and Friedman, *Time Series Databases*.

* Two tiers, day partitions as Parquet files in object storage, a PostgreSQL catalog, a compactor: ADR-179,
  `keep-each-aggregates-event-history-in-s3-compatible-object-storage`.
* Rewinds and corrections as bitemporal facts (valid and transaction time): ADR-74, ADR-174,
  `evolve-business-processes-without-breaking-running-instances`.
* GC1, soft delete and removal after a delay; GC2, catalog statistics that prune cold reads:
  `keep-each-aggregates-event-history-in-s3-compatible-object-storage`.
* GC3, retention through a soft delete: Iceberg's snapshot expiry with a grace period.
* **Iceberg as the S3-compatible storage (maintainer, 2026-12-09: "include Iceberg as S3-compatible storage, with
  seaweedfs locally"; "remove unnecessary ones, which iceberg solves out of the box"):** Apache Iceberg with its JDBC
  catalog on PostgreSQL is the cold tier of the event history and of every transaction log (ADR-156, ADR-179); its
  built-in maintenance replaces our own catalog, compactor, soft delete, and pruning statistics. Removed:
  `033.5-maintain-the-transaction-logs`, whose compaction, retention, and orphan removal are Iceberg's actions, now run
  by the maintenance job of `keep-the-transaction-log-in-iceberg-format`. Kept, because Iceberg does not solve them:
  `maintain-the-time-partitions-of-event-tables` (the hot PostgreSQL partitions), `query-state-as-of-a-time-with-extension-syntax`
  (state in PostgreSQL), `snapshot-long-streams` (checkpoints), `forget-personal-data-in-an-append-only-log` (keys per
  person; Iceberg's data files are covered by deleting the key). Considered: DuckLake (Java only through the embedded
  DuckDB engine), PostgreSQL extensions such as pg_lake (not database-neutral), Apache Paimon (merges for upserts the
  history does not need), KurrentDB archiving (a license key, a separate server), Kafka, Redpanda, or Pulsar tiered
  storage and InfluxDB 3 (separate clusters without a transaction with the state).
* **Iceberg after OS-1 (maintainer, 2026-12-09, option B):** Iceberg serves the long-term history and its readers
  (cheap storage, analytics engines, time travel, maintenance), not the write path; the demos of OS-1 need no more
  history than PostgreSQL keeps, so `keep-each-aggregates-event-history-in-s3-compatible-object-storage` and
  `keep-the-transaction-log-in-iceberg-format` move to OS-2, the Iceberg probe moves into the latter, and OS-1 keeps the
  whole history in PostgreSQL's time-partitioned, append-only, bitemporal event tables.
* **The hot write leaves PostgreSQL; synchronous transactions are never combined (maintainer, 2026-12-09, "confirm
  all", after the reference project):** a durable append of every asynchronous transaction to the configuration
  database cost PostgreSQL a commit per client transaction, the load buffering exists to remove; asynchronous
  transactions are now answered once their batch is a chunk of the schema's write log in object storage (ADR-149,
  ADR-156), and PostgreSQL sees only apply batches. The group commit of synchronous transactions (an earlier draft of
  ADR-180) is withdrawn: a synchronous transaction commits alone, with efficient connections instead (ADR-180).
  `keep-objects-in-s3-compatible-storage-behind-one-port` moves before `buffer-asynchronous-writes-of-a-schema-in-the-gateway`.
  Considered and rejected for the write log: SlateDB, AutoMQ, Kafka with diskless topics, Apache Fluss (ADR-156).
* Not pursued: persisting within seconds as small files (the hot window keeps running processes on PostgreSQL), and
  deduplicating at query time (the unique key on stream and version refuses duplicates when they are written).

## Decided: the gap review of `log-in-with-sgc-jdbc-through-traefik-and-keycloak-and-reconnect` (2026-12-11)

The maintainer confirmed all five findings of the gap review of issue 013.1.2 (GH-43), which owns each of them:

* G1: failover is OS-1 and this issue's; its scenario loses `@pending` here.
* G2: behind Traefik the driver reconnects to the same address, and Traefik sends it to another instance (ADR-133);
  a URL with several hosts tries the next one.
* G3: the driver reconnects only between statements and outside a transaction; a statement in flight is never sent
  again and fails with `08006` (ADR-195, proposed).
* G4: a token supplier gives a fresh token at the reconnect; a fixed access token's expiry is an error that names a
  token supplier or a client-secret login.
* G5: refused logins through Traefik (wrong password, expired token, disabled client, no `sgc-database` scope), and a
  disabled client's open session ends, after the reference project's slice of its driver.

Then, while implementing (maintainer, 2026-12-11, "confirm your suggestions"):

* A disabled client needs the gateway to ask Keycloak again, so its refused login moved to
  `authorize-clients-with-keycloak-roles-and-postgresql-grants`, whose admission already ends a disabled client's
  sessions.
* Two instances behind one Traefik: Traefik's TCP health check takes a stopped or draining instance out of rotation;
  the driver does not retry the same address. The second instance of the test runs in a JVM of its own
  (`GatewayProcess`, moved out of the benchmark's process).

## Reviewed: deriving a program from its postcondition (2026-12-11)

The maintainer asked to adopt the useful ideas of a post on Dijkstra's *A Discipline of Programming* for coding agents:
derive the program from its required postcondition, and reason about interrupted executions before writing code
(maintainer, 2026-12-11). Adopted:

* The contract comes before the code: precondition, postcondition, invariants, permitted transitions, and what happens
  at each point of interruption, in `implement-issue` ("Derive the code from its contract") and the planning audit's
  gate `contract-derived-before-code` (documented in the developer guide, not enforced on completed changesets).
* A restart only when the previous execution can no longer act, by epochs that the database checks: ADR-201
  (proposed), in `run-one-raft-group-over-the-gateways-instances`, `host-the-gateways-own-lifecycles-as-actors`,
  `run-several-gateway-instances-with-one-replication-leader`, and `run-scheduled-jobs-on-the-leader-only`.
* A passing test is not a proof: generated aggregates check their invariants after every event, and property tests run
  random command sequences, in `save-and-load-an-aggregate-with-a-generated-repository`.

Already covered: a lost answer does not mean the work did not happen (ADR-195: the driver never sends a statement
again, and reports `08006` with a mitigation to check its effect); a retry is not a recovery (ADR-117: every effect
outside the database takes an idempotency key, and ADR-116 parks what cannot be retried safely).

## Reviewed: the patterns of public and permissioned ledgers (2026-12-11)

The maintainer asked to study Ethereum, java-tron, and Corda, which make the execution of contract code replayable,
and to borrow their useful patterns, for a product that is no blockchain but must keep any number of replicable
databases, in any zone, 100% identical through its checksummed transaction log (maintainer, 2026-12-11: "please add
your report to the correspondent backlog"). Adopted, each with its owner:

* H1 a receipt per command, refusals included; H3 trace one command; H4 and C1 code versions activated at a log
  position, refused below it, and kept; H8 simulate a command: `replay-the-applications-code-against-its-recorded-histories`;
  the receipt's fields reserved in `record-the-source-of-every-event`.
* C2 reference reads: `save-and-load-an-aggregate-with-a-generated-repository`.
* H2 the hash of the state an event produces, chained per stream: `detect-state-changes-by-a-hashdiff-of-each-state-row`.
* H5 a budget per command, and C3 a validity window: `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`.
* C4 missing code as a dead letter's cause: `retry-failed-events-and-route-them-to-dead-letter-channels`.
* H7 sealed periods: `correct-an-event-by-rewinding-and-replaying`.
* R1 comparing the state by a tree of hashes, and R2 one canonical form for every engine:
  `verify-every-replicated-transaction-by-a-chained-checksum`.
* C5 only committed positions announced, H6 and R3 the log's identity, R4 a new database from a verified snapshot:
  `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`.
* C6 history not kept here: `keep-each-aggregates-event-history-in-s3-compatible-object-storage`.
* H9 a proof of one entry, only when an outside auditor asks: `keep-an-append-only-audit-ledger-schema`.

Not adopted: consensus between parties that do not trust each other, a notary, and the chain of earlier transactions,
because one organization's transaction and the expected version already make a write unique and Raft orders it; voting
on changes, of which only the activation at a position is taken; fees, gas markets, and tokens; signed commands, because
the database authorizes; a contract upgrade signed by every party; a deterministic JVM, which the architecture rule of
ADR-102 replaces; draining old flows, which ADR-174 rejected; serialized stack checkpoints, which event-sourced process
state replaces; and an undo stack, because one SQL transaction makes a save atomic.

## Reviewed: the patterns of a durable-execution engine (2026-12-11)

The maintainer asked to study Temporal's documentation and adopt its useful patterns (maintainer, 2026-12-11: "confirm
all"). Adopted, each with its owner:

* T1: time, random values, and identifiers from the framework, recorded with the step, and an architecture rule
  (ADR-102), in `coordinate-aggregates-with-process-managers-that-are-safe-to-replay` (phase 3, earlier than the replay
  issue).
* T2: a recovered instance whose code would take other steps is parked as a dead letter (ADR-111), and T8: recorded
  histories replayed in every check from phase 3 on, and T10: interceptors (ADR-200, proposed), in
  `replay-the-applications-code-against-its-recorded-histories`.
* T3: a version marker, `VersionChosen`, for instances that already took an outside effect, in
  `compensate-the-effects-of-a-process-update`.
* T4: an overall budget across a step's attempts and a progress checkpoint (ADR-162), in `schedule-durable-deadlines` and
  `retry-failed-events-and-route-them-to-dead-letter-channels`.
* T5: a second start changes nothing, and reuse after the end is declared (ADR-101), in
  `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`.
* T6: a metric of events per stream and a period end that carries the balance forward (ADR-110), in
  `snapshot-long-streams`.
* T7: a controllable clock for tests (ADR-112), and T9: overlap, catch-up, pause, and backfill of recurring jobs
  (ADR-29), in `schedule-durable-deadlines`.
* T11: an operator's abort without compensations (ADR-175), in
  `run-encore-supplys-cancellations-a-fourth-demo-that-undoes-orders-with-compensations`.

Already covered: deterministic replay of state, outside effects skipped on replay, retry policies, idempotent steps,
durable timers, signals as routed events, updates as commands that refuse, queries in SQL, sub-processes, sagas, reset by
rewind and replay, archival, task queues, and encryption of personal data.

Not adopted: a separate workflow server, because events stay in the application's database; versions pinned until old
instances drain, which ADR-174 rejected; multi-cluster namespaces, which Raft settles; encryption of whole payloads,
because state stays queryable in SQL; a sandbox, which an architecture rule replaces; and the engine's fixed message
limits, which backpressure replaces (ADR-143).

## Reviewed: the patterns of a dedicated event store (2026-12-11)

The maintainer asked to study a dedicated event store's patterns (EventStoreDB, now KurrentDB) and adopt the useful
ones (maintainer, 2026-12-11: "confirm all"). Adopted, each with its owner:

* E1: every event has an `event_id`, the key of ADR-117's processed marks; ADR-70 and the dialect's event table gain
  it in `save-and-load-an-aggregate-with-a-generated-repository`, which implements it (ADR-70 is draft).
* E2: four expected-version modes, an exact version, `NO_STREAM`, `STREAM_EXISTS`, and `ANY` (ADR-69), in
  `save-and-load-an-aggregate-with-a-generated-repository` and `publish-domain-schemas-and-translate-event-sourcing-messages`.
* E3: a terminal event ends a stream, which then refuses every append, without deleting anything (ADR-198, proposed),
  in the same two issues.
* E4: one position sequence per schema across its event tables, read merged (ADR-104), and E5: a processor's position
  moves up to the visibility horizon even when nothing matched (ADR-87), in `replay-events-into-event-handlers`.
* E6: correlation and causation IDs in every event's metadata, indexed (ADR-90), in `record-the-source-of-every-event`.
* E7: `RetryDeadLetters(group, upTo)` retries parked dead letters in bulk, in stream order (ADR-116), in
  `retry-failed-events-and-route-them-to-dead-letter-channels`.
* E8: snapshots off by default, a short stream first (ADR-110), in `snapshot-long-streams`.
* The idea of replaying the application's code, not only its data, became
  `replay-the-applications-code-against-its-recorded-histories` (OS-2). The ideas of the maintainer's post on
  replayable execution (2026-12-11) each have their owner: rewinding and replaying any state as of any time
  (`correct-an-event-by-rewinding-and-replaying`, `rewind-and-replay-from-configured-snapshots`,
  `answer-as-of-queries-across-aggregates-from-point-in-time-tables`); changing the past by deploying a new process
  version (`evolve-business-processes-without-breaking-running-instances`); rebuilding projections with new logic
  (`replay-events-into-event-handlers`); and, in the replay issue, testing a new version on recorded histories before a
  release, events that name their command, handler, and code version, recorded time, random values, and identifiers,
  and investigating an outcome.

Already covered: optimistic concurrency, idempotent appends (ADR-117, ADR-159), category and event-type streams as
tables and typed views (ADR-70, ADR-109), consumer groups with segments that keep each stream's order (ADR-87,
ADR-103), dead letters (ADR-115, ADR-116), atomic appends across streams (ADR-105), connectors as outbox channels
(ADR-78), archiving to object storage (ADR-179), and leader-follower clustering with majority writes (ADR-196, ADR-197).

Not adopted: retention by age or count and scavenging of aggregate streams, which delete the source of truth (ADR-76),
while personal data is forgotten by its keys (ADR-131); link events, which views and indexes replace without the extra
writes; projections that run on the leader only; consumer strategies that give up a stream's order; gossip
membership, which Raft settles; and access rules in the store's metadata, because the database authorizes (ADR-145).

## Decided: Raft coordinates the gateway's instances (2026-12-11)

The maintainer asked to adopt the reference project's planned and established use of Raft, so that the gateway scales
with partitions and concurrency and has leader-follower election (maintainer, 2026-12-11: "confirm all", then option a:
"confirm a"):

* R1: embedded Apache Ratis is the gateway's one coordination mechanism, for leadership, order, and references, never
  the data (ADR-196, proposed); it replaces ADR-155's "Raft only if a later design needs it", and supersedes the lease
  of ADR-63.
* R2: leader-only jobs run on Raft leadership, with heartbeats as committed entries and a stuck job handing the
  leadership over, instead of a PostgreSQL advisory lock (`run-scheduled-jobs-on-the-leader-only`).
* R3: the leader of the Raft group orders the transaction log's batches, and its entries hold only the batch's object key
  and checksum (ADR-156); the new `run-one-raft-group-over-the-gateways-instances` comes after
  `keep-objects-in-s3-compatible-storage-behind-one-port`, so that `probe-transaction-logs-in-object-storage` measures
  Raft and object storage together.
* Option a: unlike the reference project, whose OS-1 runs one instance, this project's OS-1 already runs several, so the
  one Raft group of OS-1 spans every instance (three peers in the demo and the tests, one only in development), with
  acknowledgement by a majority.
* R4: in OS-2 the 64 partitions form 16 partition groups of four (ADR-197, proposed); each group's leader orders and
  applies its partitions, any instance forwards to it, leaders are balanced, and a group moves by a Raft membership
  change, never by re-hashing (`run-several-gateway-instances-with-one-replication-leader`,
  `apply-client-transactions-in-adaptive-batches-with-backpressure`).
* R5: every partition group keeps three or five peers and loses nothing acknowledged, with chaos tests (the new
  `keep-every-partition-group-on-three-peers-and-lose-nothing-acknowledged`, OS-2).
* R6: `sgc-jdbc` routes each write to its partition group's leader (the new
  `route-sgc-jdbcs-writes-to-their-partition-groups-leader`, OS-2).
* Not adopted: Raft's committed metadata as the only configuration authority, because the gateway's configuration stays
  in event-sourced aggregates (ADR-77). Named "partition" and "partition group", not the reference project's words
  (ADR-23).

## Synchronized: the reference project's work of 2026-12-09 and 2026-12-10

The reference project completed one write path for every channel, refusals at intake of what cannot be replicated,
pinned non-deterministic values, identities, session values, and routes, a password forwarded unopened, and a drop-in
JDBC driver, and planned its driver's benchmark and two driver slices (maintainer, 2026-12-10: "update the backlog
based on the work done").

* **Adopted:**
  * `connect-with-the-jdbc-driver`: a Java 17 client with only the JDK's WebSocket client and Jackson; the drop-in
    driver after PostgreSQL's on a test class path; metadata values recorded from PostgreSQL's driver; every `java.sql`
    method implemented or declared unsupported; differences as `DB-` entries.
  * Failover, reconnect, renewal, and drain moved to the new `log-in-with-sgc-jdbc-through-traefik-and-keycloak-and-reconnect`,
    and the database tools to the new `use-dbeaver-and-cloudbeaver-with-sgc-jdbc`, both after the benchmark.
  * `benchmark-sgc-jdbc-against-postgresqls-driver-with-rewind-bank-data`: psycopg and pgx too, a small default
    volume, and the full one behind a switch.
  * `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`: session values and routes in the log, and a
    preview of a write's rewrite.
  * `create-an-exclusive-replicable-virtual-schema-based-on-a-postgresql-schema`: the snapshot copy resumes, reports
    progress, and gives way to a lagging apply.
  * The new `compact-the-transaction-log-into-day-objects`: day objects and the index rebuilt from storage.
* **Already covered:** one write path for every channel and one commit per apply batch
  (`commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`, `buffer-asynchronous-writes-of-a-schema-in-the-gateway`);
  the refusals at intake (`pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`); no reusable secret at
  the gateway (`hold-no-reusable-secret-at-the-gateway`).
* **Not adopted:** its database's own URL, login key, and protocol versions, which PostgreSQL does not have.

## Synchronized: the reference project's work of 2026-12-11

The reference project merged its drop-in JDBC driver, planned an object-storage port with a contract test, and sent
what it decided and learned (maintainer, 2026-12-12: "please adopt any useful parts").

* **Adopted:**
  * One canonical text per logical type, the same for every engine, for every checksum and stream identity: ADR-80 and
    ADR-88 amended (both proposed).
  * Every transaction log carries its identity, and a foreign entry, segment, or position is refused: ADR-202
    (proposed), in `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`.
  * One guarantee per kind of command after a dropped connection, at most once and never silently twice: ADR-195's
    table, as `sgc-jdbc` already behaves.
  * Refuse, never cut a value silently: `save-and-load-an-aggregate-with-a-generated-repository`.
  * An explicit error for history older than the retention: `rewind-and-replay-from-configured-snapshots`.
  * Property tests of the apply state machine: `replicate-a-replicable-schema-to-a-subscriber-database`.
  * A refusal's record names its rule and the gateway's version:
    `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated`.
  * The build offers itself to the host's OOM killer before the test database, and warns below about 6 GiB of free
    memory: `scripts/local-ci.sh`.
  * A merge review fixes only the pull request's own work; plan corrections go into the backlog in one documentation
    commit: `merge-current-pr`.
* **Already covered:** key-range checksum trees (`verify-every-replicated-transaction-by-a-chained-checksum`); code
  versions activated at a log position (`replay-the-applications-code-against-its-recorded-histories`); only
  majority-committed positions take effect (ADR-196); a conformance corpus against the database's own driver
  (`connect-with-the-jdbc-driver`); the coverage gate already reads `sgc-jdbc`'s classes.
* **Not pursued:** a catalog of differences for a drop-in driver (no drop-in driver, ADR-153); repeating a read after
  reconnecting (the gateway does not classify statements in OS-1); a formatter check, class-name aliases, and the
  lane qualifier of a drop-in driver (none exists here); sealed periods (after OS-1).

## Decided: the event history is a log in object storage, from the first event (2026-12-13)

The maintainer rejected the hot tail in PostgreSQL (2026-12-13: "we are talking about 1 000 000 per seconds, and this
would overload postgresql. We must put inserts as batches in transaction log stored in S3-compatible format -- if it
is too slow, we must make it faster"; "we must use the same patterns that kafka use for batching data into files";
"OS-1 phase 3 too"). Measured first: `doc/experiments/object-storage-appends.md`.

* **Decided:** ADR-204 (saves append Kafka-style batch objects; the Raft leader orders them and checks the expected
  version; PostgreSQL keeps only state, checkpoints, and the applied position); ADR-179 rewritten (both tiers in object
  storage); ADR-71, ADR-76, and ADR-78 rewritten with new IDs, since their meaning changed; the constraint
  `constr~event-sourcing-integrity~1` reworded (the state is applied from the log exactly once).
* **Backlog:** `save-and-load-an-aggregate-with-a-generated-repository` saves to the log and depends on the storage
  port, the Raft group, and the log's writer and applier, and its planning audit is due again;
  `keep-each-aggregates-event-history-in-s3-compatible-object-storage` compacts batch objects into Iceberg; the new
  `remove-the-event-and-outbox-tables-from-the-generated-ddl` removes what GH-21 generates for the events and withdraws
  ADR-70. Removed: `maintain-the-time-partitions-of-event-tables`, since no event table is left to maintain; the
  retention of `collect-time-series-in-a-time-series-schema` and the demand window of
  `run-tidal-market-a-second-demo-whose-prices-follow-demand` move to ADR-179's hot window.

## Decided: the merge review of `keep-objects-in-s3-compatible-storage-behind-one-port` (2026-12-13)

The maintainer confirmed every finding ("confirm all"):

* **Next issue, `run-one-raft-group-over-the-gateways-instances`:** G1, a replicated state machine with snapshots; G2,
  entries hold metadata only and the group's throughput is measured; G3, the term fencing moves to
  `run-scheduled-jobs-on-the-leader-only`; G4, TLS between peers proven; G5, the leader in readiness and metrics.
* **Plan:** P1, the contract test runs against Amazon S3 in `define-and-prove-the-products-quality-goals-on-load-profiles`;
  P2, ADR-196 says what an entry holds.
* **Diskless, after Kafka's diskless topics** (maintainer: "the problem with kafka approach is that it would require
  high traffic between zones for replication"): clients write to an instance in their own zone; each instance uploads
  mixed batch objects under `intake/`; Raft entries carry metadata only, and every peer rebuilds the stream versions
  from the objects; a buffered schema chooses the write mode `object-storage` (default) or `replicated` (ADR-149,
  ADR-156's bucket layout, ADR-196, ADR-204). Considered: classic replication between instances, Kafka's `acks=all`,
  which sends every byte across zones; S3 Express One Zone, which keeps the data in one zone.

## Decided: the cross-project handoffs read in GH-113 (2026-12-24)

* **Quoting:** `quote-every-name-the-gateway-writes-into-its-own-sql` quotes every name the gateway writes into its own
  SQL, binds the values, checks the sources, and checks configured names at start (maintainer: "confirm all").
* **Sharding:** `shard-a-replicable-virtual-schema-across-databases` refuses an update of the shard key and an undeclared
  partition, keeps its gauges per shard, and decides copied tables and named placement in its ADR;
  `research-federated-queries-over-the-shards-of-a-sharded-schema` measures a point read by key as its own class.
* **Driver:** `keep-the-handshake-of-the-jdbc-driver-reliable-under-many-connections` answers a failing token supplier
  at reconnect with `08001`.
* **Stages:** `view-the-log-status-and-apply-history` also shows the instance and the intake batch of a transaction.
* **Considered and not pursued:** Kubernetes, Helm, and network-policy practices (no Kubernetes installation here);
  refusing bulk loads with drifted columns (the gateway passes SQL through, and PostgreSQL decides); a declaration of
  projection rules (beyond OS-1); the client-side ingestion lessons (they hold for the clients).

## Decided: the gap review of GH-115 (2026-12-25)

* **Kept log:** an exclusive schema's intake batch is released only once every database applied it and every exclusive
  log in it is compacted, so a database added after the retention replays from the first position
  (`compact-the-transaction-log-into-day-objects`, maintainer: "confirm all").
* **Per-log objects:** under `logs/<log-id>/<first-position>` (ADR-156), closed at a maximum size (128 MB) or age (1 h),
  instead of calendar days.
* **Index:** one instance-group entry per per-log object, snapshot format 12; a checksum chained per entry; a rebuild
  up to the last compacted position, refused at a gap or a broken chain.
* **Several instances:** leader-only, conditional create, a same-content check of a second compactor, and a term-fenced
  switch; readers before the switch keep the intake objects until the existing retention.
* **Scope:** only exclusive logs in OS-1; buffered write logs keep their removal after apply.

## Decided: the design handoff on event handlers of the client library (2026-12-25)

Maintainer, 2026-12-25: "confirm all, 060 in OS-1".

* A client reads a replicable schema's transaction log from a position, authorized by the database's grants:
  `read-a-replicable-schemas-transaction-log-from-a-position` (OS-1).
* The processed mark deduplicates a handler's effects; idempotency keys cover only a resend in flight:
  `apply-every-event-once-per-handler`.
* The segment claims and the group bookkeeping belong to the client library once `sgc-client` retires:
  `group-event-handlers-into-consumer-groups`.
* Whether ADR-204 holds for an application's own schema with event rows written in the save's transaction is an open
  point of ADR-204, for the maintainer to decide.
* Considered and not pursued: a configurable idempotency retention, by time with a count cap, kept in the
  configuration tables (maintainer, 2026-12-25: "no"); the gateway keeps the last 100 000 keys, and a handler's
  processed mark deduplicates for good. Backlog number 061 stays unused.

## Decided: the second design handoff on event handlers of the client library (2026-12-25)

Maintainer, 2026-12-25: "confirm all".

* The log reader is the gateway command `READ GATEWAY LOG` on PostgreSQL's protocol, with a wait for the next entry,
  only decided entries with their outcome and `retried_as`, the log's identity and earliest position, and a log line
  per read: `read-a-replicable-schemas-transaction-log-from-a-position`.
* The rows each applied statement changed are recorded for readers: `record-the-rows-each-applied-statement-changed`
  (after OS-1).
* An intermittent `E-SGC-122` refusal of a write right after its grant, seen under load in GH-115's acceptance runs:
  `decide-a-write-right-after-its-grant-from-the-new-grant` (OS-1, maintainer, 2026-12-25: "confirm all").
* What logical decoding leaves out, schema changes and the WAL a replication slot holds, is researched by
  `replicate-a-replicable-schema-to-a-subscriber-database` (maintainer, 2026-12-27).
* One source of truth per kind of replicable schema: for an exclusive replicable virtual schema the gateway's log, with
  every database a derived view (`replay-the-transaction-log-onto-a-new-database`); for a captured replicable schema
  the database, with writes only buffered and the log derived wholly from its WAL
  (`replicate-a-replicable-schema-to-a-subscriber-database`) (maintainer, 2026-12-27).
* The third design handoff of the client library (2026-12-27, maintainer: "confirm all"): every name joined into SQL is
  quoted and checked in the build, and configured names are checked at start
  (`quote-every-name-the-gateway-writes-into-its-own-sql`, which already held both, so the planned 064 was removed and its number stays unused); the instance and intake batch of the apply history
  stay for the gateway's own operations (`view-the-log-status-and-apply-history`); a provider of another interface
  version is refused at start (`replicate-a-replicable-schema-to-a-subscriber-database`). Not pursued: a check of Code
  Mapping tables (`DomainModelSynchronizationArchitectureTest` already compares them), migrations naming their
  database (the gateway's generated migrations retire with `sgc-composer`).
* The review of OS-1's scope (maintainer, 2026-12-27: "confirm your suggestions"): partitions of the log, the
  acknowledgement order across partitions, partition columns, encryption at rest by the gateway, actors for the
  gateway's lifecycles, the repair of differences, and the self-hosted configuration log move to OS-2 by timing, since
  the demos need one ordered log per schema; the Tidal Market and Encore Supply demos move to OS-2, and the upgrade of
  a deployed model runs on Rewind Bank alone in OS-1; secret rotation, bound tokens, the administrator roles, token
  logins of the gateway's own users, the operator web UI, time-series schemas, and long-running operations move to
  OS-2 as hardening beyond the prototype. The OS-1 orientation scenario no longer waits for partitions.
* The gateway turns any relational database into a distributed database without a message broker: it builds what
  makes a database distributed and leaves single-node work to the database (ADR-216's open point, AGENTS.md), and the
  log is proven under faults (`prove-the-log-under-faults`, OS-1) (maintainer, 2026-12-27: "confirm").
* The event-sourcing framework of the project's own composer (41 issues, from generated aggregates to corrections) moves
  to OS-2 as superseded by Semantic Graph Composer, and `move-the-gateways-configuration-onto-composer-aggregates` as
  superseded by ADR-77; the gateway's own part of phase 3 is
  `record-the-domain-events-of-every-save-and-answer-as-of-any-time` (OS-1), which takes the client library's answer to
  the consultation of 2026-12-27 on consumer groups, handlers, snapshots, history tables, deadlines, and corrections
  (maintainer, 2026-12-27: "confirm all").
* The gap review of GH-117 (maintainer, 2026-12-27: "confirm all"): a read goes to a subscriber only for a login the
  gateway can repeat; a role the subscriber refuses falls back to the reference; the position is read in the read's own
  snapshot; reads are monotonic per session; the read boundary and the accepted lag are a protocol status and a
  session setting; a subscriber failing before the first row falls back (`route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`);
  readiness checks the readers' grants on every subscriber (`check-the-provided-grants-at-readiness-and-report-health`);
  the captured schema reuses the router (`route-reads-to-subscribers-and-writes-to-the-reference`); the slides, the
  video, and the run on AWS are `present-the-exclusive-replicable-virtual-schema-demo`.
* Reads are routed to subscribers only on the gateway's own protocol in OS-1; reads of PostgreSQL's own driver stay on
  the reference until `route-reads-of-the-postgresql-wire-protocol-to-subscribers` (after OS-1) (maintainer,
  2026-12-27: "confirm all").

