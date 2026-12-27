# Architecture Decisions

This chapter records the important technical decisions that a client does not see, with their rationale. Behavior a client sees is a requirement with scenarios, never an ADR.

Each decision is an OpenFastTrace `dsn` item that covers the [constraint](constraints.md) it answers. A decision starts `Status: proposed` with only `Covers`; the changeset that enforces it changes it to `draft` and adds `Needs` with its evidence: `[impl -> ...]` tags and tests, an ArchUnit test, or a build check (developer guide, "Staging Proposed Trace Items"). The numbers never change; skills and backlog issues refer to them.

## Application Platform

#### ADR-1: A multi-module Maven build with one gateway deployable and plugin modules
`dsn~multi-module-maven-build~1`

One root aggregator and `parent/pom.xml` build the modules `sgc-errors`, `sgc-database-spi`, `sgc-database-postgresql`, `sgc-identity-spi`, `sgc-identity-keycloak`, `sgc-model`, `sgc-composer`, `sgc-client`, `sgc-test-support`, `sgc-gateway` (the one Spring Boot deployable), `sgc-demo`, and `sgc-coverage` (the combined coverage reports, never shipped). A database or identity provider is added as a new plugin module, never inside the gateway.

Status: proposed

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-2: Cohesive modules with low coupling and no duplication
`dsn~cohesive-modules~1`

Each module has one purpose; shared code is extracted into a cohesive module instead of copied. The build fails on duplicated code, undeclared or unused dependencies, and dependency cycles (`maintain-multi-module-project`).

Status: proposed

Covers:
- `constr~spring-modulith-module-boundaries~1`

#### ADR-75: Java 25, Spring Boot, and virtual threads
`dsn~java-25-spring-boot-virtual-threads~1`

The gateway handles sessions and requests on virtual threads; database access stays blocking with explicit limits and timeouts.

Status: proposed

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-132: The gateway runs on embedded Jetty with HTTP/2 behind Traefik
`dsn~web-server-jetty-behind-traefik~1`

The gateway's HTTP side (REST API, actuator, health) runs on embedded Jetty 12.1, not Tomcat, behind Traefik (ADR-133).
The maintainer accepted it on 2026-12-07 from an earlier measured evaluation of both servers with HTTP/2 behind
Traefik. Jetty had 1.19 times Tomcat's throughput and 0.82 times its p99 latency, with less CPU. With its defaults, it
carried many concurrent large uploads on one HTTP/2 connection and ran all advertised streams under overload. It also
had fewer HTTP/2 vulnerabilities from 2023 to 2026. Tomcat was better at ending HTTP/2 floods and at sending `GOAWAY`
on shutdown. Both are covered here: Traefik is the first line against abusive clients, and the readiness drain below
replaces `GOAWAY`.

Settings, each with its default (`application.properties`):

* `sgc.gateway.http2.max-concurrent-streams` 128 streams per connection, so the connections Traefik multiplexes are
  served fairly;
* `sgc.gateway.http2.max-frames-per-second` 10,000 and `sgc.gateway.http2.max-settings-keys` 16, against frame floods;
* `sgc.gateway.http2.stream-receive-window` 2 MiB and `sgc.gateway.http2.session-receive-window` 16 MiB, so a large
  request never waits a round trip for a window update; Jetty's defaults (512 KiB, 1 MiB) would throttle batches
  behind Traefik's few connections;
* `server.jetty.max-connections` 10,000 and `server.jetty.connection-idle-timeout` 5 s;
* `sgc.gateway.http.max-concurrent-requests` 10,000: every request runs on a virtual thread from Jetty's
  `VirtualThreadPool` (ADR-75), whose own limit would be 200; Spring's executors keep their settings (ADR-55);
* `sgc.gateway.shutdown.readiness-drain` 10 s: on shutdown the instance reports readiness down and waits before Jetty
  drains, so Traefik stops choosing it. Jetty has no supported API to send `GOAWAY` to live HTTP/2 sessions.

Considered alternatives: Tomcat 11, tuned to pass the concurrency and overload criteria with extra settings; it stays
behind on throughput and on its security record, and it needs a pinned version ahead of Spring Boot's.

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-133: HTTP/2 reaches the gateway through Traefik as cleartext h2c on the internal network
`dsn~http2-through-traefik~1`

Traefik is the supported reverse proxy for the gateway's HTTP traffic. It terminates TLS for the clients and
forwards to the instances as HTTP/2 in cleartext (`h2c`, service URL `h2c://<instance>:<port>`), on the internal network
only. A deployment whose network between Traefik and the instances is not trusted forwards HTTP/2 over TLS instead. The
instances accept it with `server.http2.enabled=true`, and HTTP/1.1 keeps working for every other caller. Traefik carries
the streams of every client connection to an instance on one `h2c` connection; nginx was measured to open one upstream
connection per request in flight, so it is not the supported proxy.

Behind Traefik, the gateway takes a request's scheme, host, and port from Traefik's `X-Forwarded-*` headers
(`server.forward-headers-strategy=native`), so the URL it sees is the one the client called. That is safe only because
instances are reachable from Traefik alone. Traefik observes `/actuator/health/readiness` to choose instances (ADR-132).
On AWS, Traefik runs behind a Network Load Balancer that only passes TCP through, so TLS and HTTP/2 stay with Traefik.

The database wire protocol reaches the instances through the same Traefik, on its own TCP entry point (5432 by
default, as the reference database; maintainer, 2026-12-07). The router (`HostSNI(*)`) passes TLS through to a protocol
connector of each instance's Jetty server instead of terminating it: the connector is a Jetty `ConnectionFactory` that
serves the plugin's protocol (ADR-57). For PostgreSQL it answers the protocol's `SSLRequest` with its own certificate,
and also direct TLS (PostgreSQL 17 and later, ALPN `postgresql`). So the client's TLS ends at the instance, the relay of
ADR-58 stays end to end, and Jetty's virtual request threads serve the sessions (ADR-132). The REST API, which validates
Keycloak's tokens as an OAuth2 resource server (ADR-61), keeps the HTTP router with `h2c` above. A session stays on its
instance for its whole connection. Traefik's health checks of a TCP service only probe its port, not an HTTP path, so a
draining instance stops accepting new protocol connections during the readiness drain, which fails that probe, while
its open sessions finish (ADR-132). The protocol connector has its own thread pool and session limit, so idle sessions
never use up the limit of HTTP requests that readiness needs.

Status: proposed

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-134: Module events use Spring Modulith's publication registry until the generated outbox exists
`dsn~module-events-in-the-publication-registry~1`

Events between the gateway's application modules are published with Spring Modulith and recorded in its JDBC event
publication registry, in the `sgc` schema of the configuration database, created by a Flyway migration. A publication
commits with the transaction that publishes it and is delivered to `@ApplicationModuleListener`s after the commit;
an incomplete one is resubmitted on restart, so every instance sees the registry, not a local cache (ADR-52). Each
listener is a consumer with a retry policy and a dead-letter channel, and declares its effect (ADR-115 to ADR-118).

Until the consumer groups of ADR-115 to ADR-118 exist, a listener is annotated `@ModuleEventListener`: it retries by
the policy of `sgc.gateway.module-events.retry.*` (Spring's `@Retryable`, each attempt in a new transaction); after
the last attempt its publication stays `FAILED` in the registry, which is its dead-letter channel, and is delivered
again when `FailedEventPublications` resubmits it (maintainer, 2026-12-07). A listener writes its processed mark
`(listener, event ID)` with `ProcessedModuleEvents` in the transaction of its effect, so a redelivered or resent event
has its effect once.

This is the one agreed exception to ADR-77 and ADR-95 (maintainer, 2026-12-07): the registry is Spring's own outbox,
and the processed marks its idempotency table, not state an aggregate holds. When
`generate-the-event-state-and-outbox-tables-in-the-dialect-of-a-plugin` generates outboxes, the registry and the
processed marks move onto the gateway's generated outbox and idempotency table, failed publications become
`DeadLetter` aggregates (ADR-115), and this decision is superseded, all in
`retry-failed-events-and-route-them-to-dead-letter-channels`, which has the repositories and the dead-letter channels the
move needs (maintainer, 2026-12-09).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-135: Code never depends on the JVM's default charset, locale, or time zone
`dsn~no-jvm-defaults~1`

Text is read and written with an explicit charset (UTF-8), formatting names its locale, and times are `Instant` or
carry their zone; `LocalDateTime.now()`, `new Date()`, and the default-charset constructors are forbidden. The same
build answers the same on every host, in every container, and in every replay (ADR-99).

The gateway refuses to start on a JVM whose default charset is not UTF-8 (`JvmDefaultsStartupCheck`, the one
class that reads the default).

One exception is on the client's side: the JDBC driver reads a time with a time zone as text in the zone of the
application that uses it, as PostgreSQL's driver does, and as JDBC's own `Timestamp` and `Time` work; its
`ApplicationZone` is the one class of the driver that reads the default zone (maintainer, 2026-12-11).

Status: draft

Needs: impl, utest

Covers:
- `constr~java-spring-boot-platform~1`

#### ADR-136: Credentials and personal data never reach a log or an exception message
`dsn~no-sensitive-data-in-logs~1`

Fields that hold a credential, a token, or personal data (`@PersonalData`, ADR-131) are never passed to a logger or an
exception message, and their types' `toString()` redacts them. Row values of a client's statements are customer data
and are redacted the same way.

Status: draft

Needs: utest

Covers:
- `constr~personal-data-can-be-forgotten~1`
- `thrt~secrets-or-personal-data-reach-a-log~1`

#### ADR-157: The OpenAPI document comes from the controllers and their Javadoc
`dsn~openapi-from-javadoc~1`

springdoc-openapi builds the gateway's OpenAPI document at `/v3/api-docs`, and Swagger UI at `/swagger-ui.html`, from
the controllers and their models. therapi-runtime-javadoc keeps their Javadoc at runtime, so a description is written
once, as Javadoc; `@Tag` names a resource, and `@Operation` or `@ApiResponse` says only what Javadoc cannot. The
problem-details schema of every error answer (ADR-48) is a component of the document from the start, so each endpoint
refers to it instead of describing its errors again.

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~predictable-public-api~1`

#### ADR-158: Background jobs register on the shared scheduler through two registrars
`dsn~background-jobs-through-registrars~1`

Periodic work is added only through `InstanceJobRegistrar` (every instance) or `LeaderJobRegistrar` (once across the
installation), as one bean that declares the job's name, interval, overdue limit, and work; both run it on the shared
scheduler of ADR-55 and report it to one registry. A heartbeat job proves that the scheduler ticks: when it stops,
liveness is DOWN and the instance restarts; an overdue job shows in readiness and a metric, and `/actuator/jobs` lists
every job. Ordered work runs on a serial executor over the shared one (maintainer, 2026-12-07).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~horizontal-scalability~1`

#### ADR-159: Old operational records are purged after their retention
`dsn~old-records-purged-after-their-retention~1`

A leader job deletes, in batches, completed event publications, failed publications, processed marks, and the records
of every `ExpiringRecords` source that ended longer than `sgc.gateway.purge.retention` ago. The libraries' own purges
are off, so every deletion runs once and on the shared scheduler. Failed publications are purged too, each with a log
line, so a dead letter must be decided within the retention. Deleting processed marks makes the retention the
idempotency window: an event resent after it has its effect again. Event-sourced history is never purged by this job:
its retention is the snapshot and stream design's (maintainer, 2026-12-07).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~horizontal-scalability~1`

## Application Structure

#### ADR-4: Spring Modulith application modules per bounded context
`dsn~spring-modulith-application-modules~1`

Each bounded context of the gateway is a package under `net.skycomposer.sgc.gateway` marked `@ApplicationModule` (`intake`, `access`, `operations`, `replication`); `ModularityTest` verifies the module boundaries on every build.

Status: draft

Covers:
- `constr~spring-modulith-module-boundaries~1`

Needs: utest

#### ADR-5: Modules integrate through persisted domain events
`dsn~persisted-domain-events-between-modules~1`

A module reacts to another module's domain events through Spring Modulith's event publication registry in the configuration database, so a reaction survives a restart and runs once per event (ADR-53).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-14: One application service per endpoint, with its acceptance test and fixture
`dsn~one-application-service-per-endpoint~1`

Each REST endpoint and each protocol entry delegates to one use case (`<UseCaseId>UseCase`) with its acceptance test and fixture in the folders of its scenarios (ADR-50).

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-15: The API runs on use cases over a modular rich domain model
`dsn~use-case-driven-api~1`

Controllers and protocol handlers call use cases; use cases call aggregates, domain services, and ports; no adapter holds business rules.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-16: One global exception handler maps errors to problem details
`dsn~problem-details-for-errors~1`

Every REST error is an RFC 9457 problem detail with the error code and its mitigation (ADR-48).

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-19: Use cases coordinate; aggregates and domain services hold the rules
`dsn~use-cases-coordinate~1`

A use case loads aggregates, calls their methods, and saves them; every business rule lives in an aggregate, a value object, or a domain service.

Status: draft

Needs: utest

Covers:
- `constr~spring-modulith-module-boundaries~1`

#### ADR-20: Every module has hexagonal layers around a domain model
`dsn~hexagonal-layers~1`

`domain`, `application.service`, `application.port`, `internal.adapter.<technology>`, and `internal.adapter.web`; the domain reaches no infrastructure (`design-domain-architecture`, `HexagonalArchitectureTest`).

`HexagonalArchitectureTest` checks the layers of every module; the rules of aggregates, entities, and repositories come
with the gateway's first aggregate (`keep-the-gateways-configuration-as-events-in-a-configuration-database`).

Status: draft

Needs: utest

Covers:
- `constr~spring-modulith-module-boundaries~1`

#### ADR-21: A REST controller only delegates to a use case
`dsn~thin-rest-controllers~1`

A controller maps the request to the API model, calls one use case, and maps its answer; `ThinRestControllerArchitectureTest` checks it.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-22: The API model is the contract at the application boundary
`dsn~api-model-is-the-contract~1`

`sgc-model` holds the domain annotations, the JSON domain schema, the event envelope, and the REST API model; domain types never cross the boundary.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-23: Naming conventions for the API, the domain model, trace items, and code
`dsn~naming-conventions~1`

Names come from the glossary; REST paths and fields, configuration properties, metrics, OFT IDs, scenario titles, table and column names, and Java types follow the `naming` skill.

Status: draft

Needs: utest

Covers:
- `constr~predictable-public-api~1`

#### ADR-24: One API style guide for every endpoint
`dsn~api-style-guide~1`

`doc/design/api_style_guide.md` defines resources, methods, pagination, errors, and versioning (`design-rest-endpoint`).

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-25: A field mask is resolved at the API and never resets a field by accident
`dsn~field-mask-updates~1`

`PATCH` takes an update mask; a field outside it never changes.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-26: A custom method states its side effects and is safe to repeat
`dsn~custom-methods-safe-to-repeat~1`

Anything other than storing a resource is a custom method (`:verb`) with a request ID, safe to repeat.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-27: One application serves every client channel through thin adapters
`dsn~one-application-many-channels~1`

The wire protocol, the REST API, and the generated repositories reach the same use cases through thin adapters.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-28: One durable operation tracks all work that can outlast its request
`dsn~durable-operations~1`

A replay, a rebuild, or a promotion is a durable operation, itself an event-sourced aggregate, that any instance can report and resume.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-42: jMolecules marks the building blocks
`dsn~jmolecules-building-blocks~1`

Aggregates, entities, value objects, repositories, domain events, and hexagonal ports carry jMolecules annotations; the product's own DDD names (`@ApplicationService`, `@DomainService`, `@ChannelAdapter`) live in `net.skycomposer.sgc.ddd`. The composer's `@Aggregate` and `@DomainEvent` of `sgc-model` are meta-annotated with the jMolecules ones.

Status: proposed

Covers:
- `constr~spring-modulith-module-boundaries~1`

#### ADR-43: A request runs at most one transactional use case, and a use case is at most one transaction
`dsn~one-transactional-use-case-per-request~1`

One save of an aggregate is one transaction: its events, its state, its outbox rows, and its idempotency key, all or
nothing, as a transactional producer is in a message broker. A failure injected in the middle of a save leaves nothing
of it behind, and a retry with the same idempotency key takes effect once (`doc/design/testing_strategy.md`, "A save is
all or nothing"; maintainer, 2026-12-08). The expected version is checked by the aggregate's stream table in the same transaction (ADR-70, DB-7).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-44: Every command names its actor, aggregate, events, and failures
`dsn~commands-name-actor-aggregate-events-failures~1`

The model of each context lists its commands with these four parts.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-48: Every message has an error code with mitigations
`dsn~error-codes-with-mitigations~1`

`sgc-errors` builds every exception and warning message as `E-`/`W-`/`F-<MODULE>-<n>` with mitigations; each module's prefix and highest index are in `error_code_config.yml`, checked by `ErrorCatalogTest`. Only `requireNonNull` contracts stay plain.

`ErrorMessage.error(code).message(...).mitigation(...)` (and `warning`, `failure`) is the builder; a message without a
mitigation has no text. `ErrorCatalogTest` scans every module's main sources: a code must have the prefix that
`error_code_config.yml` gives its package, be used once, and stay at or below its module's highest index, which names
the highest code used.

Status: draft

Needs: impl, utest

Covers:
- `constr~predictable-public-api~1`

#### ADR-124: Contexts and external systems meet through a published language and an anti-corruption layer
`dsn~anti-corruption-layer-at-foreign-boundaries~1`

A context publishes its slice of the Event API as its published language (ADR-123); a receiving context, and every external system, enters through a translator in `adapter/in/<source>` that turns the foreign message into the receiver's own commands, keyed by the source's message ID for idempotency (ADR-117). Foreign formats and another context's domain types never reach a domain package (ArchUnit).

Status: proposed

Covers:
- `constr~contexts-work-as-microservices~1`

#### ADR-126: Each bounded context owns its schema and is reached only through its application services and events
`dsn~context-owns-its-schema~1`

The composer generates a context's event, state, outbox, and link tables into the context's own schema; no context reads or writes another context's tables or repositories, and a context is reached only through its application services (use cases) or its published events. Instances take all configuration from outside, treat the database as an attached service, start fast, and release their claims on shutdown, so any context could move into its own process without a code change (ArchUnit, a composer check, a shutdown test).

Status: proposed

Covers:
- `constr~contexts-work-as-microservices~1`

#### ADR-127: Every bounded context offers its data as a data product with declared ports
`dsn~data-products-per-context~1`

The composer writes `<context>-data-product.yaml` per context: its owner, its output ports (the published SQL schema of ADR-128, the Event API of ADR-123, as-of views), its input ports (the channels and external systems it reads, which give the lineage), its service levels (freshness, completeness, validity), and the classification of its fields (ADR-131). Each data product reports its service levels as metrics to the customer's own monitoring. A composer check refuses a context without a description or a port without a schema.

Status: proposed

Covers:
- `constr~contexts-work-as-microservices~1`

#### ADR-138: Client transactions are ordered in partitions derived from their aggregate roots
`dsn~ordered-partitions-from-aggregate-roots~1`

A client transaction goes to partition `hash_key mod sgc.gateway.partitions` (64), with the hash key of its aggregate root's business key (ADR-88). A partition applies its transactions one at a time in the order each session numbered them, and different partitions in parallel; a gap waits up to the reorder timeout, a resend keeps its first position, a transaction spanning partitions claims them in hash-key order, and a failed transaction becomes a dead letter that blocks nothing (`order-client-transactions-in-partitions-of-their-aggregate-roots`).

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-139: Transaction replies never block a thread while they wait
`dsn~non-blocking-transaction-replies~1`

A session's virtual thread hands its transaction to the partition and parks on a completion; partition writers and actor mailboxes run on virtual threads (ADR-75). No `synchronized` block surrounds database I/O, so no virtual thread pins its carrier, checked with the JDK Flight Recorder's pinning events.

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-140: Event tables are physically partitioned by partition number where that is efficient
`dsn~physical-partitions-for-event-sourcing~1`

`sgc.composer.event-tables.partition-by` is `time-and-partition` (default where the dialect supports it and the study tests show it efficient) or `time`. With `time-and-partition`, each time partition is list-partitioned by a stored `partition_no`, grouped into `physical-partitions` (16), which must divide the logical partitions; segment counts of consumer groups must divide them as well. Append, load, segment read, and as-of read are proven to prune with `EXPLAIN`.

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-141: Batch sizes adapt to measured throughput and latency
`dsn~adaptive-batches-from-measured-throughput~1`

A partition joins waiting transactions of one login identity into one database transaction. The batch grows by one while throughput rises and latency stays below `sgc.gateway.batching.target-latency`, and halves when latency or the share of conflicts rises; `sgc.gateway.batching.mode` is `adaptive`, `fixed`, or `off` (`apply-client-transactions-in-adaptive-batches-with-backpressure`).

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-142: A failed transaction of a batch becomes a dead letter and the rest is applied again
`dsn~failed-batch-transactions-become-dead-letters~1`

A failure rolls back the whole batch; the failing transaction is found from the error or by bisection, recorded as a dead letter before the rest is applied again in partition order, and never blocks its partition, session, or streams. `sgc.gateway.batching.max-batch-retries` bounds the bisection, after which the rest is applied one transaction at a time; transient errors retry the whole batch.

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-143: Clients are slowed by credits, never by latency that keeps growing
`dsn~credit-based-backpressure-for-client-transactions~1`

Every partition's queue is bounded, and each session gets credits; the product's JDBC driver waits for a credit without blocking a thread, and a PostgreSQL-protocol client is slowed by reading its socket later. At `sgc.gateway.backpressure.timeout` a transaction is refused with a warning code and a mitigation (ADR-48); a busy partition slows only its own clients.

Status: proposed

Covers:
- `constr~database-neutral-core~1`
- `thrt~a-client-exhausts-the-gateways-resources~1`

#### ADR-144: Long reads run asynchronously, with results kept for the client's role
`dsn~asynchronous-queries-with-expiring-results~1`

A client submits a read and gets a query ID at once; the gateway runs it on a second session of the client's own login, opened from the client's token or from a password given through `sgc-jdbc` and kept for the read (a relayed password login leaves no password and is refused), and keeps the result in an unlogged table of the schema `sgc_results`, owned by that login, until `sgc.gateway.async-queries.result-ttl` passes or the read is cancelled, also after a complete fetch, so a lost answer can be fetched again; the schema `sgc_results` is owned by the gateway's apply login, which drops expired and left-over results and reads none. The query's lifecycle is rows of a plain table of the gateway's configuration schema, written through its own transaction log, never an aggregate of its client library (ADR-77), so every instance can report and fetch it. A session that changed its role cannot submit a long read (`run-long-reads-asynchronously-and-fetch-their-results-later`, maintainer, 2026-12-18).

Status: draft

Needs: impl, utest

Covers:
- `constr~database-neutral-core~1`

## Scalability

#### ADR-29: Recurring work is a job with a stored configuration and a schedule
`dsn~recurring-jobs~1`

Partition maintenance, state verification, and replication run as jobs whose configuration is in the configuration database.

A recurring job declares what happens when a run overlaps the previous one (skip, the default, or queue), how far back it catches up runs it missed while no instance ran (a catch-up window, so a two-day outage runs month-end interest once), and it can be paused and backfilled for a past period (maintainer, 2026-12-11, T9).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-47: Instances coordinate through persisted events, with reconciling listeners
`dsn~instances-coordinate-through-persisted-events~1`

An instance learns about a change of shared state from its events in the configuration database (LISTEN/NOTIFY as a wake-up, the event table as the truth), and reconciles on startup.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`
- `constr~configuration-database-durable-on-failover~1`

#### ADR-51: Production code keeps no static mutable state; infrastructure is a bean behind a port
`dsn~no-static-mutable-state~1`

`StaticStateArchitectureTest` refuses static mutable fields in production code.

Status: draft

Covers:
- `constr~horizontal-scalability~1`

Needs: utest

#### ADR-52: Every instance works with others; a local cache is never the only source of truth
`dsn~no-local-cache-as-only-truth~1`

A cache is rebuilt from the configuration database or the reference database and invalidated by events.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-53: Every reaction to an event is a documented policy with its reaction kind
`dsn~event-reactions-are-documented-policies~1`

`doc/design/event_api.md` lists every event, its listeners, and their guarantee; each receiver is idempotent (`EventPolicyArchitectureTest`). The listeners of one event run in no fixed order, so no policy depends on another policy of the same event having run;
when steps need an order, completeness, or compensation, a use case or a process manager orchestrates them (ADR-101)
(maintainer, 2026-12-08).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-55: All background work runs on one Spring scheduler and one executor
`dsn~one-scheduler-one-executor~1`

Jobs, listeners, and channel delivery share one scheduler and one virtual-thread executor with explicit limits.

Status: draft

Needs: impl, utest

Covers:
- `constr~horizontal-scalability~1`

#### ADR-120: The gateway coordinates the nodes of client applications
`dsn~gateway-coordinates-client-nodes~1`

Client nodes register and send heartbeats to the gateway through its message protocol; `NodeMembership` and `SegmentAssignment` are event-sourced aggregates in the configuration database; the gateway assigns the segments of consumer groups (ADR-103) and command segments (ADR-106) evenly, rebalances on join, leave, or expiry, and numbers each assignment with an epoch that fences stale nodes. Before this exists, nodes claim segments in the application's database (ADR-87).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-149: A buffered schema answers asynchronous writes once their batch is durable in object storage
`dsn~buffered-asynchronous-writes~1`

On any schema the client may write, outside a replicable one, asynchronous transactions are gathered for at most
`sgc.gateway.buffer.flush-interval` and written as one immutable chunk of the schema's write log in S3-compatible
object storage in ADR-156's proprietary format as GH-54 measured it: each instance uploads its batch as one immutable
object with a conditional create, commits the batch's metadata in the instance group, which gives the transactions their
positions per log in commit order, and a compactor writes one object per log with a chained checksum; each transaction
carries the client's idempotency key, and each client is answered once its batch is committed. Intake opens no
connection to the reference or the configuration database, so PostgreSQL never carries a commit per client
transaction. A leader-only applier reads the log in order and applies many transactions in one database transaction
with the gateway's own apply login, which acts for no one (ADR-145), each in a savepoint of its own with the session's
`search_path` of its intake, on the apply sessions of ADR-180, recording the applied position in the same transaction;
a transaction that fails is rolled back to its savepoint and kept with its error while the rest of the batch is
applied, and a backlog past `sgc.gateway.buffer.max-backlog` is refused with a retryable error
(`buffer-asynchronous-writes-of-a-schema-in-the-gateway`; maintainer, 2026-12-09 and 2026-12-14: "confirm all", after
the reference project).

A resend must be the same transaction: the instance group remembers each key with the ID and the digest of its first
transaction, computed at intake over its statements, their values in text form, the search path, and the role; in
commit order, every peer answers a transaction with the same digest as a resend and refuses another one under the key
with SQLSTATE `22023` and `E-SGC-131`, which names the key only; a key remembered before digests were kept is a
resend (`refuse-a-resend-that-is-not-the-same-transaction`; maintainer, 2026-12-17: "confirm all", after a client
library's handoff).

Two write modes, chosen per buffered schema, as Kafka offers diskless and replicated topics side by side (maintainer,
2026-12-13: "confirm all"): `object-storage`, the default, answers once the chunk is in object storage and its Raft
entry is committed, durable on disks in several zones, with nothing but metadata crossing zones; `replicated` answers
once a majority of the Raft peers hold the chunk, in milliseconds, at the price of the chunk's traffic between zones,
and uploads it to object storage afterwards.

No statement declares a buffered schema (maintainer, 2026-12-14): the first asynchronous transaction on a schema
checks that it exists and that the DBA granted the apply login the writes on its tables, then registers it internally,
with its write log, in `sgc_gateway_schema`, and goes on; a missing schema and a missing grant of the apply login get
one refusal, like a missing privilege (`42501`, `E-SGC-98`, ADR-173), whose mitigation names both of the DBA's steps,
so a client cannot tell whether the schema exists. A replicable schema is never
buffered: its asynchronous writes go to its transaction log.

A registration ends when its schema is gone (maintainer, 2026-12-16, gap review of
`end-a-buffered-registration-when-its-schema-is-gone`): after a run, at most once per
`sgc.gateway.schema-configurations.refresh-interval` (maintainer, 2026-12-16: "confirm"), the leader asks the reference, in the apply
login's own session, which registered schemas it may still use (`has_schema_privilege(..., 'USAGE')`, which is false for
a dropped schema too), and ends the registration of each one it may not use whose applied position has reached its
log's last position, read again after that check, with an audit row by `gateway apply` and the warning `W-SGC-119`.
The catalog decides, never a SQLSTATE: PostgreSQL refuses a write to a dropped schema with `42P01` like a dropped table,
and a `42501` on one table only dead-letters its transaction. The registration is a row of `sgc_gateway_schema` and the
log's positions live in the instance group, so the apply follows the log, never the registration: a transaction another
instance appended while the registration ended, from a configuration up to one refresh interval old (ADR-52), is still
applied or dead-lettered, and a later asynchronous write registers the schema again and continues its log's positions.

Each installation keeps its write log under a prefix of its own, `sgc.gateway.object-storage.prefix`, and claims it
before any call: the instance group agrees on one installation ID, the first committed proposal winning, and the
prefix's object `installation` holds it, created with a conditional create. A prefix whose `installation` holds
another ID belongs to another installation: asynchronous writes are refused (`E-SGC-116`) and the retention removes
nothing there, so two installations sharing a bucket never remove each other's uploads (maintainer, 2026-12-16: "fix
in this pr", after the reference project). The applier builds SQL only from names that match
`[a-z_][a-z0-9_]{0,62}`, and runs the buffered statement unchanged with its values as quoted literals.

Measured (`doc/experiments/buffered-asynchronous-writes.md`, 2026-12-16): at the default flush interval of 2 ms a
client waits about 9 ms for the answer, 16 ms at p99, on SeaweedFS with one instance; the defaults of the flush
interval and size stay.

A producer orders its writes into a schema (maintainer, 2026-12-18: "confirm all", GH-96): the instance group keeps each
producer session, per role, producer, and schema, in its state and decides each write's sequence number and epoch in
commit order, so every instance decides alike; the in-flight limit counts the session's positions not yet applied in
the whole group; the group keeps 100,000 sessions and forgets the oldest one with nothing in flight beyond that. A
deadline is an absolute time in the batch's object, the intake's time plus the marker's duration, and the apply keeps a
write whose deadline passed before the apply started as a dead letter (`57014`) without running it.

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~database-neutral-core~1`
- `thrt~a-client-exhausts-the-gateways-resources~1`
- `thrt~an-installation-removes-another-installations-write-log~1`
- `thrt~the-appliers-sql-is-injected~1`
- `thrt~a-reused-idempotency-key-reveals-another-transaction~1`
- `thrt~another-client-fences-a-producer~1`

#### ADR-150: The client chooses synchronous or asynchronous writes per transaction
`dsn~write-mode-chosen-per-transaction~1`

The first write of a transaction carries `/* sgc: async */` or `/* sgc: sync */`, or the session sets `sgc.write_mode`; without either the transaction is synchronous, since a schema has no default write mode (maintainer, 2026-12-14), and a later write with the other choice is refused. Without the gateway the marker is a comment. An asynchronous transaction's idempotency key comes with the marker, `/* sgc: async key='pay-4711' */`, or, for a driver that strips comments, from `SET LOCAL sgc.idempotency_key` inside the transaction; a resend with the same key is answered with the first answer and applied once, and a transaction without a key is not deduplicated. An asynchronous write reports 0 rows in its command tag and a notice with a warning code and the transaction's ID, because its rows are known only at apply (maintainer, 2026-12-14).

Status: draft

Needs: impl, utest

Covers:
- `constr~database-neutral-core~1`

## Persistence

#### ADR-6: A PostgreSQL configuration database, migrated by Flyway, off the client's path
`dsn~postgresql-configuration-database~1`

Every instance shares one configuration database (PostgreSQL, schema `sgc`), migrated by Flyway at startup with Flyway's lock so instances that start together migrate once. Ordinary client statements never wait for it. Its tables are mostly the event and state tables the composer generates (ADR-77).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-67: The events of the configuration are its only authority
`dsn~configuration-events-are-the-only-authority~1`

An instance reads settings from the configuration state, rebuilt from events when in doubt; a setting is changed only by appending an event.

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

#### ADR-77: The gateway's configuration is plain SQL tables of a replicable schema
`dsn~gateway-configuration-in-replicable-sql-tables~1`

Configuration settings, subscribers, the replication lease, durable operations, and administrator actions are plain SQL
tables of the gateway's configuration schema, an exclusive replicable virtual schema written through the gateway's own
transaction log; the administrator audit is an append-only table of it. So the configuration is replicated and
replayable like a client's schema, without aggregates.

The gateway is not built on its client library, Semantic Graph Composer, because that library depends on the gateway's
JDBC driver; aggregates of the gateway would make the two projects depend on each other (maintainer, 2026-12-17,
replacing the earlier plan to move the configuration onto composer aggregates in phase 3).

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

#### ADR-95: The gateway's lifecycles are event-sourced, replayable processes, and its failures are dead letters
`dsn~self-hosted-lifecycles-and-dead-letters~1`

The gateway is built from specification to deployment the way a client application is built with it. Every lifecycle of the gateway (an instance's startup, a subscriber's apply, a promotion, a durable operation, a channel delivery) is an event-sourced aggregate, so it can be travelled back in time and replayed after a fix. The configuration database is an event log that each instance applies to its own lifecycle. Every failure that waits for a person is a dead-letter aggregate (`DeadLetterParked`, `DeadLetterRetried`, `DeadLetterDiscarded`); a retry replays the original events through the same handlers, and other business processes on the gateway use the same pattern. The planning-audit gate `built-as-the-gateways-own-client` checks each issue.

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

#### ADR-129: The gateway serves a catalog of data products as SQL, kept as events
`dsn~event-sourced-data-product-catalog~1`

Publishing a data product description records it in a `DataProductCatalog` aggregate of the configuration database (ADR-95); the gateway serves the catalog as views of the schema `sgc_catalog` (data products, ports, schemas, owners, service levels with their current values, and lineage), so an analyst finds every product with SQL from any tool, and the catalog can be travelled back in time.

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

## Database Neutrality

#### ADR-56: Databases join through plugins behind the database SPI
`dsn~database-plugins-behind-spi~1`

`sgc-database-spi` defines the ports: `SqlDialect` (DDL and DML of event, state, and outbox tables, replay and as-of queries), `WireProtocolServer`, `LoginForwarder`, `GrantInspector`, `NativeTransactionLogReader` (required of a reference database, ADR-160), `ChannelNotifier`. A plugin implements them and is found by `ServiceLoader` (composer) and Spring auto-configuration (gateway). `sgc-database-postgresql` is the only plugin for now; `DatabaseNeutralityArchitectureTest` refuses a database-specific dependency outside a plugin.

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: impl, utest, itest

#### ADR-57: The gateway serves the reference database's wire protocol through its plugin
`dsn~wire-protocol-through-plugin~1`

For PostgreSQL, the plugin serves protocol v3: startup, SSL negotiation, authentication relay, simple and extended
query, COPY, cancel; the gateway relays messages without rewriting them. The protocol has its own port, served by a
connector of the instance's Jetty server, beside the HTTP connector of ADR-75, as the reference project serves its
database's protocol: one server, one lifecycle, one graceful shutdown. The plugin reads what a connection's first bytes
ask for (`WireProtocolServer.open`): the connector answers an `SSLRequest` and starts TLS, or starts TLS at once for
direct TLS, with ALPN `postgresql`, or hands the unencrypted connection, such as a `CancelRequest`, to the plugin. The
plugin then serves the session over blocking streams on a virtual thread of the connector's own pool, apart from
Jetty's request limit, with a `ProtocolSession` for the gateway's decisions: the TLS towards the reference, the
reference a login's `database` names, and the route of each statement (ADR-177). The plugin relays message by message;
a refused statement is replaced by a `Sync`, and the gateway's `ErrorResponse` goes out just before the
`ReadyForQuery` it returns, so a pipeline's answers keep their order; after a statement that can change the search
path, the plugin asks the database for `current_schema()` before it passes the statement's `ReadyForQuery` on
(maintainer, 2026-12-09). A session idle for `sgc.gateway.protocol.idle-timeout` (1 h) is closed, as the reference
project does.

Considered alternatives:

1. A plain `ServerSocket` beside Jetty, with blocking sockets on virtual threads: simpler to write, but a second
   network stack with its own lifecycle and shutdown, outside the Traefik, HTTP/2, and Jetty deployment that the
   reference project measured (maintainer, 2026-12-09).

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: impl, utest, itest, dsn

#### ADR-161: The gateway presents the reference database's own certificate to protocol clients
`dsn~database-certificate-at-the-gateway~1`

The protocol connector answers `SSLRequest` and direct TLS with the reference database's own certificate and key, and
talks TLS to the database, so a password login's SCRAM channel binding (`tls-server-end-point`) passes through the
gateway unchanged: a client keeps its driver's defaults, also `channel_binding=require`, and changes only the host. The
certificate names the gateway's host as well as the database's, and both rotate together; the key store and its
password come from secret references (ADR-137).

**Both directions (maintainer, 2026-12-08):** the key store is one Vault field holding the PKCS12 file
(`sgc.gateway.protocol.keystore`, a secret reference like its password), read again when it rotates. Towards PostgreSQL
the gateway is a TLS client with `verify-full`: it checks the database's certificate against the database's CA and its
host name, with the CA certificate from `sgc.gateway.protocol.upstream-trust`, also a secret reference, which is not
secret but is kept from tampering and rotates the same way. A database whose certificate does not match is refused
with an error code and a mitigation, and readiness names the database. The gateway logs in with each client's own
login (ADR-58) and presents no client certificate of its own; client certificates for its apply login wait
until a database requires them.

**The gateway's own certificate by default (maintainer, 2026-12-10, ADR-182):** the key store in
`sgc.gateway.protocol.keystore` decides the mode, and the user guide and the deployment give the connector a
certificate of the gateway's own, so that an instance holds no database key: the safest choice, at no cost in speed,
and the only one for a managed database such as Amazon RDS, Cloud SQL, or Azure Database for PostgreSQL, whose provider
never hands out the server's key (`constr~managed-postgresql-supported~1`). A password login then works only with
`channel_binding=disable`, and a token login (OAUTHBEARER, which has no channel binding) works unchanged; a login that
PostgreSQL refuses for its channel binding answers with `E-PG-9`, whose mitigation names both (maintainer, 2026-12-08).
An installation may still present a reference database's own certificate, so that password clients keep channel
binding and change only the host: the gateway compares the certificate it presents with each reference's when it
connects, and warns once per reference with `W-SGC-45` in the operator's log; the `client-secret` mode of ADR-58 warns
with `W-SGC-46` at every start. The warnings stay in the operator's own log (`constr~no-internal-telemetry~1`).

Rationale:

`probe-which-protocol-postgresql-drivers-speak` (`doc/experiments/driver-protocol.md`, DB-1): behind a gateway with its
own certificate, every driver's default login fails with `SCRAM channel binding check failed`, and the gateway cannot
repair it in the protocol; with the database's certificate, the JDBC driver, psycopg, pgx, and `psql` all log in, also
with `channel_binding=require` (maintainer, 2026-12-08).

Considered alternatives:

1. Plain text from the gateway to PostgreSQL: default logins work without binding, but a client that requires binding
   is refused, and the hop to the database is not encrypted.
2. The database's own certificate by default, as decided on 2026-12-08: password clients unchanged except for the
   host, but every instance holds the database's key; superseded as the default by ADR-182 (maintainer, 2026-12-10),
   and kept as the installation's choice, with its warning.
3. A setting `sgc.gateway.protocol.certificate` naming the mode: it could disagree with the key store it describes;
   the gateway compares the certificates instead.

Status: draft

Covers:
- `constr~database-neutral-core~1`
- `thrt~channel-binding-is-downgraded~1`
- `thrt~the-gateway-trusts-an-unknown-database~1`

Needs: impl, utest, itest

#### ADR-181: The PostgreSQL protocol has its own Traefik entry point, with TLS passed through to the gateway
`dsn~postgresql-protocol-entry-point~1`

The PostgreSQL protocol reaches the gateway through its own Traefik TCP entry point (port 5432 by default), which passes
TLS through to the protocol connector of an instance instead of ending it, both after an `SSLRequest` and with direct
TLS. Traefik only picks an instance; the connector ends TLS itself (ADR-161). Each instance takes at most
`sgc.gateway.protocol.max-sessions` sessions, apart from Jetty's request limit, and refuses one more with PostgreSQL's
`53300` and an error code; during the readiness drain it accepts no new connection, ends idle sessions at once with
`57P01`, and gives a session in a transaction until `sgc.gateway.protocol.drain-timeout`.

Settings, each with its default:

* `sgc.gateway.protocol.max-sessions` 10,000 per instance; every session holds one database connection, so the DBA
  sizes it with the database's `max_connections`, which refuses beyond its own limit with the same `53300`;
* `sgc.gateway.protocol.drain-timeout` 20 s, so the 10 s readiness drain and the protocol drain, which run at the same
  time, fit Kubernetes' default grace period of 30 s; a longer timeout needs a longer
  `spring.lifecycle.timeout-per-shutdown-phase` and grace period.

The plugin leases each session before it connects to the database (`SessionLease`), tells the lease whether the session
is in a transaction from PostgreSQL's `ReadyForQuery`, and ends the session when the lease ends it. The rules are the
domain class `ProtocolSessions` (`dom~protocol-sessions~1`).

Rationale:

The gateway must read each login and each statement, so TLS cannot end at Traefik, whose HTTP router also cannot carry
PostgreSQL's `SSLRequest`. The reference project made the same choice for its database protocol. A JDBC pool keeps its
idle connections open forever, so a drain that waits for every session to end never ends; ending idle sessions at once
lets the pools reconnect to another instance.

Considered alternatives:

1. TLS ended at Traefik and re-encrypted to the instance: the client would see Traefik's certificate, which breaks
   channel binding (ADR-161), and Traefik cannot read PostgreSQL's `SSLRequest`.
2. A drain that waits for every session: a rolling restart would never finish with connection pools.

Status: draft

Covers:
- `dsn~wire-protocol-through-plugin~1`
- `thrt~a-client-exhausts-the-gateways-resources~1`

Needs: impl, utest, itest

#### ADR-79: The PostgreSQL plugin targets PostgreSQL 18 and is pinned by study tests
`dsn~postgresql-18-target~1`

The plugin's integration tests run on the PostgreSQL 18 image of `SharedTestDatabase`; a behavior the plugin depends on is pinned by a `*StudyIT` and recorded in `doc/design/postgresql_database_issues.md` (`document-database-issue`).

Status: proposed

Covers:
- `constr~supported-database-versions~1`

## Event Sourcing

#### ADR-69: A save answers with the stream's new version and the recorded time
`dsn~save-answer~1`

A generated repository's `save` returns the new version, the global position of the last event, and the recorded time; a conflict is a `ConcurrencyConflictException` with both versions. The expected version is one of four: an exact version, `NO_STREAM` (the stream must not exist yet), `STREAM_EXISTS` (it must exist, at any version), or `ANY` (no check); the gateway's event-sourcing messages take the same four (maintainer, 2026-12-11, E2).

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-70: One event table per aggregate type, partitioned by recording time
`dsn~event-table-layout~1`

`<aggregate>_event(stream_id, version, event_type, event_version, payload jsonb, metadata jsonb, transaction_id, recorded_at, global_position)`, natively range-partitioned by `recorded_at`, which makes it the time series; its primary key is `(stream_id, version, recorded_at)`, because PostgreSQL requires the partition key in every unique constraint of a partitioned table (DB-7). One version per stream is kept by the unpartitioned `<aggregate>_stream(stream_id, version)`: a save updates its stream's row from the expected version in the events' transaction, or inserts it for a new stream, so two saves of the same version never both commit. A separate idempotency table keys saves by client key. Until partition maintenance exists (`maintain-the-time-partitions-of-event-tables`), the migration creates the partitions of the next 12 months and a default partition (maintainer, 2026-12-09).

Status: draft

Covers:
- `constr~event-sourcing-integrity~1`

Needs: impl, utest, itest

Since ADR-204 the events leave PostgreSQL: `remove-the-event-and-outbox-tables-from-the-generated-ddl` removes this
table from the generated DDL and replaces this decision.

#### ADR-71: The state is applied from the event log, with the position it reached
`dsn~state-applied-from-the-event-log~1`

`<aggregate>_state` has one typed column per field, the version, and the validity period `valid tstzrange`. The applier
of ADR-204 closes the previous period and opens the new one for every save of a batch, and records the log position it
applied in the same transaction (ADR-118), so a crash re-applies from that position, once, and `WHERE valid @> t`
answers as of `t`. A client reads its own writes because a read after a save waits for the save's position to be
applied (ADR-204). Until 2026-12-13 the state was written in the events' SQL transaction; the events left PostgreSQL
(maintainer, 2026-12-13).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-173: Schemas are declared only with SQL through the gateway
`dsn~schemas-declared-only-with-sql~1`

How the gateway treats a schema is declared only with SQL statements of the gateway, sent through it like any statement
(ADR-66), and only for the schemas that need a declaration: `CREATE REPLICABLE VIRTUAL SCHEMA` and `CREATE EXCLUSIVE
REPLICABLE VIRTUAL SCHEMA`, with their `DROP`. Every other schema needs none: it passes through to its reference, and
any schema the client may write takes asynchronous writes, for which the gateway registers it internally at its first
asynchronous write (ADR-149). No statement declares a buffered schema, and `CREATE GATEWAY SCHEMA` and `DROP GATEWAY
SCHEMA` are removed by `remove-pass-through-declarations-and-require-an-existing-schema`, while `SHOW GATEWAY SCHEMAS` stays as a
read-only view of the declarations and registrations of the session's reference that the client's role may use, naming
a declarer only to itself (maintainer, 2026-12-14: "we should only support explicit
'creation' of replicable and exclusive replicable schemas"). No file or property of the release declares a schema. Only the
schema's owner or the DBA may declare it, as PostgreSQL decides in the client's own session (`pg_has_role` on the
schema's owner: the owner, a member of its owner role, or a superuser). A declaration never creates a schema, of any
kind, the virtual ones included (on PostgreSQL: replicable and exclusive replicable; it has no materialized or external
virtual schema, maintainer, 2026-12-14): the DBA creates the schema with its roles and grants on every database it
names before it is declared. A schema that does not exist there gets the same refusal as a missing privilege,
PostgreSQL's SQLSTATE `42501` with one error code and a mitigation that says to ask the DBA, so a client cannot probe
which schemas exist; an existing schema is validated against the requirements of its kind (for example the grants of
the gateway's apply login, an empty schema where the kind starts empty; for an exclusive replicable virtual schema an
owner role whose only writer is the apply login, of which the declarer is a member without its privileges, DB-18,
maintainer, 2026-12-20) and only then registered,
and the client gets a success answer. `DROP` removes only the registration and what the gateway itself created; the
schema stays for the DBA (maintainer, 2026-12-14: "schema, roles and permissions must be set by dba", after the
reference project; `remove-pass-through-declarations-and-require-an-existing-schema`). A declaration names the session's own reference and runs outside a transaction
(maintainer, 2026-12-09, gap review of `declare-gateway-schemas-with-sql`, as the reference project does); each declaration is
a row of `sgc_gateway_schema` with its audit row until phase 3 moves it onto the schema-declaration aggregate (ADR-77), and
tests and Rewind Bank create their schemas as the DBA in their fixtures (maintainer, 2026-12-08, confirming the review
of the reference setup; 2026-12-09, phase 1 of the build order; 2026-12-16). The pass-through declarations of earlier
releases are removed by a migration and, after a rolling upgrade, at every start, each with its audit row; routing and
listing ignore one until then.

Status: draft

Needs: impl, utest

Covers:
- `constr~predictable-public-api~1`

#### ADR-72: Repositories and DDL are generated at build time from annotations
`dsn~build-time-repository-generation~1`

The `sgc-composer` annotation processor reads `@Aggregate`, `@AggregateId`, `@Field`, `@CommandHandler`, `@EventSourcingHandler`, `@DomainEvent(version, channels)`, and `@Upcaster` (ADR-81), writes `META-INF/sgc/domain-schema.json`, and generates a `<Aggregate>Repository` and a Flyway migration with the chosen plugin's `SqlDialect`. The application sends that SQL through the gateway, which passes it through, so replication and checksums treat it like any SQL and no client depends on a gateway parser. Clients that do not use Java send JSON parameters, which the gateway turns into the same SQL (ADR-172).

The domain schema is written since `describe-aggregates-with-annotations-and-compile-a-domain-schema`; the
repositories and the DDL come with their issues. The generated DDL also creates the PostgreSQL part of ADR-179: the time-partitioned
event table for the hot partitions, the catalog of the Parquet files, the checkpoints, and the bitemporal state
history.

Status: draft

Needs: dsn, impl, itest

Covers:
- `constr~database-neutral-core~1`

#### ADR-172: JSON parameters become SQL through one generated statement set, in the client or in the gateway
`dsn~json-parameters-become-sql-through-one-statement-set~1`

The Service API of a context is its use cases, generated as application services with parameters that are also JSON
documents (`generate-the-service-api-of-each-context-as-application-services`); HTTP, the gateway's protocol, and
messaging are adapters behind their primary ports (ADR-20). The Event API's messages have JSON payloads too (ADR-123). The composer generates, per aggregate, one set of statements in the plugin's dialect (ADR-72)
that turns those parameters into SQL. A Java client runs it in its generated repository, so the gateway passes plain SQL
through without parsing it; every other client sends the JSON parameters and the gateway runs the same set
(`publish-domain-schemas-and-translate-event-sourcing-messages`). Both paths write the same SQL, so replication,
checksums, and replay never see a difference (maintainer, 2026-12-08: "convertable to sql (either in the client, or in
the gateway, your decision)").

Considered alternatives:

1. Only in the gateway: every Java save would pay a parse and a translation in the hot path, and the gateway would need
   a parser for the generated SQL's shape.
2. Only in the client: Python, Go, and REST clients would have to generate SQL themselves, or get no guarantees.

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-73: No breaking change, through declared upcasts
`dsn~no-breaking-change-through-upcasts~1`

The composer compares the new domain schema with the previous published one and fails the build on a breaking change without an `@Upcast`; generated repositories upcast older events when they load and older commands when they save.

Status: proposed

Covers:
- `constr~no-breaking-change~1`

#### ADR-74: Corrections rewind and replay, never rewrite history
`dsn~correction-by-rewind-and-replay~1`

A correction is an event naming the wrong event's version; the state is rebuilt by replaying from the wrong event with the correction applied.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-76: Object storage keeps the event log append-only
`dsn~append-only-event-log-enforced-by-object-storage~1`

The events live in batch objects of the aggregate's log in object storage (ADR-204) and later in its Iceberg table
(ADR-179); neither is ever changed. A batch object is written once, with a conditional create (`If-None-Match: *`,
ADR-155), with credentials that can create and read but not delete; only the compacting job of ADR-179 may remove a
batch object, and only after its events are committed to the Iceberg table, whose data files are immutable too. No
event is ever updated or deleted. Until 2026-12-13 a trigger refused `UPDATE`, `DELETE`, and `TRUNCATE` on a PostgreSQL
event table; that table goes away with `remove-the-event-and-outbox-tables-from-the-generated-ddl`.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-78: Channels read the event log by position, as Kafka consumers do
`dsn~channels-read-the-event-log-by-position~1`

A channel's consumers read the aggregate's log after their confirmed position, at least once, in stream order, as
Kafka consumers read a topic; a save writes no outbox row, because its events are in the log once it is answered
(ADR-204). The applier of ADR-204 wakes the consumers when it applied a batch. Until 2026-12-13 a save wrote one
outbox row per channel of each event in PostgreSQL.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-81: Aggregates handle commands and change state only through event-sourcing handlers
`dsn~command-and-event-sourcing-handlers~1`

A command handler (`@CommandHandler`, on a constructor for a creating command) checks the rules and records events with `AggregateLifecycle.apply`; only `@EventSourcingHandler` methods change the state, so handling a command and replaying its events give the same state. Commands are records with `@TargetAggregateId`; a `CommandGateway` loads the target aggregate, runs the handler, and saves it with its repository. Event processors (`@EventHandler`, `@ResetHandler`) keep their position and can be reset and replayed.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-82: The aggregate model is generated from the specification with a generation gap
`dsn~aggregate-model-from-specification~1`

The composer reads each context's `model.md` (its commands with actor, aggregate, events, and failures, ADR-44) and `glossary.md` (the types), and generates the command and event records and an abstract `<Aggregate>Base`; the developer's `<Aggregate> extends <Aggregate>Base` is never written by the generator. From its Processes table, it also generates the bases of the policies: a process manager's `<Process>Base` (`@ProcessManager`, `@StartsProcess`, `@ProcessEventHandler(associationProperty)`, `@EndsProcess`) and a consumer group's handler base (`@ConsumerGroup`, with `@SkipOnReplay` where the effect is outside the database). The specification is the one source of the model's shape, and the event-storming timeline is how it is derived (ADR-122).

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-83: Repositories read with raw SQL of the database
`dsn~repositories-read-with-raw-sql~1`

Writes are generated (ADR-72); reads are raw SQL in query methods of the repository interface (`@SqlQuery`), implemented by generated code that binds named parameters and maps rows to records. A query never writes, which the generated code checks by running it read-only.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-87: Event processors split their work into segments claimed in the database
`dsn~segmented-event-processors~1`

An event processor divides streams into segments by a hash of the stream identity; each application instance claims segments with an expiring claim in the database and processes them in parallel, in global order within a stream, so adding instances adds throughput. A segment's stored position moves up to the visibility horizon (ADR-104) also when no event in between matched its handlers, so a restart never rescans events it filtered out (maintainer, 2026-12-11, E5).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-88: Streams are keyed by hashes of their business keys
`dsn~hash-keys-of-business-keys~1`

The stream identity is SHA-256 of the aggregate type and its business key (`@AggregateId`) in the canonical text of its logical type (ADR-80), stored next to the business key; saves need no sequence, every database computes the same key, which keeps replica checksums equal (ADR-80), and event-processor segments split by it (ADR-87).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-89: Every state row carries a hashdiff of its attributes
`dsn~state-row-hashdiff~1`

The generated save stores the hash of the state row's attributes in the canonical form of ADR-80; `verify()`, the subscriber's direct-write check, and the chained checksum compare it instead of every column.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-90: Every event names its record source
`dsn~event-record-source~1`

The event metadata holds the client (the token's client or the role), the login role (`session_user`), and the path (`repository` or `message`); the repository and the gateway's message translation fill it, never the client's payload. It also holds the correlation ID (the business operation the event belongs to, carried unchanged from command to event to the next command) and the causation ID (the command or event that caused it); every generated save, `CommandGateway` command, and process-manager step fills both, and both are indexed, so one query returns every event of one operation across aggregates (maintainer, 2026-12-11, E6).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-91: References between aggregates are append-only link tables
`dsn~append-only-link-tables~1`

`@AggregateReference(role)` on a field generates `<aggregate>_<target>_link(link_hash, from_hash_key, to_hash_key, role, recorded_at, record source)`, written in the transaction of the event that sets the reference, append-only like the event table (ADR-76).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-92: Links that can end carry their effectivity period
`dsn~link-effectivity-periods~1`

`@AggregateReference(role, effective = true)` adds `effective tstzrange` to the link's derived current view, closed by the event that ends the link; the link rows themselves stay append-only.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-93: Point-in-time tables are generated and derived
`dsn~derived-point-in-time-tables~1`

`@PointInTime("daily")` on an aggregate generates `<aggregate>_pit(hash_key, point, state columns)`, filled by a leader-only job (ADR-29) from the state's validity periods and rebuildable from the events; it is never written by a save.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-94: Raw events and derived data are kept apart
`dsn~raw-events-and-derived-data~1`

Only event and link tables are raw; every other generated table (state, current links, point-in-time, idempotency, processor positions) is derived, documented as such in the generated DDL, and has a rebuild; `DerivedDataArchitectureTest` checks that every derived table of a domain schema has its rebuild.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-101: Process managers are event-sourced and found by an association property
`dsn~event-sourced-process-managers~1`

`@ProcessManager` classes get a generated stream per instance (`<process>_event`, `<process>_state`) keyed by the hash key of the association value (ADR-88); `@ProcessEventHandler(associationProperty = "transferId")` routes an event to the instance with that value, `@StartsProcess` creates it, `@EndsProcess` closes it. Handling an event, recording the process's own event, and sending its commands happen in one transaction through the outbox (ADR-78), so any application instance continues the process and a replay rebuilds it; the gateway's own multi-step lifecycles (promotion, a subscriber's catch-up) use the same pattern (ADR-95).

A second start of an instance that runs is no change, and a start after `@EndsProcess` is declared: `@StartsProcess(reuse = REFUSE)`, the default, refuses it, and `ALLOW` starts a new instance with the same association value (maintainer, 2026-12-11, T5).

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

#### ADR-102: Handlers with outside effects are skipped on replay
`dsn~side-effects-skipped-on-replay~1`

`@SkipOnReplay` on an `@EventHandler` or `@ProcessEventHandler` keeps it out of a reset, rebuild, correction replay, or dead-letter retry; the processor tells a replay from live delivery by its stored position. A process manager's commands are not resent on replay: its rebuilt state already holds them. Every unmarked handler must be idempotent, which the replay tests of ADR-99 check.

The framework gives every handler its time, random values, and new identifiers (`now()`, `random()`, `newId()`) and records them with the step, so a replay gets the same values; a handler never reads the JVM's clock or random source itself, checked by an architecture test (maintainer, 2026-12-11, T1, after a workflow engine's deterministic APIs).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-103: Event handlers run in consumer groups with configured segments
`dsn~consumer-groups-with-segments~1`

`@ConsumerGroup("statements")` on a handler class puts it into a group (the default group is the class name); `sgc.consumer-groups.<group>.segments` fixes the number of segments and `sgc.consumer-groups.<group>.threads` the threads per node; nodes claim segments with expiring claims in the database (ADR-87) and rebalance when a node starts or its claim expires, so the number of nodes is set only by how many run.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-104: Writers take no table or global lock; readers use a visibility horizon
`dsn~no-table-locks-visibility-horizon~1`

A save inserts into the event table under the primary key `(hash_key, version)` and upserts its state row: only row locks of its own stream, and the expected version refuses a concurrent save of the same stream. Global order for processors comes from one position sequence per schema, shared by all its event tables and assigned at insert, plus the transaction ID, so a processor reads several aggregate types merged in one order (maintainer, 2026-12-11, E4); the order is that position (`pg_current_xact_id()` in the PostgreSQL plugin); a processor reads only positions of transactions older than the visibility horizon (`pg_snapshot_xmin(pg_current_snapshot())`), so a late commit is never skipped and no writer is serialized by a table lock or an advisory lock on the table. The dialect supplies the horizon (`SqlDialect.visibilityHorizon`).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-105: A save that spans aggregates locks them in hash-key order
`dsn~multi-aggregate-lock-order~1`

The default is one aggregate per transaction, with process managers between them (ADR-101); when a command saves several aggregates in one transaction, the generated repository writes them in hash-key order, so two such saves cannot deadlock.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-106: Commands are routed to the node that owns the aggregate's segment
`dsn~command-routing-by-aggregate~1`

`CommandGateway` sends a command to the node that holds the claim on the target aggregate's command segment (by hash key, ADR-88), over the database-backed claim table and a direct call between nodes; commands of one aggregate are then handled one after the other on one node, so expected-version conflicts become rare, and a node that does not own the segment forwards or, if the owner is gone, takes the claim. Routing is an optimization: correctness still rests on the expected version.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-108: Roots and entities get current and history tables
`dsn~current-and-history-tables~1`

Next to the history table `<aggregate>_state` (ADR-71), the composer generates `<aggregate>_current` (primary key `hash_key`, one row per root, upserted by each save) and, for each `@AggregateMember` entity with its `@EntityId`, `<aggregate>_<entity>_current` and `<aggregate>_<entity>_state`; all are derived (ADR-94) and written in the events' transaction. Indexes are generated for the reads: the primary key and the business key on current tables, a GiST index on `valid` of history tables, BRIN on `recorded_at` of event tables, and `@Indexed` fields.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-109: Each event type gets a typed view
`dsn~typed-event-views~1`

`<aggregate>_<event>` (for example `account_money_deposited`) selects the event table's rows of that type with one typed column per payload field of the latest event version, upcasting older versions in the view where a default suffices; analytical queries read columns, not JSON.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-110: Snapshots are configured per aggregate, derived, and used by every replay
`dsn~configurable-derived-snapshots~1`

Snapshots are off by default, a last resort for a stream that cannot be kept short (maintainer, 2026-12-11, E8); `@Aggregate(snapshotEvery = 100)` and `@SnapshotRevision("1")` turn them on, overridden by `sgc.snapshots.<aggregate>.every-events`, `.at-points` (for example `daily`, aligned with point-in-time tables), and `.mode` (`inline` in the save's transaction, or `background` by a consumer group, the default). `<aggregate>_snapshot(hash_key, version, recorded_at, revision, state)` is derived. The glossary calls it a **state
checkpoint**, set apart from Iceberg's table snapshots; the IDs and slugs that say "snapshot" stay stable. Background
checkpoints are written by the gateway instance that owns the aggregate's partition (ADR-138), not by a central job, so
they scale with the partitions; each records the event position (and, on Iceberg, the table snapshot) it covers, is
committed like any other write of its store, and after a crash the partition's next owner continues from the last committed one.
Current state is read from the state tables and needs no checkpoint; as-of reads, point-in-time tables (ADR-92), rebuilds,
and new subscribers start from the nearest checkpoint; load, `replay(id, upTo)`, and a correction's replay start from the latest snapshot at or before their version and time with the current revision; a correction drops the snapshots after the corrected version and rebuilds them. The property tests of ADR-99 compare every replay with and without snapshots.

Each aggregate type has a metric of events per stream with a warning threshold; a stream that grows without end is closed by a period end, a terminal event (ADR-198) and a new stream that carries the balance forward, before snapshots are turned on (maintainer, 2026-12-11, T6).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-111: Aggregates run as sharded, event-sourced actors
`dsn~aggregates-as-sharded-event-sourced-actors~1`

`sgc-client` hosts each aggregate and process-manager instance as an actor on the node that claims its command segment (ADR-106): one bounded mailbox, one message at a time, in-memory state recovered from its snapshot and later events (ADR-110), passivated after `sgc.actors.<aggregate>.passivate-after`. The in-memory state is a derived cache (ADR-52, ADR-100): the save's expected version fences a stale owner after a rebalance, so correctness never rests on the claim alone. `@Aggregate` classes need no change to run as actors.

An instance recovered in the same code version is checked: the steps its code would take now must be the ones its stream recorded; a step that differs parks the instance as a dead letter (ADR-116) instead of letting it fork its history (maintainer, 2026-12-11, T2).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-162: Every process step runs at least once and takes effect once
`dsn~process-steps-run-at-least-once-and-take-effect-once~1`

A process manager (ADR-101) gives the guarantees of a BPMN engine without one: the diagram is the specification checked
at build time, and the generated code runs it.

* **Where the process is:** each step of the diagram records `StepStarted`, `StepCompleted`, or `StepFailed` with the
  diagram's step ID in the process's own stream, so its state is a replay of these events.
* **Nothing lost:** handling an event, recording the step's event, and sending its command are one transaction through
  the outbox (ADR-78).
* **At least once:** a step that waits for an answer schedules a deadline (ADR-112); when it fires, the retry policy
  sends the same command again (ADR-115), and after the last attempt the step is a dead letter that a person or a rule
  decides (ADR-116).
* **Once in effect:** a step's command and any outside effect carry an idempotency key derived from the process ID, the
  step ID, and the loop iteration, never a random one, so a resend after a crash or a timeout returns the first result
  (ADR-117); a compensation is a step of its own with its own key.
* **Joins:** a parallel join records the branches completed and fires once; a repeated completion is dropped by its
  processed mark.
* **Nothing stuck:** an open step past its deadline is reported by the reconciliation (ADR-118); a replay sends no
  command again (ADR-102).

`ProcessStepArchitectureTest` (ADR-46) checks that every task of each process diagram has its step handler in the
generated `<Process>Base` (ADR-82), its completion event, a deadline with a retry policy or an explicit "no wait", and
its compensation where the diagram has one. Each process has four failure tests: every event delivered twice, a crash
between the commit and the outbox's send, a timeout retried until it becomes a dead letter, and a replay that sends
nothing (maintainer, 2026-12-08).

Considered alternatives:

1. A BPMN engine, or an interpreter of BPMN XML: a second runtime with its own state beside the event-sourced one, and
   processes that are no longer plain, debuggable Java.
2. Random idempotency keys per send: a resend after a crash would be a new command, and a step could take effect twice.

* **Give up in time:** a step has an overall budget across all its attempts (`give-up-after`), after which it is a dead
  letter or, before the pivot, a cancelling error (ADR-175); a long step records `StepProgressed(checkpoint)` and its
  next attempt resumes from that checkpoint (maintainer, 2026-12-11, T4).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-170: A process manager describes any business process as events
`dsn~process-managers-describe-any-business-process~1`

A process manager (ADR-101) is how a client describes a business process in event sourcing, more dynamic than a saga's
fixed sequence: a start event creates its instance, an end event closes it, and between them its diagram (ADR-45,
ADR-46) has steps, conditional branches (exclusive, inclusive, and parallel gateways), content-based routers that choose
the next step from the message's fields, and sub-processes, each with its own stream. The composer generates the
routing from the diagram at build time (ADR-162); a condition is a Java predicate on the message, so the route is
decided at run time by the content, once: the chosen branch or route is recorded as an event (`BranchChosen`,
`RouteChosen`) with its reason, and a replay reads that event and never evaluates the condition again, so a changed
predicate, changed data, or the clock cannot send a replay down another path. `ProcessStarted` records the version of
the process's definition, and a new version upgrades or re-runs a running instance by rewind and replay (ADR-174). The instance's state is only its events, so every process can be traveled back in
time and replayed, and every step runs at least once and takes effect once (ADR-162). The further integration patterns
(splitter, aggregator, recipient list, filter, resequencer, enricher, wire tap, timer events, compensation) come with
`apply-integration-patterns-in-process-managers` (maintainer, 2026-12-08).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-174: A new process version moves running instances back to their nearest checkpoint and replays them
`dsn~process-definitions-evolve-by-replayed-upgrades~1`

When a process definition (ADR-170) changes, every running instance is brought to the new version the event-sourcing
way, in one release, so no long-running instance holds a release back and no change has to be split: each instance moves
back in time to its nearest checkpoint and is replayed from there in the new version, so its current history is the one
the new version would have written. Nothing is removed or rewritten: the append-only log (ADR-76, ADR-179) keeps every
event of both versions, and the rewind is itself an appended event, as a correction is (ADR-74) (maintainer, 2026-12-08
and 2026-12-09).

* **Only an internal history is rewound:** this applies to a process whose steps are all events of the application's
  own aggregates. A step whose effect leaves the database (a payment, an e-mail, a carrier's booking) cannot be
  rewound; its undoing is a compensation (ADR-175), and a version change of such a process is
  `compensate-the-effects-of-a-process-update` (OS-3).
* **The rewind is a bitemporal correction:** `ProcessRewound(toPosition, checkpoint, toVersion)` is appended to the
  instance's stream, with the transaction time of the activation. It names the position of the nearest state
  checkpoint (ADR-110) before the old version's first step. From that transaction time on, the old version's events
  after that position are no longer current, exactly as a corrected event is not (ADR-74): the derived history tables
  close their system-time period at the rewind's transaction time, as SQL:2011 system-versioned tables do, and the
  generated fold skips them for every query as of a later transaction time. The events stay in the log, unchanged.
* **The replay is appended too:** after the rewind event, the input events after the checkpoint (they are facts) are
  appended again in their original order, with their original valid time and their source pointing at the original
  event, and the new version's steps run on them and append their events, each a step of ADR-162 with an idempotency
  key of instance, rewind, and step; `ProcessReplayed` closes the replay. The current history then reads as if the new
  version had always run: no superseded or skipped step.
* **The two axes answer the two questions:** as of a valid time, under the current transaction time (`replay(id,
  upTo)`, SQL `FOR BUSINESS_TIME AS OF`), "what is the instance's history under the new version"; as of a transaction
  time (`replay(id, asRecordedAt)`, SQL `FOR SYSTEM_TIME AS OF`), "what did the system show at 10:05, before the
  upgrade". A checkpoint holds the state as of its position and the transaction time it was written; one before the
  rewind's position serves both.
* **One release, rewound and replayed:** the new version ships inactive beside the old one; a preview shows, for every
  running instance, its history, the checkpoint it moves back to, and the steps the new version replays. Once every
  node runs the release, `DefinitionActivated` rewinds and replays every running instance, each audited. An operator
  view counts the instances still in the old version; when it reaches zero, the old definition starts no instance, and
  its appliers stay, so its history still replays as of any transaction time. Expand and contract stays for the contracts between separately
  deployed parts: commands another context must accept first, events and fields other clients read (ADR-73), and
  outside systems.
* **Guarantees:** one instance handles one thing at a time (ADR-111), and an event that arrives during its replay waits
  in its mailbox. The fold of the whole stream as of now equals a fold of the current events alone from the rewind's checkpoint,
  and both equal a run of the new version on the same inputs (ADR-95, ADR-110).

Considered alternatives:

1. Draining each old version until no instance runs it: one long-running order would hold every later change back.
2. Only non-breaking versions, with every breaking change split into an expanding and a contracting version: safe, but
   every change pays two releases and a wait, which rewinding and replaying every instance makes unnecessary.
3. Replaying in the new version without rewinding, keeping what the old version did and marking its steps superseded or
   skipped: no step is redone, but every instance keeps a mixed history of two versions, which no replay of the new
   version alone reproduces (the plan until 2026-12-09).
5. Removing or rewriting the old version's events: a clean log, but it breaks the append-only log (ADR-76), the audit,
   and every travel back to before the upgrade.
4. Rewinding to the first event instead of the nearest checkpoint: the same result, but a replay of every event of a
   long history; checkpoints make it a replay of the events after the checkpoint only.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-175: A business process handles failures by cancellation with compensations, in its own event-sourced terms
`dsn~process-failures-cancel-with-compensations~1`

A business process (ADR-170) declares how it fails, and its failure handling is part of its event-sourced history, in
the terms of our business process domain instead of a saga's (maintainer, 2026-12-09: "cancel the order and revert all
compensatable steps of the order, using a reverter").

* **Step kinds**, declared per step in the process definition: a **compensatable step** has a **compensation**, a step of
  its own that undoes its effect (an inverse command such as `ReleaseStock`, a reversing event such as a credit note, or
  a compensating transaction with an outside system such as voiding a payment authorization); the **pivot step** is the
  point of no return, after which the process only goes forward; a **retryable step** after the pivot is retried until
  it succeeds or becomes a dead letter.
* **Errors:** a **cancelling error** is a business failure the definition names (a declined payment, a rejected fraud
  check, missing stock); a technical error is retried by the step's retry policy (ADR-115) and never cancels by itself;
  a customer's or operator's cancel command before the pivot acts like a cancelling error.
* **Cancellation:** a cancelling error before the pivot records `ProcessCancelling(reason)`, then runs the compensation
  of every completed compensatable step once, in reverse order, each recorded (`StepCompensated`), and ends with
  `ProcessCancelled`; the process's aggregate records its own cancellation (`OrderCancelled`). After the pivot, a failure
  is recovered forward or becomes a dead letter for a person (ADR-116).
* **Guarantees:** every compensation is a step of ADR-162 and ADR-171, at least once and once in effect, with a key
  derived from the process, the step, and the cancellation; a failed compensation is retried by its policy and then
  becomes a dead letter, with the process visible in `cancelling`; a replay sends no compensation again (ADR-102), and a
  travel back in time shows the process before, during, and after its cancellation (ADR-95).
* The composer checks the definition at build time: every compensatable step names its compensation, a process has at
  most one pivot, and no compensatable step follows it.

Considered alternatives:

1. Compensation only where a diagram draws one (`coordinate-aggregates-with-process-managers-that-are-safe-to-replay`):
   enough for one undo, but no rule for the order of undoing, the point of no return, or which error cancels.
2. A saga library with its own vocabulary and storage: its state would not be events of the process, and its terms
   would differ from the domain model's.

* **Abort:** an operator's `AbortProcess(reason)` ends a process at once, without compensations, recorded and audited,
  for a process that cannot be compensated any more (maintainer, 2026-12-11, T11).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-176: Generated repositories extend one hand-written runtime repository
`dsn~generated-repositories-extend-a-runtime-repository~1`

A generated `<Aggregate>Repository` extends `EventSourcedRepository<A, ID>` of `sgc-client`, which holds what every
repository does the same way: the JDBC connection and transaction of a save (ADR-43), the JSON of payloads, the check of
the expected version against the stream table (ADR-70), the idempotency key, and the replay of a load. The generated
class supplies only what differs per aggregate: the database plugin's statements for its tables (`SqlDialect`), the
mapping of its events' payloads, and the calls of its event-sourcing handlers. So no generated repository repeats the
runtime code (ADR-2), and a fix of the runtime reaches every application with a new `sgc-client` (maintainer,
2026-12-09).

Considered alternatives:

1. Generating the whole repository per aggregate: no runtime library, but the same JDBC and JSON code in every
   generated class, and a fix needs every application to rebuild.
2. A reflective repository without generated code: no build step, but no compile-time check of the mapping and slower
   loads.

Status: proposed

Covers:
- `dsn~build-time-repository-generation~1`

#### ADR-177: One statement router decides every route
`dsn~one-statement-router-decides-every-route~1`

One domain service, `StatementRouterDomainService`, decides the route of every statement (`PASS_THROUGH`, `BUFFER`, `REPLICATE`, or
`REFUSE`) from the modes of the schemas it names and the transaction's write mode (`/* sgc: async */`). Every later path
adds its route to this rule instead of deciding on its own, and a route whose path does not exist yet is refused with an
error code that names the issue adding it (maintainer, 2026-12-09, after the reference project).

Considered alternatives:

1. Each path decides for itself whether a statement is its own: simpler at first, but two paths can both claim a
   statement, or neither, and every new path changes the others.

Status: draft

Covers:
- `constr~predictable-public-api~1`

Needs: dsn, impl, utest

#### ADR-178: The PostgreSQL plugin's own ANTLR grammar analyzes statements behind a database-neutral port
`dsn~postgresql-grammar-behind-a-statement-analyzer~1`

Each database plugin analyzes the statements of its dialect with its own ANTLR grammar, behind the port
`StatementAnalyzer` of `sgc-database-spi`, which answers the schemas and tables a statement names. The grammar covers the
forms the gateway acts on and grows issue by issue, the extension statements of ADR-66 included; a statement outside it is `UNRECOGNIZED` and passes through, so the
analysis is conservative by construction (maintainer, 2026-12-09, after the reference project's grammar).

Considered alternatives:

1. A complete third-party PostgreSQL grammar: wider at once, but thousands of rules nobody here reviewed, and a large,
   slow generated parser.
2. A library parser or PostgreSQL's own parser in C: less work or exact syntax, but no extension statements in the same
   grammar, or a native library per platform.

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: impl, utest, dsn


#### ADR-179: Event history in two tiers, both in object storage, as time-series databases keep it: Kafka-style batch objects for the hot tail, Apache Iceberg for the cold
`dsn~event-history-in-object-storage~1`

Every composer aggregate, the application's and the gateway's own, keeps one append-only event history in the layout
established by time-series databases (for example InfluxDB 3: a write buffer for the leading edge, day partitions
persisted as sorted, compressed Apache Parquet files in object storage, a catalog in a PostgreSQL-compatible database,
and a compactor), each part where it is fastest (maintainer, 2026-12-09: "event history should be in S3-compatible
storage and checkpoints + current state in postgresql"; "use the established patterns of the time-series database,
dont reinvent the wheel"; 2026-12-13: "we must use posrtgresql for checkpoints and current state, but not for
append-only logs!"):

| Part | Where | Why |
|---|---|---|
| Appending a save's events, the leading edge | object storage: the aggregate's log, one immutable batch object per flush of an instance (ADR-204) | PostgreSQL carries no append; throughput grows with the instances; the conditional create and the Raft leader's expected-version check keep it exact |
| Current state, bitemporal history, checkpoints (ADR-110) | PostgreSQL, applied from the log with the position it reached (ADR-71) | read on every load and query; small and indexed; a load is the latest checkpoint and the state as applied, then the log after it |
| Days older than the hot window | an Apache Iceberg table per aggregate in object storage (ADR-155: SeaweedFS locally and in tests, S3 on AWS), partitioned by day and by a bucket of the stream key, its data files Parquet sorted by stream and position | one Iceberg commit per day instead of many small objects; cheap to keep forever; readable by Flink, Trino, Spark, DuckDB, and every Iceberg reader (ADR-154) |
| Which object holds which events | the Raft group's entries (position range, object key, checksum, ADR-196) for the hot tail; Iceberg's JDBC catalog in PostgreSQL and its manifests with their column statistics for the cold tier | a read finds its objects without listing the bucket |
| Deep travels back in time, rebuilds, analytics | the nearest checkpoint, then an Iceberg scan filtered by stream and position, then the hot batch objects | large sequential reads of object storage |

* **Compacting moves, never rewrites:** a leader-only job (`run-scheduled-jobs-on-the-leader-only`) compacts a day of
  batch objects once it is older than the hot window and applied: first a checkpoint for every stream whose latest
  checkpoint is older than that day, so no load reads the cold tier; then one Iceberg append of the day's events,
  sorted by stream and position, its checksum chained to the previous append's (ADR-80) in the snapshot's summary; only
  then are the day's batch objects removed. No event is changed (ADR-76); a crash between the steps is finished by the
  next run.
* **Iceberg maintains the cold tier:** its built-in actions rewrite small data files, expire old snapshots, and remove
  orphan files after a grace period, so a replay reading an older snapshot finishes; nothing of this is our own code.
* **One history:** the batch objects and the files are one log: positions and checksums continue across them, and a
  reader of a range merges both. Every event is bitemporal: its valid time (business time) and its transaction time
  (recorded time); corrections (ADR-74) and process upgrades (ADR-174) are appended facts with a later transaction time.
* **In OS-1** (maintainer, 2026-12-13: "OS-1 phase 3 too"): phase 3 writes the hot tail
  (`save-and-load-an-aggregate-with-a-generated-repository`) and keeps every batch object; the Iceberg tier comes with
  `keep-each-aggregates-event-history-in-s3-compatible-object-storage` in OS-2 and changes no API, query, or data model.
* **PostgreSQL can be rebuilt** from the log alone; the hot window is a setting (default 7 days) so that running
  processes, their rewinds, and their replays read batch objects, not Iceberg scans.

Considered alternatives:

1. Everything in PostgreSQL (the plan until 2026-12-09): the whole history in the most expensive storage, competing
   with the state for the database.
2. A hot tail in PostgreSQL's time-partitioned event table (this decision from 2026-12-09 to 2026-12-13): a commit
   per save, and the events' WAL, indexes, and vacuum on the primary, which saturates long before a million events a
   second; rejected by the maintainer on 2026-12-13.
3. Every save as its own object: about 4 ms and one billed request per save (`doc/experiments/object-storage-appends.md`).
4. A format, catalog, and compactor of our own for the cold tier: no analytics engine reads it, and it reinvents what
   Iceberg provides.
5. DuckLake (Parquet with a SQL catalog): simpler, but Java reaches it only through the embedded DuckDB engine, and
   fewer engines read it.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-180: A synchronous transaction is never combined with another; only asynchronous transactions are grouped
`dsn~synchronous-transaction-applied-alone~1`

A synchronous transaction commits in a database transaction of its own, in the client's own session with the database's
own answer, never together with another synchronous or an asynchronous transaction; only asynchronous transactions of a
buffered schema are grouped, many in one database transaction (ADR-149). Order holds within a session: a synchronous
statement after asynchronous ones of the same session waits for their apply first (maintainer, 2026-12-09: "confirm all", after the reference project).

Not combined does not mean wasteful: no thread or connection is held while a client waits for an apply (virtual
threads); the applies of asynchronous batches run on a small pool of apply sessions per reference database, separate
from the clients' own sessions and from the configuration database's pool; a bounded wait for a session turns overload
into a retryable refusal, never an unbounded queue; the pool sizes follow measurements.

Rationale: a synchronous client expects PostgreSQL's behavior: its commit is one commit, answered with PostgreSQL's own
error for exactly its transaction. In a shared commit one failing statement would roll back the others, and the latency
would depend on a batching period and on other clients' work.

Considered and rejected: group commit of synchronous transactions with a savepoint each (the previous draft of this
decision): it combines transactions the maintainer wants kept apart and makes one client's latency depend on others.

The session's instance waits for its own asynchronous writes without polling and without a commit of its own: the
applied position that the leader's applier records in the instance group reaches every instance, and applying it wakes
the waiting session, so the session's instance and the applier may be different instances. A read waits too, so a
session reads its own writes; the wait is bounded by `sgc.gateway.buffer.read-your-writes-timeout` (5 s), after which a
read runs with `W-SGC-120` and a synchronous statement is refused with `E-SGC-121` (GH-80, maintainer, 2026-12-17).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~horizontal-scalability~1`

#### ADR-163: Security requirements and threats are a traced assessment of nine documents
`dsn~security-assessment-documents~1`

The security assessment is nine documents in `doc/design/security/`, one per area, linked from
`doc/design/security_considerations.md` (maintainer, 2026-12-08). Each answers `Yes.` or `No.` with the reason, then has
`## Main Threats` (each a `### <Threat>` heading with its `thrt~` ID, one sentence, its threat-model row, `Status`,
`Covers` with what it endangers, and `Needs: dsn`), `## Required Controls`, `## Mitigations` (a table of each threat and its decisions), and
`## Residual Risk and Open Threats`. A threat without a decision yet is an open threat with its backlog slug, not a
`thrt~` item. `doc/design/security/threat_model.md` is the table of what each compromise can reach.
`SecurityAssessmentArchitectureTest` checks the answers, the sections, `Needs: dsn`, the mitigation tables, and that
threats are defined nowhere else; the trace checks that every threat is covered by a decision.

Status: draft

Needs: utest, dsn

Covers:
- `constr~every-change-is-security-assessed~1`

#### ADR-164: Token logins need a database-only scope
`dsn~database-only-scope-for-token-logins~1`

`pg_hba.conf`'s `oauth` line requires the scope `sgc-database`, which the realm grants only to clients that may log in
to the database, because the chosen validator does not check a token's audience (`probe-postgresqls-openid-login`,
maintainer, 2026-12-08). A token without the scope is refused.

Status: proposed

Covers:
- `thrt~a-token-issued-for-another-purpose-logs-in~1`

#### ADR-205: The identity provider plugin tells a refresh token from an access token
`dsn~identity-provider-classifies-a-token~1`

A password that logs in as a token role is an access token or a refresh token. Only the identity provider knows its
own tokens, so its plugin classifies the password through the identity SPI, from the unverified token type (for
Keycloak, `typ` `Bearer` against `Refresh` or `Offline`); the provider verifies the token when the gateway uses it. The
core needs no marker and no setting, and stays provider-neutral (maintainer, 2026-12-14, `log-in-with-a-refresh-token`).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~database-neutral-core~1`

#### ADR-206: The gateway reads a reference's structures with a catalog login that has no data rights
`dsn~catalog-login-without-data-rights~1`

The intake checks need the tables, columns, and functions of a reference database before any client connection exists.
The DBA provides one login per reference with `CONNECT` only: PostgreSQL's catalog is readable without data grants, so
the login can read structures and no row. The gateway reads its password through a secret reference (ADR-137) and acts
for no client with it (maintainer, 2026-12-14, `check-buffered-writes-against-cached-structures-at-intake`). A reference
without a catalog login, or whose catalog login fails, passes every write with the warning `W-SGC-90`.

Considered alternatives:

1. The client's own session: asynchronous intake opens no database connection (ADR-149).
2. The gateway's configuration login: it reaches the configuration database, not the reference.

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~gateway-acts-for-no-one~1`
- `thrt~a-compromised-gateway-takes-the-secrets-it-holds~1`

#### ADR-207: A statement nested beyond a limit is refused before it is parsed
`dsn~statement-nesting-limit-before-parsing~1`

A scan of a statement's tokens counts its nesting (brackets and `CASE ... END`) without recursion, and a statement
deeper than `sgc.gateway.intake.max-expression-depth` is refused before the parser runs, with SQLSTATE `54001`, so no
statement can overflow the parser's stack on a protocol thread. The default is measured against the configured stack,
minus a margin (maintainer, 2026-12-14, after the reference project): the PostgreSQL grammar parses about 1200 nested
brackets on a platform thread with the default 1 MB stack, 2450 nested function calls, and 3900 `CASE` levels, so the
default of 200 leaves a sixfold margin for the frames of the caller.

Status: draft

Needs: impl, utest

Covers:
- `thrt~a-client-exhausts-the-gateways-resources~1`

#### ADR-208: Intake refuses only what the database certainly refuses
`dsn~intake-refuses-only-what-the-database-certainly-refuses~1`

An intake check refuses a statement only when the database would certainly refuse it, with the database's own SQLSTATE;
a statement the analysis cannot resolve (an unknown construct, a scope it does not model, a search path it does not
know) passes, and the database decides at apply. A name the cached structures do not know is looked up again in the
catalog before it is refused (maintainer, 2026-12-14, after the reference project).

Status: draft

Needs: dsn, impl, utest, itest

Covers:
- `dsn~postgresql-grammar-behind-a-statement-analyzer~1`

#### ADR-209: The analysis of a statement is cached by its text and stays within a time budget
`dsn~bounded-statement-analysis~1`

Intake parses each statement text once: the analysis, which depends on the text alone, is cached per instance by the
exact text, bounded by `sgc.gateway.intake.analysis-cache-size`, and a statement longer than
`sgc.gateway.intake.analysis-cache-max-statement-length` is parsed every time and never kept. The checks against the
structures and the literal values run on every statement. The analysis stays within p99 1 ms for a cached text and 5 ms
for a new 10 KB statement, measured by a JMH benchmark run on demand, never in CI (maintainer, 2026-12-14, after the
reference project). `StatementAnalysisBenchmarkTest`, tagged `Benchmark`, measured p99 0.1 µs and 1.6 ms on a developer
machine (2026-12-14).

Status: draft

Covers:
- `dsn~intake-refuses-only-what-the-database-certainly-refuses~1`
- `thrt~a-client-exhausts-the-gateways-resources~1`

Needs: impl, utest


#### ADR-210: A batched apply isolates a failing transaction by its statement and a savepoint
`dsn~batched-apply-isolates-a-failing-transaction~1`

An apply that commits several log transactions in one database transaction runs their statements in position order and
knows which transaction each statement belongs to, so a failing statement names its transaction; the batch is never
halved to find it (no bisection, no retry setting). On PostgreSQL a failed statement aborts the whole database
transaction, so each member runs in a `SAVEPOINT` of its own: a data error rolls back to the member's savepoint, the
members before it commit with no repeat, and a batch never commits part of a log transaction. A conflict (`40001`,
`40P01`) at member `k` costs only `k` and the ones after it: the members before `k` commit, and the next run starts at
`k`, the target is not halted, and the conflict is counted; a conflict at the first member, a failed commit, or a lost
connection retries the whole batch, since no statement names a member. The applied position is one number, written
once per batch in the batch's commit with the fence check of the leader's term, and it moves to the last committed
member. The batch limits are settings with defaults (transactions, statements, bytes), and every batch is measured
(transactions, statements, bytes, changed rows, duration, commit time, outcome `committed`, `partly_committed`,
`rolled_back`) to tune them; the measurements refuse nothing. What PostgreSQL and pgjdbc do with a failed statement, a
failed JDBC batch (its update counts), and a conflict after a savepoint is probed first, and each probe stays as an
asserting regression test that names this ADR (maintainer, 2026-12-14, after the reference project's batched apply;
`buffer-asynchronous-writes-of-a-schema-in-the-gateway`, `batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction`).

Every commit records what each of its transactions did: its row count per statement, or a dead letter's SQLSTATE, with
its position, transaction ID, and idempotency key, never a bound value or the database's message. The apply schema's
`apply_batch` keeps these outcomes and the number of statements that changed no row in the batch's commit, and the
leader's `buffered-write-applied` entry, the one entry per commit that wakes nothing and counts for no lag, carries the
outcomes of every commit after the applied position the instance group knows, so a failed proposal or a leader that
stopped after its commit loses none. Every peer records each outcome once, whatever entry carries it and in whatever
order, and keeps those of the last 100,000 transactions in its state and snapshot. An applied transaction with a
statement that changed no row, a signal of a lost update, is logged with `W-SGC-132` and counted by
`sgc.gateway.apply.unchanged-writes`; it is never refused (`record-asynchronous-writes-that-changed-no-row`;
maintainer, 2026-12-17 and 2026-12-18: "confirm all", after the reference project's outcome entries).

Status: draft

Needs: impl, utest, itest

Covers:
- `req~apply-buffered-writes-in-batches~2`
- `req~apply-each-transaction-exactly-once~1`

#### ADR-211: A commit in the write log wakes the apply in memory; the period stays the fallback
`dsn~wake-the-apply-by-an-in-memory-commit-signal~1`

The instance group's state machine signals each newly committed position of a schema's write log, in memory, to the
leader's applier, so a buffered write is applied soon after its commit instead of at the next period. The signal is
lossy and coalescing: many commits wake one run, a lost signal costs at most one period, and the apply period stays the
fallback poll, so the applied position in the database stays the only truth. After a run that ended on a conflict, and
for a halted schema, only the period wakes the applier, never a commit, so a conflict or a halt does not turn into a
busy loop. `sgc.gateway.buffer.apply.max-delay` (default `0ms`) lets a commit wait to gather more transactions into
one batch. The signal is never a persisted event, and the apply's lag (positions and age) is a metric per schema
(maintainer, 2026-12-15, after the reference project's commit-triggered apply). The signal never waits for a lock of the
job's runner, because a run's heartbeat waits for the instance group's apply thread that sends it (measured
2026-12-16: a blocking wake stalled 200 asynchronous deposits for 162 s instead of 2.7 s). Measured with the acceptance
scenario of 200 deposits: the last deposit was applied 2.4 s after its answer at a period of 1 s, and 6.2 s after it
at a period of 60 s, where the period alone would wait up to 60 s.

Status: draft

Needs: impl, utest

Covers:
- `req~apply-buffered-writes-in-batches~2`
#### ADR-165: Every commit is scanned for secrets
`dsn~secret-scan-of-every-commit~1`

The pre-commit hook scans the staged changes with gitleaks, and `scripts/local-ci.sh` scans the branch's own commits
before a merge; a finding stops the commit or the merge. A false positive is recorded in `.gitleaksignore` only with
the maintainer's confirmation and its reason (maintainer, 2026-12-08). `SecretScanArchitectureTest` checks that the
hook and the pre-merge step run the scan, and that every ignored finding has its reason.

Status: draft

Needs: utest

Covers:
- `thrt~a-secret-is-committed-to-the-repository~1`
- `constr~no-secrets-in-the-repository~1`

#### ADR-166: Every trace item traces upward and carries its evidence
`dsn~every-decision-and-threat-traces-upward~1`

No decision and no threat is created out of nowhere (maintainer, 2026-12-08). The rules, each with its own test
method in `TraceRulesArchitectureTest` unless named otherwise:

| Rule | Enforced by |
|---|---|
| Every decision covers at least one requirement, constraint, threat, or broader ADR it serves, from the start, even while proposed | `everyDecisionCoversWhatItServes` |
| Every threat covers the security requirement, constraint, or ADR it endangers, and needs a decision (`Needs: dsn`) | `everyThreatCoversWhatItEndangersAndNeedsADecision`, with ADR-163 |
| A constraint is a root item: it covers nothing and needs a decision | `everyConstraintIsARootThatNeedsADecision` |
| A covered item lists the covering type (`dsn`, `thrt`) in its `Needs`, also a proposed ADR | `everyCoveredItemListsTheCoveringType`, and the trace's unwanted-coverage check |
| A draft or approved ADR needs at least one of `utest` or `itest`; a proposed ADR has no evidence needs | `aDraftOrApprovedDecisionNeedsATestTypeAndAProposedOneNoEvidence` |
| `impl` only where production code carries the decision, next to the narrowest method that does, never as a placeholder; a rule ArchUnit enforces across all code needs only `utest` | the trace fails on an `impl` need without its tag; no test can tell a real carrier from a placeholder, so placing the tag is the review "Evidence of an ADR" in `enforce-architecture-rules` |
| No chain of ADRs covering ADRs forms a cycle; the broad ADRs at the top cover a requirement or a constraint | `noChainOfDecisionsFormsACycle`, and the trace |
| A requirement is proven by its scenarios; code and test tags never point at a `req~` | `noCodeOrTestTagPointsAtARequirement` |
| Every ADR and constraint has a stable ID and a status, and a draft one names its evidence | `DesignRecordsArchitectureTest` |

The requirement folders are ADR-9's, the security assessment ADR-163's, and the secret scan ADR-165's, each with its
own test. `AGENTS.md`, the developer guide, and the skills refer to these ADRs instead of restating the rules.

Status: draft

Needs: utest

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-167: Every OWASP category is mapped to its assessment area
`dsn~owasp-categories-mapped-to-the-assessment~1`

Every category of the OWASP Top 10 (2021) and of the OWASP API Security Top 10 (2023) is a row of the OWASP review in
`doc/design/security_considerations.md`: the assessment area that answers it, its threats, and its open threats with
the backlog issue that owns them, or the reason it does not apply (maintainer, 2026-12-08). It refines the security
assessment. `OwaspMappingArchitectureTest` checks that every category has its row, that its area exists, that every
threat it names is defined in an assessment document, and that every open threat names an existing backlog issue.

Status: draft

Needs: utest

Covers:
- `dsn~security-assessment-documents~1`

#### ADR-168: A security finding becomes a threat with its decision
`dsn~security-findings-become-threats~1`

A finding of gitleaks, Grype, SonarQube (an issue or a hotspot), zizmor, or a ZAP scan that the maintainer does not
confirm as a false positive is a security concern, not only a fix (maintainer, 2026-12-08). It becomes a threat named
after what goes wrong, in its assessment area, with the decision that fixes or mitigates it in that area's mitigations
table, and a security requirement with scenarios when a client can observe it. A fix that comes later makes it an open
threat naming the backlog issue; an accepted risk needs the maintainer's confirmation; the commit that fixes a finding
names its threat. No test sees a finding, so the rule is kept by the security audit of `merge-current-pr` (step 2),
and the ADR stays proposed.

Status: proposed

Covers:
- `dsn~security-assessment-documents~1`

#### ADR-169: The gateway ends a token session when its token can no longer be renewed
`dsn~gateway-ends-token-sessions~1`

PostgreSQL checks a token only at login (`probe-postgresqls-openid-login`), so the gateway ends a token session itself
when its token expires without renewal, and when the admission check refuses the client or the person; the client sees
an error code whose mitigation says to log in again (maintainer, 2026-12-08). A forwarded token's session ends at its
expiry (`E-SGC-35`, SQLSTATE `08006`); a client-secret session's token is renewed before it expires, and its session ends
when the realm refuses the renewal (`E-SGC-36`) (G1, maintainer, 2026-12-10). The admission check that ends a session of a
refused client or person comes with the admission check itself (G2,
`authorize-clients-with-keycloak-roles-and-postgresql-grants`).

Status: draft

Covers:
- `thrt~a-token-session-outlives-its-token~1`

Needs: impl, utest, itest

#### ADR-112: Deadlines are events of the aggregate's own stream
`dsn~durable-deadlines~1`

`AggregateLifecycle.scheduleDeadline(name, at, payload)` and `cancelDeadline(name)` record `DeadlineScheduled` and `DeadlineCancelled`; a consumer group (ADR-103) sends due deadlines to the owning actor, which calls its `@DeadlineHandler(name)` and records `DeadlineFired`; the deadline ID makes a repeated delivery harmless, so a deadline fires once in effect even across node loss.

Tests advance a controllable clock (`advanceTime(P31D)`) that fires the deadlines then due through the same consumer group, so month-end work is tested in milliseconds (maintainer, 2026-12-11, T7).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-113: Actors are supervised and apply backpressure
`dsn~actor-supervision-and-backpressure~1`

An unexpected failure of a handler restarts the actor from its events and retries the message with exponential backoff, up to `sgc.actors.<aggregate>.max-restarts`; then the message becomes a dead letter (ADR-95). A full mailbox (`sgc.actors.<aggregate>.mailbox-capacity`) refuses a message at once with a warning code and a mitigation, instead of letting latency grow.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-114: Messages between actors are delivered at least once and applied once
`dsn~actor-messages-at-least-once~1`

A command that an actor sends to another (a process manager to an account) is recorded in the sender's outbox in the transaction of its own event (ADR-78), with a message ID; the receiver records the IDs it applied in its idempotency table and skips a repeat, so a crash between send and receipt loses nothing and doubles nothing.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-115: Consumer groups retry by policy, then route to a dead-letter channel in stream order
`dsn~retry-policies-and-dead-letter-channels~1`

`sgc.consumer-groups.<group>.retry.max-attempts`, `.retry.backoff` (initial, multiplier, maximum, jitter), `.retry.retryable` (error codes, SQL states, or exception types), and `.dead-letter.channel`, overridable by `@RetryPolicy` on a handler class. Only an error configured as retryable is retried; by default the transient ones are (a serialization failure `40001`, a deadlock `40P01`, a lost connection), and every other error goes to the dead-letter channel at once (maintainer, 2026-12-08: "dead-letter after configured number of retries (only for special configured errors)"). After the last attempt the event becomes a `DeadLetter` aggregate (ADR-95) in the group's channel; the later events of the same stream wait behind it for that group (sequencing by stream), other streams go on. The gateway's channel deliveries and its own handlers follow the same policy.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-171: A handler's effects, its processed mark, and the events it sends commit together
`dsn~handler-effects-and-sent-events-commit-together~1`

Every event handler runs in one database transaction that holds its database effects, its processed mark (ADR-117), and
every event it sends through the `EventNotifier` API, written to the outbox (ADR-78); either all of them commit or none
does, and a failed handler leaves nothing behind and is delivered again (at least once), then retried or dead-lettered
by its policy (ADR-115). The framework gives every handler this guarantee without configuration; a process manager's
step is such a handler (ADR-101, ADR-162) (maintainer, 2026-12-08: "all events, which are sent during this transaction,
using event notifier api, must be transactional (all or nothing)").

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-116: Decisions on dead letters are repeatable, idempotent commands
`dsn~repeatable-dead-letter-decisions~1`

`RetryDeadLetter`, `SkipDeadLetter(reason)`, `RouteDeadLetter(handler)`, and `RetryDeadLetters(group, upTo)`, which retries a group's parked dead letters up to a time in stream order, one decision per dead letter (maintainer, 2026-12-11, E7), carry a decision ID and the deciding person or rule; the dead letter applies a decision ID once and may receive any number of decisions over its life (a retry that fails returns it to parked with the new attempts). Rules can decide automatically (`sgc.consumer-groups.<group>.dead-letter.auto-retry-after`).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-117: Idempotency is a rule of the framework, from producer to handler
`dsn~framework-enforced-idempotency~1`

Producers: every generated save, `CommandGateway` command, JDBC message, and event-sourcing message carries an idempotency key, honored by the idempotency table in the save's transaction (ADR-70), so a resend returns the first result. Handlers: `@EventHandler(effect = DATABASE)`, the default, writes its processed mark `(group, handler, event_id)` in the same transaction as its effects; `effect = OUTSIDE` must take an `IdempotencyKey` parameter derived from the event ID and the handler. The composer refuses a handler that calls out without declaring it, by an error code.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-118: Every event of every consumer group is accounted for
`dsn~every-event-accounted-for~1`

A reconciliation per group (on demand and by a leader-only job) compares the events up to the visibility horizon (ADR-104) with processed marks, recorded skips, and dead letters, and reports unaccounted events as a metric and in health with an error code, and likewise every process step whose deadline has passed while it is still open (ADR-162); lag and dead letters per group and segment are metrics. Standby nodes join the claims (ADR-87) and take over expired ones, so redundancy is one more node, not a configuration.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-119: Actors use only the product's own annotations and runtime
`dsn~own-actor-annotations-and-runtime~1`

`@EventSourcedActor(name, key)`, `@ActorMessageHandler`, and `@ActorSettings(mailboxCapacity, passivateAfter, maxRestarts)` in `sgc-model`; `@Aggregate` and `@ProcessManager` classes are actors by default. The actor host lives in `sgc-client`, and the gateway uses it as its own client (ADR-95). No third-party actor or event-sourcing framework is a dependency: the enforcer keeps an allowlist of runtime dependencies.

Status: proposed

Covers:
- `constr~predictable-public-api~1`

#### ADR-123: The composer writes each context's Event API as an AsyncAPI document
`dsn~event-api-generated-per-context~1`

From the annotations, the composer writes each context's channels, message types, payload schemas, versions, and record sources as an AsyncAPI document beside the domain schema; a build check compares it with the committed document and refuses a change that is not additive (ADR-73). `doc/design/event_api.md` lists the gateway's own slice and links the generated documents.

Status: proposed

Covers:
- `constr~no-breaking-change~1`

#### ADR-125: Published messages are thin projections of the internal events
`dsn~published-messages-are-thin-projections~1`

An internal event is the full fact that replay needs. A message published on a channel carries its type, the aggregate ID and version, the record source (ADR-90), the idempotency key, and small values only; larger data is read by reference through the typed views or an as-of query (claim check). A composer check refuses a published message that exposes a field the context did not declare as published.

Status: proposed

Covers:
- `constr~contexts-work-as-microservices~1`

#### ADR-128: Each context publishes a versioned SQL schema of views as its analytical output port
`dsn~published-sql-schema-per-context~1`

The composer generates `<context>_published` views over the current, history, typed-event, and point-in-time tables. They show only published fields, with business time and recorded time (ADR-130), and never internal columns such as `partition_no`, hash keys, or hashdiffs. A published view only grows (ADR-73): a build check refuses a removed or changed column. Analysts and other contexts read these views, never the internal tables, which stay free to change.

Status: proposed

Covers:
- `constr~no-breaking-change~1`

#### ADR-130: Every event carries its business time beside its recorded time
`dsn~business-time-and-recorded-time~1`

An event records when it happened in the domain (`occurred_at`, from a field marked `@EventTime`, or the recorded time when none is marked) and when the database recorded it (`recorded_at`, ADR-70). Published views and point-in-time tables answer as of either axis, so "what was Anna's balance on the 1st, as the bank knew it on the 5th" is one query, and a correction (ADR-74) changes what is known without changing when it happened.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

## Access

#### ADR-58: A client logs into the database with its own login, which the gateway forwards
`dsn~forwarded-client-login~1`

Every login a client already uses is forwarded, and PostgreSQL authenticates it: SCRAM password logins are relayed end
to end, and OpenID tokens are forwarded with SASL OAUTHBEARER (ADR-61). The gateway has no login of its own for client
sessions and holds no role that can act as a client.

`sgc.gateway.protocol.password-logins` decides what a user and a password mean, one kind per installation (maintainer,
2026-12-07): `postgresql` (default) relays them to PostgreSQL; `client-secret` treats them as an OpenID client ID and
secret, which the gateway exchanges at the authorization server for the client's token (client credentials grant) and
logs into PostgreSQL with. The secret arrives only inside the client's TLS session, which ends at the gateway's
protocol connector (ADR-133); the gateway holds it only in memory to renew the token, never stores or logs it
(ADR-136). A failed login answers as a wrong password does.

Status: draft

Covers:
- `constr~gateway-acts-for-no-one~1`
- `thrt~gateway-acts-with-rights-of-its-own~1`

Needs: impl, utest, itest

#### ADR-59: The DBA provides every database identity
`dsn~dba-provides-identities~1`

Roles, logins, grants, the clients' schemas, their migrations, and the OpenID subject mapping are the DBA's; the gateway
creates no role and no grant, changes no server setting, and needs no superuser. The user guide's page "Set up the
database" lists everything the DBA provides, as SQL blocks; tests do the DBA's part in fixtures of their own, which apply
exactly those blocks through `FreshDatabaseSetup` as a DBA without superuser, with names of their own. A client creates no schema through the gateway: the DBA creates every schema
with its roles and grants, and a declaration only checks and registers it (ADR-173, maintainer, 2026-12-14, replacing
the decision of 2026-12-13 that `CREATE GATEWAY SCHEMA` ran `CREATE SCHEMA` in the client's own session).

Status: draft

Covers:
- `constr~gateway-acts-for-no-one~1`
- `constr~managed-postgresql-supported~1`

Needs: utest, itest

#### ADR-60: Readiness compares the needed grants with the database and never repairs them
`dsn~readiness-checks-grants~1`

An instance reports each missing role or grant and stays not ready; it never grants.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

#### ADR-61: OpenID Connect is a pluggable option, with Keycloak first
`dsn~pluggable-openid-provider~1`

PostgreSQL authorizes; the authorization server issues tokens and admits (maintainer, 2026-12-07). A client's OpenID
token is forwarded to PostgreSQL 18 with SASL OAUTHBEARER, where a validator module checks it and `pg_ident.conf` maps
its subject to the client's role, whose grants decide; a driver without OAUTHBEARER passes the token as its password,
and the gateway forwards it as OAUTHBEARER. The gateway checks the token's signature, issuer, and expiry as extra proof
that can only refuse, not its audience: the validator checks none, so the scope `sgc-database` admits a token to
the database (ADR-164); it learns the client's role from the session
(`current_user`). `sgc-identity-spi` keeps the provider replaceable; `sgc-identity-keycloak` is the first. Keycloak
also serves what PostgreSQL cannot: the gateway's own identity, the administration API's roles (ADR-148), and the
admission of clients (ADR-145). The REST API runs on Jetty behind Traefik with HTTP/2 (ADR-132, ADR-133) and validates
the same realm's tokens; a token of the REST API is refused on the protocol, since it lacks the scope `sgc-database`. Without an identity plugin, only
forwarded password logins are accepted. The probe `probe-postgresqls-openid-login` chose Percona's
`pg_oidc_validator` (Apache-2.0); PostgreSQL checks a token only at login (`doc/experiments/postgresql-openid-login.md`).
The gateway finds the identity provider with `ServiceLoader` (`IdentityProviderPlugin`), by `sgc.gateway.identity.provider`,
and compiles against `sgc-identity-spi` only; without the plugin or `sgc.gateway.identity.issuer`, readiness reports token
logins as unavailable (`E-SGC-39`) while password logins go on.

Status: draft

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: impl, utest, itest

#### ADR-68: Access is a bounded context of its own
`dsn~access-is-its-own-context~1`

Logins, token validation, subject mapping, and readiness grants live in `access`; other modules ask it through its API.

Status: proposed

Covers:
- `constr~spring-modulith-module-boundaries~1`

#### ADR-131: Personal data is encrypted per person and forgotten by deleting the key
`dsn~personal-data-forgotten-by-key-deletion~1`

Fields marked `@PersonalData` are stored encrypted with a key per data subject, kept in a key store behind a port; the event payload never changes (ADR-76). Forgetting a person deletes the key: the fields read as forgotten in events, state, published views, replicas, and replays, and every other field replays as before (ADR-99). Published views mask personal fields unless the reader's role is granted them (ADR-59).

Status: proposed

Covers:
- `constr~personal-data-can-be-forgotten~1`

#### ADR-145: PostgreSQL authorizes, the DBA grants, and Keycloak admits
`dsn~postgresql-authorizes-keycloak-admits~1`

A client reaches PostgreSQL only while its Keycloak account is enabled and holds `sgc-gateway-client`. A token login is
checked from the token's realm roles at login and at every renewal; a password login is checked before it is relayed,
and each instance checks the accounts of its own open password sessions every `sgc.gateway.protocol.admission-interval`.
Admission can only refuse: a refused login gets the answer of a wrong password, and when Keycloak cannot be asked, a new
password login is refused and open sessions stay open. Once connected, the client's own role, which the DBA creates and
maps to its subject, decides with its grants; the gateway uses no delegation role and no `SET ROLE`, and Keycloak's
roles never grant a right on data. `sgc.gateway.protocol.admission=none` turns the admission off
(`authorize-clients-with-keycloak-roles-and-postgresql-grants`).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~gateway-acts-for-no-one~1`
- `thrt~gateway-acts-with-rights-of-its-own~1`
- `thrt~a-login-refusal-reveals-accounts~1`

#### ADR-146: The grant snapshot is kept in the instance group
`dsn~grant-snapshot-as-events~1`

An asynchronous write is answered before PostgreSQL runs it, and the applier writes with the gateway's apply login,
which acts for no one (ADR-145), so intake decides the write from a snapshot of the grants on its schema. A leader-only
job reads them every `sgc.gateway.authorization.snapshot-interval` (10 s) from PostgreSQL's catalog through the
reference's catalog login, resolved by PostgreSQL's own privilege functions for every role that may use the schema:
`USAGE` on the schema, each column's `SELECT`, `INSERT`, and `UPDATE`, each table's `DELETE`, `USAGE` on the
sequences of column defaults, and whether the role bypasses a table's row-level security. It proposes one
`grant-snapshot` instance-group entry per (reference, schema) only when that schema's grants changed, and one
`grant-snapshot-refreshed` entry per reference with the refresh time; every instance decides from the entries it
applied. A schema without an entry, a snapshot older than `snapshot-max-age` (60 s), and one that does not know the
write's table or columns yet are read at once, and the entry proposed, before the write is decided; when the catalog
cannot be read, the write is refused as "grants not known" (`57P03`, `E-SGC-125`). A write the snapshot refuses for a
missing privilege is decided again from the grants read at once, and fresh grants that allow it are proposed before it
is taken; each instance reads a schema for this at most once per `sgc.gateway.authorization.snapshot-min-interval`
(1 s), a write that comes while such a read runs waits for it, and when the catalog cannot be read the refusal stands
(`42501`, `E-SGC-122`, logged as `W-SGC-129`). A write the snapshot cannot
decide, a `MERGE`, a subquery or common table expression, another relation, a statement the grammar cannot resolve,
a sequence function, or a function of a schema other than `pg_catalog`, is refused with `0A000` and `E-SGC-126`.
The gateway never revokes anything, and PostgreSQL checks the apply login's grants at apply.
(`decide-asynchronous-writes-by-grant-snapshots`; maintainer, 2026-12-14: "confirm all", after the reference project;
2026-12-17: instance-group entries per schema, "confirm all" and "confirm a"; reading at once a snapshot that is too old
or lacks the table, and refusing what the structure checks pass but the snapshot cannot decide, "confirm"; 2026-12-18:
deciding a refusal again by a fresh read, bounded per instance, "confirm all").

Status: draft

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: dsn, impl, utest, itest

#### ADR-147: The access model owns client identities, the gateway owns statement policies
`dsn~gateway-owned-statement-policies~1`

The DBA's access model names each client's role and schemas, and readiness compares it with PostgreSQL without repairing it (ADR-59). What exists only in the gateway, the statement categories a client may submit on a schema and whether it may make mass changes, is set by an administrator, kept as events, and denies by default.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

#### ADR-148: The administration API maps Keycloak realm roles and denies by default
`dsn~keycloak-role-based-access~1`

The REST API is an OAuth2 resource server that maps `SGC_GATEWAY_PRODUCER`, `SGC_GATEWAY_OPERATOR`, `SGC_GATEWAY_SECURITY_ADMIN`, and `SGC_GATEWAY_AUDITOR` to authorities; every endpoint names its role, a producer is the token's `azp`, REST producers send DPoP-bound tokens, and an instance starts and validates with cached keys while Keycloak is down (`secure-the-administration-api-with-keycloak-roles`).

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

#### ADR-182: The gateway holds no long-lived secret that a stolen copy could reuse elsewhere
`dsn~gateway-holds-no-reusable-secret~1`

What a compromised instance can take with it is bounded by what it holds, so the gateway holds as little as works:

* **Client logins:** SCRAM is relayed, so the gateway never sees a password; a password method that sends the password
  itself (`password`, `md5`) is refused for clients through the gateway. A token login forwards the client's own
  short-lived token with the database-only scope (ADR-164), which is useless at any other service. The `client-secret`
  mode of ADR-58, where the gateway sees reusable client secrets, stays opt-in and is documented as the weaker choice.
* **The database's TLS key (ADR-161):** it is needed only where password logins keep channel binding. An installation
  whose clients log in with tokens, or that accepts `channel_binding=disable` with `sslmode=verify-full`, runs the
  connector with the gateway's own certificate and holds no database key at all; where the key is needed, it is read
  from the secret store into memory only, rotated without a restart (`rotate-secrets-and-keys-without-a-restart`), and,
  as a stricter setting, kept in a non-exportable key store (PKCS#11 or a cloud KMS), so that a compromised instance can
  use it only while it runs and never copy it.
* **The gateway's own credentials** (configuration database, Vault): short-lived, from Vault with a lease, and granted
  only on the gateway's own schema.

Performance: SCRAM relay, token forwarding, and an in-memory key cost nothing extra; a non-exportable key adds the key
store's latency to each TLS handshake (not yet measured), which pooled connections pay once per connection, so it is an
operator's setting, not the default.

Considered alternatives:

1. The database's key always at the gateway, as ADR-161 does today: channel binding everywhere, but a stolen key
   impersonates the database to every client, also those that connect directly.
2. Sender-constrained (DPoP) tokens at the database: a stolen token would be useless, but PostgreSQL's validator would
   have to check DPoP proofs; unverified whether `pg_oidc_validator` can.
3. Removing the database's key from the gateway altogether, so that the instance refuses to start with it: rejected
   (maintainer, 2026-12-10). Password clients would have to add `channel_binding=disable` or move to tokens, clients
   whose policy requires channel binding could not log in with a password, and older drivers without a setting to turn
   channel binding off could not log in at all; the option that keeps clients unchanged except for the host stays.

Status: proposed

Covers:
- `thrt~a-compromised-gateway-takes-the-secrets-it-holds~1`

#### ADR-183: The database bounds what a compromised gateway can do with a client's session
`dsn~database-bounds-client-sessions~1`

A compromised instance can send statements of its own into a session a client authenticated, and keep the session open
after the client left. Only controls outside the gateway hold against it, so the DBA's setup of every reference
database, which the user guide prescribes, carries them:

* `pg_hba.conf` admits client roles only from the gateway's hosts and only with SCRAM or OAuth, so a login stolen
  elsewhere fails, and the gateway's hosts cannot log in as the DBA;
* client roles get least privilege, `CONNECTION LIMIT`, and `idle_session_timeout` and `idle_in_transaction_session_timeout`,
  so a session the client abandoned does not live on;
* `pgaudit` records each role's statements on the database, independent of the gateway, and an alert compares the
  database's sessions with the gateway's open-session counter (ADR-181), so a session without a client shows up.

Performance: `pg_hba.conf`, limits, and timeouts cost nothing; `pgaudit` costs write throughput in proportion to what
it logs, so the default logs logins, DDL, and role changes, and statement logging per role is the stricter setting.

Status: proposed

Covers:
- `thrt~a-compromised-gateway-misuses-live-sessions~1`

#### ADR-184: Gateway instances are hardened and can be isolated per tenant
`dsn~hardened-isolated-gateway-instances~1`

A compromise of one instance should neither persist nor spread: instances run as non-root on a read-only root file
system, without a shell, with a seccomp profile, and with a network policy that lets in only Traefik and lets out only
the reference databases, Keycloak, and Vault. As a stricter setting, an operator runs a separate pool of instances per
tenant or per sensitivity class, each with its own Traefik entry point, secrets, and database roles, so that a
compromise reaches one pool's clients only; its cost is the extra instances, not latency.

Status: proposed

Covers:
- `thrt~a-compromised-gateway-takes-the-secrets-it-holds~1`
- `thrt~a-compromised-gateway-misuses-live-sessions~1`

#### ADR-185: The gateway's WebSocket handshake refuses browser origins
`dsn~websocket-handshake-refuses-browser-origins~1`

Database drivers send no `Origin` header, but a browser always does, so a web page a user visits could open the
gateway's WebSocket protocol from inside the user's network. The handshake of `/ws/v1` refuses any request that carries
an `Origin` header unless that origin is listed in `sgc.gateway.ws.allowed-origins` (empty by default); `login` must be
the session's first message, and a message above `sgc.gateway.ws.max-message-size` ends the session. Every refusal
carries an error code and a mitigation (gap review of `serve-the-gateways-database-neutral-protocol-over-websocket`,
maintainer, 2026-12-10).

Status: draft

Covers:
- `thrt~a-web-page-opens-the-gateways-websocket~1`

Needs: impl, utest, itest

#### ADR-186: A WebSocket session slows a fast client down instead of ending it
`dsn~websocket-sessions-slow-a-fast-client-down~1`

A session of `/ws/v1` reads its client's next message only while fewer than 1024 messages and fewer than
`sgc.gateway.ws.max-waiting-size` bytes (4 MiB by default) wait for their answers; otherwise it stops reading, so that
TCP slows the client down, and reads on once answers went out. The memory a session holds is bounded by the waiting
bytes plus one message, not by the number of messages, and a fast client is never cut off for being fast (quality goal
review of `define-and-prove-the-products-quality-goals-on-load-profiles`, goals 11 and C7, maintainer, 2026-12-10:
"confirm all in OS-1"). A `cancel` sent while the session stops reading waits behind the messages before it.

Status: draft

Covers:
- `thrt~a-client-exhausts-the-gateways-resources~1`

Needs: impl, utest

#### ADR-203: A result's chunks travel ahead of the client's fetches
`dsn~result-chunks-travel-ahead-of-fetches~1`

A large result read through the gateway's WebSocket protocol waits, chunk by chunk, both for the gateway's read from
the database and for the round trip of each fetch through the reverse proxy; removing only one of the two gained
nothing (`bring-large-results-and-batches-through-the-gateway-close-to-the-direct-baseline`, maintainer, 2026-12-12).
So both sides work ahead:

* **The gateway** reads and encodes a result's next chunks ahead on the session's queue, at most two per session,
  each bounded by its byte budget, and reads the database's rows 5000 at a time. A fetch of such a result does not
  drop its chunk read ahead; any other command does. A fetch whose chunk is read and encoded is answered at once,
  without waiting on the session's queue, unless a command waits there, so that answers keep their order.
* **The driver** keeps `fetchesAhead` fetches of a result on their way (2 by default, 0 for none) while the
  application reads, within the statement's maximum rows; closing the result first waits for them. The protocol's
  version does not change: they are ordinary fetches, answered in order, and a fetch past the result's end is refused
  like an unknown handle.

A client whose result was closed for its idleness still reads the rows its driver already holds; its next fetch
beyond them is refused (ADR-187). Considered and dropped, each measured in the same run against the path without it:
a binary row encoding, a streamed result, and answers written without blocking the session's queue.

Status: draft

Covers:
- `req~connect-with-the-jdbc-driver~1`

Needs: impl, utest

#### ADR-204: An aggregate's events are appended to a log in object storage, batched as Kafka batches records
`dsn~events-appended-to-a-log-in-object-storage~1`

Every save of a composer aggregate, the application's and the gateway's own (ADR-77), appends its events to the log of
its aggregate type in S3-compatible object storage (ADR-155), never to a table of PostgreSQL; PostgreSQL keeps only
the state, its history, and the checkpoints, applied from the log (ADR-71) (maintainer, 2026-12-13: "we are talking
about 1 000 000 per seconds, and this would overload postgresql. We must put inserts as batches in transaction log
stored in S3-compatible format -- if it is too slow, we must make it faster"; "we must use the same patterns that kafka
use for batching data into files"):

* **Zone-local intake, as Kafka's diskless topics:** Traefik sends a client to a gateway instance in its own
  availability zone, and any instance takes a save for any stream, so no client traffic crosses zones (maintainer,
  2026-12-13: "confirm all").
* **Batches, as a Kafka producer builds them:** each gateway instance gathers the events of the saves it receives, of
  every stream and every aggregate type, into one mixed batch, and writes it as one immutable object under
  `intake/` (ADR-156's layout) with a conditional create when its linger time since its first save passed or it reached its size, whichever comes first
  (Kafka's `linger.ms` and `batch.size`), with a few batches in flight (`max.in.flight.requests`). The defaults come
  from measurement, starting at 5 ms, 1 MiB, and 4 in flight (`doc/experiments/object-storage-appends.md`); the writer
  is the one of ADR-149.
* **Order and the expected version, as the batch coordinator of Kafka's diskless topics:** the leader of the Raft
  group (ADR-196) gives each batch its position range and checks each save's expected version (ADR-69) and idempotency
  key against the stream versions in the group's replicated state; its Raft entry holds only metadata (the object's key,
  the positions, the checksum of ADR-80, and the refused saves), never the events, and every peer rebuilds the stream
  versions by reading the object from object storage in its own zone (ADR-196). A save whose expected version no longer holds is refused with a
  concurrency conflict, and the other saves of its batch take effect.
* **The answer:** a save is answered once its batch's object is written and its Raft entry is committed by a majority;
  its `SaveResult` names its position.
* **Applying:** a leader-only applier per aggregate type reads the batches in position order and applies many saves to
  the state, its history, and the checkpoints in one PostgreSQL transaction, with the applied position (ADR-71,
  ADR-118).
* **Reading one's own writes:** a load reads the latest checkpoint and the state as applied, then the log after the
  applied position; a query after a save waits until the save's position is applied, as a read after an asynchronous
  commit does (ADR-149).
* **Channels** read the log by position (ADR-78); the batch objects are the hot tail of ADR-179.

Measured on one laptop (2026-12-13, SeaweedFS 4.57, events of 200 bytes, `doc/experiments/object-storage-appends.md`):
one instance appended about 440,000 events a second with 4 batches in flight, a save waiting 18 ms (p50) for its
batch; PostgreSQL committed about 36,500 single-row saves a second with 64 connections, at 1.2 ms each. The price is
the answer time of a save; the gain is that PostgreSQL carries no append at all, and the log grows with the instances.

Open point (maintainer's decision, cross-project handoff, 2026-12-25): this decision is written for the composer's
aggregates, the application's and the gateway's own; whether it also holds for an application's own schema whose client
library writes its event rows in the save's transaction is not decided yet.

Considered alternatives:

1. A hot tail in PostgreSQL (ADR-179 from 2026-12-09 to 2026-12-13): a commit per save, and the events' WAL, indexes,
   and vacuum on the primary.
2. One object per save: about 4 ms and one billed request per save.
3. A Kafka cluster as the log: a second system to operate, without the conditional create and the chained checksum of
   the transaction logs (ADR-156).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-192: The WebSocket connector serves any host name, and the client verifies the certificate
`dsn~websocket-connector-serves-any-host-name~1`

The connector of `/ws/v1` accepts a handshake whatever host its TLS server name and its `Host` header name: Jetty's SNI
host check is off there. A client reaches the gateway under its own name for it, an IP address, or an alias behind a
proxy, and trusts it as with PostgreSQL: `sgc-jdbc` checks the certificate and its host by default
(`sslmode=verify-full`), or pins its fingerprint. The gateway serves one certificate and routes nothing by host, so a
host name outside the certificate reaches nothing it would not reach under the certificate's name (maintainer,
2026-12-11).

Status: draft

Covers:
- `thrt~a-client-names-a-host-outside-the-gateways-certificate~1`

Needs: impl, utest

#### ADR-187: An autocommit result is read with a cursor in an implicit transaction
`dsn~autocommit-results-stream-with-a-cursor~1`

A JDBC driver such as PostgreSQL's reads a result with a cursor only outside autocommit, and otherwise keeps it whole in
memory. A provider session in autocommit therefore runs each statement in an implicit transaction: the rows are read
chunk by chunk, and the transaction commits when they end or are closed, or at once for an update count. A failed
statement rolls it back; a statement that only runs outside a transaction block (SQLSTATE `25001`, such as `CREATE
DATABASE`) runs again in autocommit; the next statement, transaction command, or schema change first keeps the rest of
open rows in memory, as autocommit would have, and commits. The client sees autocommit unchanged (quality goal review,
goal 2, maintainer, 2026-12-10: "confirm all in OS-1").

The transaction log is not affected: the applier of batches (ADR-142, ADR-149, ADR-180) and replay run their own
explicit transactions, so the implicit one never starts there; a client's autocommit write is still one database
transaction per statement, so a captured schema (ADR-160) sees the same transaction boundaries; and the session's
routing reads the client's own autocommit, never the connection's. What changes is that an open result now holds a
transaction open while the client reads (maintainer, 2026-12-11):

* **DDL waits for it:** the read lock of an open result does not block inserts and updates, so a batch applies as
  before, but `ALTER TABLE`, `DROP`, and `TRUNCATE` on that table wait until the result ends. The applier therefore
  runs DDL with a `lock_timeout` and retries it, so that a slow reader delays one statement and never stops the log
  (`replicate-a-replicable-schema-to-a-subscriber-database`, `buffer-asynchronous-writes-of-a-schema-in-the-gateway`).
  The apply of buffered writes waits at most 5 s for any lock and creates its own tables in up to three attempts; a
  row lock a client holds ends the batch as a conflict at that transaction, and the next run starts there.
* **An idle cursor is bounded:** an implicit cursor that stays unread longer than a configured time reads the rest of
  its result into memory, up to a configured number of bytes, and commits; above that, its session gets an error with
  an error code and a mitigation (`connect-with-the-jdbc-driver`).
* **The DBA's timeouts count it:** the session waits "idle in transaction" while the client reads, so
  `idle_in_transaction_session_timeout` ends a client that pauses longer between chunks, and a long read holds back
  VACUUM; the user guide says so (`connect-with-the-jdbc-driver`).

Status: draft

Covers:
- `thrt~a-client-exhausts-the-gateways-resources~1`

Needs: impl, utest, itest

#### ADR-188: The partitions of a schema are applied in parallel, in bulk
`dsn~partitions-applied-in-parallel~1`

The applier of buffered and replicated transactions (ADR-149, ADR-160) applies the partitions of a schema in parallel,
each on an apply session of its own (ADR-180), in its own order, with its applied position in the same transaction
(ADR-118). Partitions whose transactions write the same rows are applied in one stream. A batch uses the provider's
bulk path (`COPY` for PostgreSQL) where its rows allow, and a new subscriber starts from a consistent snapshot instead
of replaying the whole log. One leader-only applier per schema cannot reach the throughput, catch-up, and scale-out
goals (quality goal review, goals 4, 10, 13, and 16, maintainer, 2026-12-10). Open: the proof that parallel streams give
the same state as log order, and the measurement against one stream.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-189: Each partition keeps its own positions and checksum chain, anchored across partitions
`dsn~per-partition-log-chains-with-anchors~1`

A schema's transaction log (ADR-156) numbers its entries and chains their checksums (ADR-80) per partition, so that the
buffers of the partitions flush in parallel and an object write never waits for another partition's. At a configured
interval the writer records an anchor: the last position and checksum of every partition, chained to the previous
anchor, which gives replay and time travel one consistent cut across partitions. One sequence and one chain per schema
allows one object write at a time per schema, far below the goal of parallel buffers of any size (quality goal review,
goal 14, maintainer, 2026-12-10). It changes ADR-80 and ADR-156 when it is accepted.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-190: The recent tier of the transaction log may live in low-latency object storage
`dsn~low-latency-recent-tier-of-the-transaction-log~1`

A deployment may keep the recent batches of a transaction log in a low-latency, single-zone storage class and copy each
batch to the multi-zone class in the background; a buffered write is answered once its batch is in the recent tier. A
write that has not finished at the recent tier's p90 latency is sent a second time (a hedged write), and the conditional
create keeps only one. The tradeoff, single-zone durability until the copy, is the deployment's choice per schema. One
object write to a multi-zone storage class takes about 100 to 200 ms, which misses the buffered-write goal (quality goal
review, goal 12, maintainer, 2026-12-10).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-191: The writer of a transaction log tells the subscribers about new positions
`dsn~writers-notify-subscribers-of-new-positions~1`

After a batch is written, the writing instance sends its last position to the instances that apply the log, which read
the batch at once by its predicted key, without listing the storage; polling stays only as the fallback after a missed
notice (ADR-52: the log stays the only truth). Listing or polling object storage adds its interval to every subscriber's
lag and misses the freshness goal (quality goal review, goal 8, maintainer, 2026-12-10).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-193: A client is benchmarked against its direct baseline on the same data, warmed up and repeated
`dsn~benchmark-a-client-against-its-direct-baseline~1`

A benchmark of a client path runs the same data and workload directly on the database and through the gateway, with
the gateway in a process of its own so that its CPU and memory are its own. Every measurement is warmed up and repeated;
it reports the median and the spread, with the versions, hardware, and settings of the run. A gap is a finding when the
gateway adds more than 2 ms to the median latency of a statement, or the throughput falls below 70% of the baseline
(maintainer, 2026-12-11). Throughput is judged where the statements of one connection do not wait for each other
(batches, large results) or with several connections in parallel; the transactions of one connection, one after
another, follow from its latency and are reported, not judged (maintainer, 2026-12-11). A one-off number is not evidence; the reliable-benchmark constraint of
`define-and-prove-the-products-quality-goals-on-load-profiles` builds on this method.

Status: draft

Covers:
- `req~connect-with-the-jdbc-driver~1`

Needs: utest, itest

## Statement Intake

#### ADR-66: An ANTLR grammar recognises the extension statements, everything else passes through
`dsn~antlr-grammar-for-extension-statements~1`

The gateway's own ANTLR grammar, outside any database plugin, recognises only the gateway's statements, first the schema
declarations of ADR-173 (`CREATE GATEWAY SCHEMA`, `DROP GATEWAY SCHEMA`, and `SHOW GATEWAY SCHEMAS`, of which only
`SHOW` stays after `remove-pass-through-declarations-and-require-an-existing-schema`, which recognizes the other two
only to refuse them with `E-SGC-118`; then `CREATE [EXCLUSIVE] REPLICABLE VIRTUAL
SCHEMA`), later the
event-sourcing syntax (for example `SELECT ... AS OF TIMESTAMP`), which it rewrites through the dialect; any other text
is passed through unparsed. The plugin hands each statement of its protocol to the gateway (`ProtocolSession`) and
writes the gateway's database-neutral answer in the database's own format, so a gateway statement never reaches the
database (maintainer, 2026-12-09, gap review of `declare-gateway-schemas-with-sql`). In a protocol with pipelined
messages, the gateway answers its statement after every earlier answer, with the session's own transaction status, and
a gateway statement does not share one round of messages with a database statement (in PostgreSQL's extended protocol,
the messages between two `Sync`s): such a round is refused as a whole (`E-PG-7`).

Status: draft

Needs: impl, utest

Covers:
- `constr~database-neutral-core~1`

#### ADR-194: Routing reads the schema configurations from a snapshot refreshed per interval
`dsn~route-by-a-snapshot-of-the-schema-configurations~1`

The statement router takes each schema's configuration from a snapshot of every configuration that an instance reads
from the configuration database at most once per `sgc.gateway.schema-configurations.refresh-interval` (5 s by
default; zero reads for every statement), instead of reading the database for every statement, which cost about 1.2 ms
per statement in `SgcJdbcBenchmarkIT` (2026-12-11). The configuration database stays the source of truth (ADR-52): a
change an instance makes is seen by that instance at once, and by every other instance within the interval. After the
reference project, which refreshes its declared schemas the same way (maintainer, 2026-12-11).

Status: draft

Covers:
- `dsn~one-statement-router-decides-every-route~1`

Needs: impl, utest

#### ADR-84: Reads go to caught-up subscribers, everything else to the reference
`dsn~read-write-routing~1`

A statement is classified by the session's transaction state and the reference's statement grammar: a read of exactly one exclusive replicable virtual schema, outside an explicit transaction and not prepared, from a session whose login the gateway can open again (a token login of `sgc-jdbc`, with no setting or role changed), goes to the first of the schema's subscribers, then the reference, that admits the session's read floor and its accepted lag; any other statement goes to the reference. Uncertain means reference. The gateway reads each database's applied position with its apply login just before the read, names it in the answer as the read boundary, and raises the session's floor to it; after a write, and at a session's start, the floor first rises to the reference's applied position, which includes the write and everything an earlier session of the client read, so a reconnect to another instance never reads behind the last read. A subscriber that refuses the read or fails before its first row leaves it to the next database, with one warning per database, role, and SQLSTATE. When no database admits the read within `sgc.gateway.intake.read-position-wait`, it is refused with `55000`; a subscriber session is read-only, so a read that writes fails there instead of changing a copy.

Status: draft

Covers:
- `constr~horizontal-scalability~1`
- `thrt~gateway-acts-with-rights-of-its-own~1`

Needs: impl, utest, itest

#### ADR-85: Connections are pooled per login identity and reused between transactions
`dsn~connections-pooled-per-identity~1`

Each login identity (a password role, or a token subject with its mapped role) has a bounded pool of connections opened with that identity's own login, never with a shared or privileged login; a connection is reused between transactions and reset (`DISCARD ALL` for PostgreSQL) before another session of the same identity gets it. A token subject's connections close when its tokens are no longer valid. Sessions that need session state across transactions (`LISTEN`, prepared statements by name, advisory locks) keep their connection.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

#### ADR-86: Sessions run in parallel on virtual threads with bounded pools and backpressure
`dsn~parallel-sessions-with-backpressure~1`

Each client session has its own virtual thread; the only limits are the pools and an accept queue, and a session that waits longer than its timeout for a connection gets an error code with a mitigation instead of hanging (ADR-55, ADR-75).

Status: proposed

Covers:
- `constr~horizontal-scalability~1`
- `thrt~a-client-exhausts-the-gateways-resources~1`

#### ADR-107: The JDBC driver delegates to the plugin's driver
`dsn~jdbc-driver-delegates-to-plugin~1`

`sgc-jdbc` registers `jdbc:sgc://host1,host2/db`, chooses the plugin's driver by the `database` parameter or the gateway's announcement (`DatabaseDriverProvider` in the SPI; the PostgreSQL plugin wraps its own driver), adds multi-host failover, token login, and `SgcConnection.send(message)` for event-sourcing messages, and passes everything else through, so any JDBC tool works and nothing database-specific enters the driver.

Status: superseded by ADR-153

Covers:
- `constr~database-neutral-core~1`

#### ADR-151: Every database interaction is a pluggable provider
`dsn~pluggable-database-providers~1`

A `DatabaseProvider` of `sgc-database-spi` owns everything database-specific of the gateway: its capabilities, the
session opened with the client's own login (an OpenID token forwarded where the database validates it), statements,
prepared statements, batches, fetches, transactions, metadata, the type mapping, and errors as the database gave them.
The ports of ADR-56 become optional parts of a provider, except that a provider whose database may be the reference of
a replicable schema must implement `NativeTransactionLogReader` (ADR-160). Anyone can write one, prove it with
`DatabaseProviderCompatibilityKit`, and plug its jar in; PostgreSQL is the first, Apache Iceberg the next: a customer's
Iceberg installation keeps the transaction log of an exclusive replicable virtual schema whose PostgreSQL databases
follow it (ADR-154, `create-an-exclusive-replicable-virtual-schema-based-on-iceberg`).

The gateway finds the providers with `ServiceLoader`; a reference's address names its provider by its scheme
(`postgresql://db:5432/bank`), and an instance refuses to start when a provider cannot be loaded, two share a name, or
a reference names one that is not installed (`req~plug-in-database-providers~1`). A provider decides how sessions map
onto connections and says whether sessions of one login share one between their transactions, which the kit then
proves. The gateway opens every provider session through `GuardedProviderSession`, so a provider's unchecked exception
ends only that session, with an error code. The PostgreSQL provider runs on PostgreSQL's own JDBC driver, which cannot
log in with a token, through an in-memory login shim that answers OAUTHBEARER with the client's token (DB-8).

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: impl, utest, itest

#### ADR-152: The gateway serves a database-neutral protocol over WebSocket
`dsn~database-neutral-protocol-over-websocket~1`

Besides a provider's native wire protocol (ADR-57), the gateway serves its own protocol: JSON messages over a WebSocket
on Jetty, through Traefik, modelled on the published WebSocket protocol of the reference setup's database (login,
execute, batches, prepared statements, chunked fetch, cancel, attributes, transactions, metadata). Each session opens a
session of the schema's provider with the client's own login, so one thin driver per language serves every database.
The protocol is documented and checked against the code. It runs on a Jetty connector of its own, behind a Traefik TCP
entry point of its own with TLS passed through, as the database's own protocol (ADR-181); the login names the
protocol version the client speaks, and the gateway refuses a version it does not serve.

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: impl, utest, itest

#### ADR-153: The JDBC driver is a thin driver over the gateway protocol
`dsn~jdbc-driver-over-the-gateway-protocol~1`

`sgc-jdbc` implements `java.sql` over the protocol of ADR-152, with failover, reconnect, and a Keycloak login (client ID
and secret, or a renewed token); types, metadata, and errors are the provider's. It is built for Java 17, depends only
on the JDK, Jackson, and `sgc-errors`, and ships as a self-contained jar with Jackson relocated, so that tools such as
CloudBeaver load it alone. It registers only `jdbc:sgc:` and ships no drop-in artifact under a database's own URL
prefix or class names: an application that wants only the database's own behaviour keeps the database's own driver
and points it at the gateway (maintainer, 2026-12-11). A conformance corpus compares it with the database's own driver
used directly. It supersedes ADR-107: delegating to each database's own driver would need a native wire protocol, which
a store such as Iceberg does not have (maintainer, 2026-12-07).

Status: draft

Covers:
- `constr~database-neutral-core~1`

Needs: dsn, impl, utest, itest

#### ADR-195: The JDBC driver reconnects only between statements
`dsn~jdbc-driver-reconnects-only-between-statements~1`

After its connection drops, or after the gateway ends its session (an instance that drains, `E-SGC-42`; one that is
full, `E-SGC-41`; an expired token), `sgc-jdbc` connects again only before it sends the next statement, and only outside
a transaction: to the next host of its URL, or to the same address when Traefik stands in front of the instances
(ADR-133). A statement already sent when the connection dropped is never sent again, because the database may have
applied it (every effect happens once, ADR-115 to ADR-118): it fails with SQLSTATE `08006` and a mitigation to check its
effect and retry; a transaction in progress fails, and the application retries it. A token login reconnects with a
fresh token from its token supplier; a fixed access token cannot be renewed, and its expiry is reported with a
mitigation to use a token supplier or a client-secret login, whose tokens the gateway renews (ADR-61) (maintainer,
2026-12-11, gap review of `log-in-with-sgc-jdbc-through-traefik-and-keycloak-and-reconnect`).

One guarantee per kind of command, after a dropped connection (maintainer, 2026-12-12):

| Command | Guarantee |
|---|---|
| a command that never left the driver | sent once on the new connection |
| a commit sent, without its answer | not sent again; `08007`, the transaction's outcome is unknown (`E-JDBC-33`) |
| any other command sent, without its answer | not sent again; `08006`, its effect is unknown |

So every command takes effect at most once, never silently twice. A read is not repeated either: the gateway passes SQL
through without classifying it, and a `SELECT` of a function can write. Exactly once comes with idempotency keys
(ADR-115 to ADR-118).

Status: draft

Covers:
- `dsn~jdbc-driver-over-the-gateway-protocol~1`

Needs: impl, utest, itest

#### ADR-196: The gateway's instances coordinate through embedded Raft groups: leadership, order, and references
`dsn~raft-groups-coordinate-the-gateway~1`

The gateway's instances agree on leadership and order through Raft (Apache Ratis, embedded in each instance), never
through a lock, a lease row, or an external coordinator (maintainer, 2026-12-11: "gateway itself must be scalable and
have leader-follower election as in raft"):

* **What Raft holds.** Leadership, the order of entries, and references: a Raft entry carries metadata only (the object
  key, the position range and byte range of each log in the object, the idempotency keys, the checksum, and the saves
  it refused), and the data stays in object storage (ADR-155, ADR-156). Only this metadata crosses availability zones,
  a few hundred bytes per batch, as the batch coordinator of Kafka's diskless topics keeps it (maintainer, 2026-12-13:
  "the problem with kafka approach is that it would require high traffic between zones for replication"; "confirm
  all"). State that the entries imply, such as the stream versions of ADR-204, every peer rebuilds by reading the
  referenced objects from object storage in its own zone. Raft never holds the gateway's configuration either, which
  stays in event-sourced aggregates (ADR-77).
* **One group over every instance, from OS-1 on.** Every instance of an installation is a peer of the same Raft group;
  the group elects one leader, the others forward to it. The demo and the multi-instance tests run three peers; one
  peer is for a single-instance development setup only.
* **Leader-only jobs run on Raft leadership.** A job that must run once in the installation runs only on the leader,
  started and stopped by the leader notifications of the group. Each job has a stable kind and records its last success
  as a committed heartbeat entry, which every peer reads for the overdue alert. A run past its time limit is cancelled
  and restarted; a job that keeps failing for a local reason makes the leader transfer the leadership to a healthy
  peer, with a pause between transfers; a failure of a dependency only alerts, because every instance sees the same
  outage. No production class uses `@Scheduled`.
* **Acknowledged means committed by a majority.** An entry is acknowledged after a majority of the peers stored it, so a
  lost minority loses nothing acknowledged. An instance is ready only when it knows its group's leader; a peer that was
  lost rejoins as a listener and catches up before it votes again.
* **Partition groups come in OS-2** (ADR-197); until then the one group orders every partition.

Considered and rejected: a PostgreSQL advisory lock or a lease row in the configuration database (ADR-63), which tie
coordination to one database and do not order a log; an external coordinator (ZooKeeper, etcd, Kubernetes leader
election), another system to operate; Raft entries that carry the data, which make every write pass through every peer.

* **Peers trust only the installation (`thrt~a-foreign-process-joins-the-instance-group~1`):** the peers talk gRPC
  with mutual TLS, each presenting the installation's certificate and trusting only it; the peers are listed in the
  configuration, and their port is reachable only from the installation's instances.

Status: draft

Covers:
- `constr~horizontal-scalability~1`
- `thrt~a-foreign-process-joins-the-instance-group~1`
- `thrt~a-former-leader-acts-after-its-successor~1`

Needs: impl, utest, itest

#### ADR-197: Partitions are grouped into Raft partition groups whose leaders are spread over the instances
`dsn~raft-partition-groups~1`

From OS-2 on, the 64 partitions of ADR-138 are grouped four to a **partition group**, so 16 Raft groups (ADR-196):

* The leader of a partition group orders and applies the transactions of its partitions; any instance forwards a
  transaction to that leader, and `sgc-jdbc` sends its writes there directly when it knows the leader.
* Leaders are balanced over the instances: adding an instance moves leaders to it.
* A partition group moves between instances by a Raft membership change, never by re-hashing, so a partition keeps its
  order across the move.
* Every partition group keeps three peers, or five, with acknowledgement by a majority (ADR-196).

Considered and rejected: one Raft group for all partitions, whose single leader limits throughput; one Raft group per
partition, 64 groups whose heartbeats and logs cost more than they spread; re-hashing partitions onto instances, which
breaks the order of a partition while it moves.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-198: An aggregate ends with a terminal event, and its stream then refuses every append
`dsn~ended-streams-refuse-appends~1`

An aggregate's lifecycle can end with a terminal event that its model declares (`@TerminalEvent`, such as
`AccountClosed`); the save that appends it marks the stream ended in `<aggregate>_stream`, and every later save or
event-sourcing message to that stream is refused with an error code and a mitigation, whatever its expected version.
Nothing is deleted: the events stay, the stream can be read and replayed as of any time, and a correction (ADR-74) can
still rewind the terminal event (maintainer, 2026-12-11, E3, after the event stores' tombstones).

Considered and rejected: deleting a stream or truncating it, which removes the source of truth (ADR-76); a flag in the
state row only, which a concurrent save could pass.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-199: CloudBeaver Community Edition gets sgc-jdbc through a plugin of our own
`dsn~cloudbeaver-plugin-of-sgc-jdbc~1`

CloudBeaver Community Edition adds no driver at run time: its GraphQL API has no operation that creates a driver or
uploads a driver's jar, and it shows only the drivers that a plugin declares under `io.cloudbeaver.driver` and whose
jars are present. So the product ships a plugin of its own, the module `sgc-cloudbeaver`
(`net.skycomposer.sgc.cloudbeaver`): its `plugin.xml` declares sgc-jdbc as a driver of DBeaver's generic provider,
`sgc:sgc_jdbc`, with the driver class, the URL template, and the default port 443, and enables it; a Dockerfile adds the
plugin and the self-contained jar to a pinned CloudBeaver CE image (maintainer, 2026-12-11, option a). DBeaver
desktop adds the driver in its own driver manager, by the user guide's template.

Considered and rejected: a commercial edition of CloudBeaver, whose driver management uploads jars at run time but
needs a licence; dropping CloudBeaver from OS-1, which leaves the demo without its browser.

Status: draft

Covers:
- `dsn~jdbc-driver-over-the-gateway-protocol~1`

Needs: itest

#### ADR-200: Handlers run through interceptors that the framework and the application can add
`dsn~handler-interceptors~1`

`sgc-client` calls every command handler, event handler, and process step through a chain of interceptors, inbound
(around a handler) and outbound (around the commands and events it sends): the framework's own interceptors fill each
event's handler and code version (`replay-the-applications-code-against-its-recorded-histories`) and the trace
context, and an application adds its own for logging or checks, declared and ordered, never changing what a replay
decides (maintainer, 2026-12-11, T10, after a workflow engine's interceptors).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-201: A restart waits until the previous execution can no longer act
`dsn~restart-only-when-the-previous-execution-cannot-act~1`

Only one execution may act for an operation at a time: a Raft leader (ADR-196), the owner of a command segment and its
actors (ADR-106, ADR-111), the replication leader, and a leader-only job (ADR-29). Its successor starts only when the
previous one can no longer act, not when it stops answering: every grant carries an epoch, a number that grows with
each new holder (the Raft term, or the lease's generation), and every write it makes carries that epoch, which the
database checks in the same transaction and refuses when a later epoch exists. So a holder that was only disconnected,
paused, or slow cannot act after its successor started, and when no epoch can fence it, the restart is refused instead
of risking two executions (maintainer, 2026-12-11, after Dijkstra's *A Discipline of Programming*: "a disconnected
process is not necessarily a dead process").

The first holder it fences is the leader-only job: its writes carry the term this instance leads in, and the
configuration database's `sgc_gateway_leader_term` admits a term only when no later one wrote, in the job's own
transaction (`run-scheduled-jobs-on-the-leader-only`).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~horizontal-scalability~1`
- `thrt~a-former-leader-acts-after-its-successor~1`

#### ADR-202: Every transaction log carries its identity, and a foreign one is refused
`dsn~a-transaction-log-carries-its-identity~1`

A schema's transaction log (ADR-156) has an identity: the installation, the schema, and the digest of its first entry.
Every entry, every segment in object storage, and every applied position a database keeps carries it, and the gateway
refuses an entry, a segment, or a position whose identity is not the log's, with an error that names both. So a
subscriber restored from another installation's backup, a segment copied into the wrong bucket, or a log recreated
under the same name is refused instead of applied as if it continued the chain (ADR-80) (maintainer, 2026-12-12).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-154: An exclusive replicable virtual schema has its own transaction log, written only through the gateway
`dsn~exclusive-replicable-virtual-schemas~1`

An exclusive replicable virtual schema is a schema whose PostgreSQL databases, its reference and its subscribers,
follow a transaction log that only the gateway writes (maintainer, 2026-12-07):

* **The statement.** `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema> USING POSTGRESQL AT <reference>
  [, <subscriber> ...] [WITH TRANSACTION_LOG = 'PROPRIETARY' | 'ICEBERG'] [BASED ON ICEBERG <catalog
  connection>.<namespace> | BASED ON POSTGRESQL SCHEMA <schema of the reference>]`, through the gateway;
  `PROPRIETARY` is the default, and `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA` ends the declaration.
* **Based on an existing Iceberg installation.** `BASED ON ICEBERG` reads a customer's namespace through its REST
  catalog as of one Iceberg snapshot and copies its structure and rows into the schema's log start and into every
  database. Afterwards the schema is completely independent of that installation: nothing is written to it, and later
  changes there do not reach the schema. The demo and the container tests run Apache Polaris on SeaweedFS (ADR-155).
* **Based on an existing PostgreSQL schema.** `BASED ON POSTGRESQL SCHEMA` takes over a schema of the reference
  database (maintainer, 2026-12-07): its structure and rows, as of one consistent snapshot, become the log start, and the
  subscribers receive them. From then on the schema is exclusive: only the gateway writes it.
* **Writes only through the gateway, log first.** Every write of a client is committed to the schema's transaction log
  (ADR-156) with its idempotency key (ADR-117) and its checksum chained to the previous entry (ADR-80); that commit is
  the transaction's commit. The reference and every subscriber then apply the entries in log order, exactly once. In each
  database only the gateway's apply login may write the schema; a deviation turns readiness down. A subscriber is a
  configured reference with its own apply and catalog login, and each database of the schema has its own state
  (maintainer, 2026-12-20, gap review of GH-104). Another writer is a login, no superuser, that owns the schema, holds a
  write privilege on it or its tables, or may take a role that does; a login that may act as the apply login itself,
  such as the DBA who created it, holds the gateway's own power and is not counted (maintainer, 2026-12-20,
  `thrt~a-login-that-may-act-as-the-apply-login-writes-an-exclusive-schema~1`).
* **Authorization.** The client's own login reaches PostgreSQL (ADR-145). A client may write the schema through the
  gateway when its login is a member, without `SET` and `INHERIT`, of a role that holds the write's privilege on the
  table, such as `bank_writer`; such a member cannot write the schema directly, so it is no other writer, and the
  database's grants still decide (maintainer, 2026-12-22, GH-106: "confirm all"). The credentials of the source catalog and of
  the log's storage are secret references read from Vault (ADR-137).

Considered and rejected: the gateway as catalog of the customer's own tables and the customer's catalog as the log
(both recorded earlier on 2026-12-07), because the schema must not depend on the installation it started from.

Status: draft

Covers:
- `constr~database-neutral-core~1`
- `constr~event-sourcing-integrity~1`
- `thrt~a-login-that-may-act-as-the-apply-login-writes-an-exclusive-schema~1`

Needs: impl, utest

#### ADR-155: Object storage behind one port: the filesystem in tests, SeaweedFS in containers, S3 on AWS
`dsn~object-storage-behind-one-port~1`

Every file the product keeps in object storage goes through one storage port (maintainer, 2026-12-07, decided the same
way as the reference path): write an object with a conditional create (`If-None-Match: *`), read, list, and delete.

* **Three places, one port:** a filesystem implementation in unit and integration tests; the S3 implementation against
  SeaweedFS (Apache-2.0) in Testcontainers tests and the local Compose environment from the first object-storage issue on;
  and the same S3 implementation against Amazon S3 in the AWS demo.
* **One contract test** runs the same cases, the conditional create and a lost race included, against all three.
* Iceberg's file access (`FileIO`) goes through this port, so the Iceberg provider runs on all three places unchanged.
* Order and leadership come from the gateway's Raft groups (ADR-196), which hold only references, never the data.

Considered alternatives: MinIO, under AGPLv3, with its community edition in maintenance mode without official images
since October 2025; a store only in containers, which makes every simple test start a container.

* **Where it lives:** its own module, `sgc-object-storage`, so the gateway and a client application's event history
  use the same port (maintainer, 2026-12-12); it knows no secret store and takes the credentials as suppliers, asked
  at each call, which the gateway backs with secret references.
* **Only `412` is a lost race:** Amazon S3's `409 ConditionalRequestConflict` is retried with a growing pause, and one
  that persists makes the store unavailable; a missing bucket and refused credentials are errors with a code and a
  mitigation; a listing follows the continuation token and never reads `KeyCount`, which SeaweedFS omits.
* **Who may use the bucket** (`thrt~others-than-the-gateway-use-its-bucket~1`): credentials per deployment, from
  secret references, never on a command line; a bucket policy that grants only the gateway; no object is ever
  overwritten; Amazon S3 encrypts every new object by default, and SeaweedFS holds only test and demo data.

Status: draft

Covers:
- `constr~database-neutral-core~1`
- `thrt~others-than-the-gateway-use-its-bucket~1`

Needs: impl, utest, itest

#### ADR-156: The transaction log of replicable schemas lives in object storage, in one of two formats
`dsn~transaction-log-in-object-storage~1`

Both kinds of replicable schema (ADR-160), a captured replicable schema of `replicate-a-replicable-schema-to-a-subscriber-database`
and an exclusive replicable virtual schema (ADR-154) alike, keep their transaction log in object storage behind one `TransactionLog` port in the
gateway's `replication` module, on the storage port of ADR-155 (maintainer, 2026-12-07). It supersedes ADR-62.

* **Proprietary format, the first:** each batch of entries is a new, immutable object written with a conditional create
  (`If-None-Match: *`); the object holds the entries and their chained checksums. The leader of the Raft group orders
  the batches, and its Raft entry holds the batch's object key, positions, and checksum (ADR-196).
* **One bucket per installation, three prefixes** (maintainer, 2026-12-13: "confirm all"):

  ```text
  intake/<instance-id>/<raft-term>/<sequence>   mixed batch objects of one instance, written once, removed after compaction
  logs/<log-id>/<first-position>                per-log objects with positions and chained checksums
  iceberg/<namespace>/<table>/...               the cold tier (ADR-179)
  ```

  An instance uploads a mixed batch, of every log it received writes for, under `intake/` before its positions exist;
  the Raft entry gives it its positions, so its key is unique per instance, term, and sequence, and a former leader's
  term never claims a key of the current one. Compaction rewrites committed `intake/` objects into per-log objects
  under `logs/`, keyed by their first position, so two compactors can never both claim a position. A `<log-id>` is a
  replicable schema's transaction log, a buffered schema's write log (ADR-149), or an aggregate type's event log
  (ADR-204). The bucket is regional: object storage spreads it over the zones, and the instances never copy data to
  each other.
* **Apache Iceberg, the cold tier of every log (maintainer, 2026-12-09: "include Iceberg as S3-compatible storage, with
  seaweedfs locally"):** the entries are rows of an append-only Iceberg table in object storage (SeaweedFS locally and in
  tests, S3 on AWS), readable by any Iceberg reader. Its catalog is Iceberg's own JDBC catalog in the gateway's
  configuration database, plain SQL tables until phase 3 moves them onto aggregates (ADR-77); a commit is Iceberg's
  optimistic commit against the snapshot it expected. The proprietary format holds the recent batches; once every
  database applied a batch and it is in the Iceberg table, it is removed. Iceberg's built-in maintenance (rewriting
  small data files, expiring snapshots, removing orphan files) keeps the logs small, run by a leader-only job; no
  maintenance of our own. The Iceberg tier comes after OS-1 (`keep-the-transaction-log-in-iceberg-format`) (maintainer, 2026-12-09, option B: "confirm b");
  in OS-1 the proprietary log keeps every batch.
* **Compaction of an exclusive log, in OS-1** (GH-115, maintainer, 2026-12-25: "confirm all"): the leader rewrites the
  transactions every database of an exclusive replicable virtual schema applied into per-log objects under
  `logs/<log-id>/<first-position>`, each transaction with its position, its acceptance time, and a checksum chained to
  the one before; an object closes at `sgc.gateway.log.compaction.max-object-size` (128 MB) or once its oldest
  transaction is `sgc.gateway.log.compaction.max-age` (1 h) old. It writes an object with a conditional create, so a
  second compactor finds the same object, and switches the log's index to it by an entry of the instance group with its
  term, which a former leader's entry cannot follow. The index keeps one entry per object (first and last position,
  key, last checksum), and only then is an intake batch released to `sgc.gateway.buffer.retention`; a reader reads the
  per-log objects first, so a database restored from an old backup replays the log from its restored position. A lost
  index is rebuilt from the per-log objects up to the last compacted position, which `W-SGC-185` names; a gap or a
  broken chain refuses the rebuild with `E-SGC-184`, and a dropped declaration's objects carry an `ended` marker, so a
  rebuild never brings its log back. A buffered schema's write log is not compacted.
* **PostgreSQL adapters of both formats** read the entries and apply them to a PostgreSQL database, each with its
  processed position in the same transaction (ADR-118) and the checksum verified (ADR-80). They form the module
  `sgc-database-postgresql-transaction-logs`, part of the PostgreSQL provider's distribution and kept as a separate Maven module for now.
  In OS-1 the proprietary format's adapter is the PostgreSQL provider's log applier in `sgc-database-postgresql`, which
  applies a buffered schema's write log too (GH-108, maintainer, 2026-12-23: "confirm all"); the module is created with
  the Iceberg format's adapter (`keep-the-transaction-log-in-iceberg-format`).

The write log of a buffered schema (ADR-149) uses the same proprietary format and writer.

Considered and rejected: the journal in the configuration database (ADR-62), which every instance and replica would
depend on and which costs PostgreSQL a commit per client transaction; the customer's Iceberg catalog as the log's
catalog, which would tie the log to the installation it started from; SlateDB, an embedded key-value store on object
storage (pre-1.0, a native Rust binding, key-value rather than a log, and no faster than one object write per batch);
AutoMQ and Kafka with diskless topics (KIP-1150, Inkless), Kafka on object storage, and Apache Fluss, streaming storage
tiered into Iceberg: each a separate cluster to run, with the same object-write latency on the answer path.

Status: draft

Covers:
- `constr~horizontal-scalability~1`
- `constr~database-neutral-core~1`

Needs: impl, utest, itest

## Replication

#### ADR-62: The journal of journaled schemas lives in the configuration database
`dsn~journal-in-configuration-database~1`

Superseded on 2026-12-07 by ADR-156: the transaction log lives in object storage.

Committed transactions of journaled schemas, read through the plugin's `ReplicationPort` (logical decoding for PostgreSQL), are appended to an event table of the configuration database, behind a journal port, so the journal survives an outage of the reference. A highly available configuration database is a deployment requirement. An embedded consensus log is considered only if a measured decision shows the configuration database cannot carry it.

Status: superseded by ADR-156

Covers:
- `constr~horizontal-scalability~1`

#### ADR-63: One replication leader, elected by a lease in the configuration database
`dsn~one-replication-leader~1`

Superseded on 2026-12-11 by ADR-196: the replication leader is the leader of the Raft group.

Exactly one instance reads the reference and applies to subscribers; the lease is an event-sourced aggregate with an expiry.

Status: superseded by ADR-196

Covers:
- `constr~horizontal-scalability~1`

#### ADR-64: A subscriber stores its applied position in the same transaction
`dsn~applied-position-in-subscriber~1`

Apply is exactly once because the position and the data commit together.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-65: A subscriber is promoted after a configured outage of the reference
`dsn~promotion-after-configured-outage~1`

The leader promotes the most advanced subscriber when the reference has been unreachable longer than `promotion-time`; the old reference rejoins as a subscriber after it caught up.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-80: Every journal entry carries a checksum chained to the previous entry
`dsn~chained-transaction-checksum~1`

The leader computes SHA-256 over the canonical form of a transaction's rows (table, key, column values in the canonical text of their logical type, in key order) and the previous entry's checksum; a subscriber computes it from the rows it applied, in the same transaction as its applied position, and stops at the first difference. The canonical text is defined once per logical type (an integer, a decimal with its scale, a timestamp in UTC with its fraction, a text in UTF-8, ...), the same for every engine, never per dialect; each plugin only maps its column types to these logical types (`SqlDialect.canonicalRow`), so a PostgreSQL reference and an Iceberg subscriber give the same checksum for the same rows (maintainer, 2026-12-12).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`
- `thrt~a-replicated-transaction-is-altered~1`

#### ADR-121: The gateway's lifecycles are actors, each owned by one instance
`dsn~gateway-lifecycles-as-actors~1`

`JournalReader` (one per reference database), `SubscriberApplier` (one per subscriber), `ConfigurationApplier` (one per instance), and `PromotionProcess` are event-sourced actors on the actor host (ADR-111, ADR-119), with retry policies and dead letters (ADR-115). With several instances, each actor is owned by one instance through the gateway's own assignments (ADR-120); the replication leader of ADR-63 becomes the owner of the journal reader, and subscribers are applied in parallel by their own appliers.

Status: proposed

Covers:
- `constr~self-hosted-event-sourcing~1`

#### ADR-160: Two kinds of replicable schema share the gateway's own transaction log
`dsn~replicable-schemas-share-the-gateways-transaction-log~1`

A schema is replicated to subscriber databases in one of two kinds, and both keep the gateway's own transaction log as
the event history that every database follows (maintainer, 2026-12-07):

* **Captured replicable schema** (the name: maintainer, 2026-12-20). `CREATE REPLICABLE SCHEMA <schema> USING POSTGRESQL AT <reference> [, <subscriber> ...]`, and
  `DROP REPLICABLE SCHEMA`. Clients write the reference as before, through the gateway or directly. The gateway captures
  every committed transaction from the reference's native transaction log through the provider's
  `NativeTransactionLogReader` (for PostgreSQL: logical decoding of the write-ahead log, `pgoutput`, a publication and
  a replication slot), translates it into canonical rows, appends it to the schema's transaction log with its
  checksum chained to the previous entry (ADR-80), and applies it to every subscriber exactly once
  (`replicate-a-replicable-schema-to-a-subscriber-database`). The gateway never writes this schema's transaction log
  itself: a write through the gateway goes to the reference like any other client's, and reaches the log only as the
  reference's write-ahead log reports it, so the log stays synchronized with what the reference committed (maintainer,
  2026-12-13). It is part of OS-1.
* **Exclusive replicable virtual schema.** Only the gateway writes it, and the log commit is the transaction's commit
  (ADR-154). It may start from an Iceberg namespace or from an existing PostgreSQL schema.
* **The native transaction log is pluggable.** `NativeTransactionLogReader` in `sgc-database-spi` is the one port
  through which the gateway reads a database's own transaction log: open a capture of a schema, read its committed
  transactions in commit order from a position as canonical rows with their commit time, acknowledge the position the
  gateway's log has durably appended, and close the capture. Every provider whose database may be a reference implements
  it, and `DatabaseProviderCompatibilityKit` proves it, a redelivery after a restart included; a provider without it can
  serve only as a subscriber, through the transaction log's apply adapters.
* **One log, one applier.** Both kinds use the same `TransactionLog` port and formats (ADR-156) and the same apply
  adapter, so a subscriber, its applied position, the checksum chain, replay, and travel back in time work the same way
  for both. Because the log is the gateway's own event history, a later provider replicates the same log to any other
  database.

Considered and rejected: PostgreSQL's own logical replication between the databases (`CREATE PUBLICATION` and
`CREATE SUBSCRIPTION`). It is simpler, but it works only between PostgreSQL databases, has no chained checksum, and
leaves the gateway blind to what was replicated, so no replay or time travel.

Status: proposed

Covers:
- `constr~database-neutral-core~1`
- `constr~event-sourcing-integrity~1`

#### ADR-212: Direct writes are detected from the database's own log, by the mark of the gateway's own commits
`dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1`

A direct write is a change the gateway did not make, where the gateway must be the only writer: on a subscriber
database, and on every database of an exclusive replicable virtual schema. On the reference of a captured replicable schema,
direct writes are allowed and captured (ADR-160). The provider detects them through its database's own log
(`doc/experiments/change-visibility.md`); for PostgreSQL (maintainer, 2026-12-20):

* **Row changes:** the gateway's applier marks its own commits with a replication origin. One logical replication slot
  per watched database, on a publication of the schema's tables only, reads every committed change with its commit
  time; a change without the gateway's mark is a direct write. PostgreSQL does not report the committing role (DB-13).
* **Table changes:** logical decoding does not report DDL, so before each apply the gateway compares the schema's
  catalog with the one it recorded; an event trigger is used only where a superuser installs it (DB-15).
* **A bounded slot:** the DBA's guide requires `max_slot_wal_keep_size`, so a slot nobody reads cannot fill the disk; a
  slot lost past that bound is a gap, and the database applies nothing more until it has a new baseline.
* **Stop by default, repair when chosen (maintainer, 2026-12-20):** on an exclusive replicable virtual schema, a
  detected direct write or a checksum difference (ADR-80) stops the apply to that database before the next transaction,
  and only that schema there; a schema that opts in to `repair` repairs the differing rows from the transaction log
  instead and then continues.
* **A capture login of its own:** only the capture login holds `REPLICATION`, given by the provider's administrator,
  and it reads only the schema's publication.

Considered and rejected: comparing the newest commit time of a table's rows with the one recorded after the gateway's
last apply, which needs no rights but misses `DELETE` and `TRUNCATE` (DB-14); a row trigger on every table, which costs
every write and is dropped by a table owner; telling writers apart by role, which decoding does not report.

Status: draft

Covers:
- `req~journal-only-writer~1`
- `thrt~a-capture-login-reads-every-change-past-the-grants~1`

Needs: impl, utest, itest

#### ADR-213: Change capture is three optional parts of a database provider
`dsn~change-capture-through-provider-parts~1`

Everything database-specific of change capture is a part of the database's provider, so that another database plugs
in its own solution for each (maintainer, 2026-12-20): `NativeTransactionLogReader` reads a schema's committed
transactions from the database's own log, with their position, commit time, mark, and row changes, delivers them again
until they are acknowledged, reports the capture's health, and gives a fingerprint of the schema's structure;
`OwnCommitMarker` marks the commits of a gateway session (ADR-212); `CaptureReadiness` names every problem that keeps
the database from capturing a schema, with its error code and mitigation. A provider offers them with the capability
`CHANGE_CAPTURE` and proves them with `ChangeCaptureCompatibilityKit`. Both kinds of replicable schema use the same
parts: a captured replicable schema builds its transaction log from the reference's capture and starts only on a ready
one; an exclusive replicable virtual schema watches each of its databases for changes without the gateway's mark
(ADR-160). The PostgreSQL plugin implements them with `pgoutput`, a publication and a slot named after the capture, and
a replication origin.

Considered and rejected: one port for all three, which a database that can mark commits but not read its log could not
offer in part; reading the log through the gateway's own protocol code, which would tie the core to PostgreSQL's
replication protocol (`constr~database-neutral-core~1`).

Status: draft

Covers:
- `constr~database-neutral-core~1`
- `req~journal-only-writer~1`

Needs: impl, utest, itest

#### ADR-214: A database provider rewrites a replicated write into typed slots
`dsn~provider-rewrites-writes-into-typed-slots~1`

A write into an exclusive replicable virtual schema is pinned at intake by the database provider's grammar, so that
every database applies the same values (maintainer, 2026-12-22, start of GH-106: "confirm all"): an optional part of `StatementAnalyzer` answers the write's
rewritten text with a slot `$n` per value that would differ per database, each slot's neutral kind (the acceptance
time, a drawn number, a drawn UUID, a sequence value, a session value) and what it replaces, or the refusal of what it
cannot keep the same with its error code and mitigation. Every clock function of one transaction shares one slot of
the acceptance time. The core decides the route, keeps the session's settings with the write, and fills the slots
through the transaction log; it never names a database's function. The client sees the result with the marker
`/* sgc: preview */`.

Considered and rejected: rewriting in the core, which would tie it to PostgreSQL's functions
(`constr~database-neutral-core~1`); evaluating the functions on the reference and copying the rows, which needs the
row images the gateway does not have before the log; a separate preview statement, which drivers would have to send
differently from the write.

The PostgreSQL provider rewrites through the token stream of its intake grammar and pins only functions of
`pg_catalog` on its lists; any other function is refused (`E-PG-20`). A session value takes the client's own login and
schema; the session's `TimeZone`, `DateStyle`, and `IntervalStyle` are tracked by the session relay. A refusal is
counted as `sgc.intake.refused{check=<rule>}` and logged with the gateway's version (GH-106).

The intake draws each number and UUID once and keeps it in the transaction log with the write. The instance group
gives each transaction its acceptance time when it commits the transaction: the proposing instance's clock, raised to
just after the previous transaction's time, so the times grow in the log's order and every database gets the same
value. A sequence value is refused until sequences are allocated through the log
(`detect-hidden-non-determinism`; maintainer, 2026-12-22, GH-108).

Status: draft

Covers:
- `req~keep-replicated-writes-the-same-on-every-database~1`
- `constr~database-neutral-core~1`
- `thrt~a-preview-shows-more-than-the-write-would~1`

Needs: impl, utest

#### ADR-215: A write is refused only on grants read after it arrived, and the database decides every accepted write
`dsn~refuse-only-on-grants-read-after-arrival~1`

The grant snapshot of ADR-146 is a prediction of PostgreSQL's answer, and a prediction older than the write can refuse a
write that PostgreSQL would allow: a client granted a privilege just before its write was refused with `E-SGC-122` in
GH-115's acceptance runs. Three rules make a wrong refusal impossible and keep PostgreSQL the authority (maintainer,
2026-12-27: "confirm"):

* **Read after arrival:** a write is refused only on grants whose catalog read started after the write arrived. A
  refused write never joins a read that started before it; it waits for the next read, which one coalesced read serves
  for every write waiting, so the catalog load stays bounded by `snapshot-min-interval`; within that interval it waits
  for the next read instead of being refused. A grant committed before the client sent its write is then always seen,
  because PostgreSQL's read committed shows it to every read that starts later; the read goes to the reference's
  primary, never a standby.
* **The database decides every accepted write:** the snapshot only lets intake accept early. At apply, PostgreSQL's
  own privilege functions decide each write for the client's role in the apply transaction, so the gateway still acts
  for no one and sets no role (ADR-145); a write accepted on grants since revoked is a dead letter with PostgreSQL's
  answer, and `snapshot-max-age` bounds how long that can happen.
* **Snapshots in order:** every snapshot carries the time its read started, and the instance group keeps only the
  newest per schema, so an older read never replaces a newer one on any instance.

The log records each write's decision once with the read time of the grants it rests on; replay applies the recorded
decision and never decides again, so two instances cannot diverge and an audit shows what a decision rested on.

Considered and rejected: applying under the client's role with `SET ROLE`, which needs the apply login to be a
member of every client role (ADR-145); deciding every write by a catalog read before it is answered, which costs one
read per write; waiting out a fixed interval in the client, which hides the race instead of removing it.

Status: proposed

Covers:
- `dsn~grant-snapshot-as-events~1`
- `constr~gateway-acts-for-no-one~1`

#### ADR-216: Each kind of replicable schema has one source of truth
`dsn~one-source-of-truth-per-replicable-schema~1`

A schema whose database and gateway log both claim to be the record has to reconcile them whenever one goes back, as
a database restored from an old backup does. So each kind of replicable schema has exactly one record, and everything
else is derived from it (maintainer, 2026-12-27: "confirm"):

| | Captured replicable schema | Exclusive replicable virtual schema |
|---|---|---|
| The one record | the database | the gateway's transaction log |
| The database's tables, event tables included | the record itself | a view derived from the log, holding its applied position in the same transaction as its rows |
| The gateway's log | derived wholly from the database's WAL by logical decoding, keyed by its WAL position; asynchronous writes are only buffered and released once committed, and no buffered statement becomes a log entry | the record, kept in its per-log objects for the life of the schema |
| A database restored from a backup | a new history, which the log records as a break; the log never pushes its later entries back | a view that went back, which replays from its stored position; nothing is reconciled |

Considered and rejected: a gateway log of its own for a captured schema, which would be a second record beside the
database's WAL; reconciling a restored database with the log, which needs a rule for which of two records wins.

`replay-the-transaction-log-onto-a-new-database` proves the exclusive side by rebuilding a database from position 1,
and `replicate-a-replicable-schema-to-a-subscriber-database` the captured side.

Open point (maintainer, 2026-12-27: "confirm"): the gateway turns a database into a distributed database, so it
builds what makes a database distributed and leaves to the database what it does on one node. The gateway owns the
ordered, durable log in object storage, its partitions and their order, the replication to every database with its
applied positions, idempotent producers, exactly-once apply and dead letters, retention, compaction, replay, reads as
of any time, and consumers that read from a position. The database keeps query execution, indexes, constraints, its
own authorization (ADR-215), transactions within one database, and the storage of the current state. Every gap review
asks of a new feature which side it belongs to, and a feature that would rebuild a single-node concern in the gateway
is refused or redesigned. The log needs evidence beyond example tests: property tests of the apply, and fault
injection (`prove-the-log-under-faults`). Backup, restore, and upgrade cover the instance group with its object
storage and the databases together.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-137: The gateway reads its secrets from Vault through secret references
`dsn~secrets-from-vault~1`

Every secret the gateway uses (the configuration database's password, the protocol connector's key store password,
the identity plugin's client secret, and every later credential) is configured as a `SecretReference`, never as a
value (maintainer, 2026-12-07). A reference names where the secret lives: `env:<NAME>`, `file:<path>`, or
`vault:<kv-v2 path>#<field>`. The gateway reads Vault with Spring Vault after an AppRole login (its role ID in the
configuration, its secret ID a mounted file). It reads a secret again for every new connection and after every
authentication failure, so a rotated secret takes effect without a restart. While Vault cannot be reached, a secret
already read stays in use, a secret not yet read keeps readiness down, and nothing that needs it is accepted. The
production profile refuses a secret given as an environment variable, and a mounted file that others than the
gateway's user can read. Spring Vault also speaks to OpenBao, Vault's open-source fork with the same API. A value read
from Vault is never logged (ADR-136).

Considered alternatives: Vault Agent or a CSI driver that writes files (the secret lies on a disk, and rotation depends
on rereading the file); Spring Cloud Vault as a property source (it reads once at startup into the environment, where
the actuator and logs can expose it, and a rotation needs a restart).

The configuration database's pool draws every new connection from `SecretPasswordDataSource`, which reads the
password's reference for that connection; the Vault session (`LifecycleAwareSessionManager`) renews its token on the
shared scheduler (ADR-158) and logs in again with the secret ID file read anew. Metrics `sgc.gateway.secret.reads`,
`.failures`, and `.stale` are tagged by store kind, never by path. Tests use the pinned image `hashicorp/vault`
(maintainer, 2026-12-07).

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~no-internal-telemetry~1`

## Verification

#### ADR-7: Cucumber acceptance tests execute the use-case scenarios
`dsn~cucumber-acceptance-tests~1`

Unit acceptance tests run the scenarios of a domain class, integration acceptance tests the scenarios of a use case (`GatewayCucumberIT` and the composer's own suite), component acceptance tests the scenarios of a domain process.

In the gateway, `DomainClassCucumberTest` runs every `@domain` scenario in the unit-test phase without Spring, and
`GatewayCucumberIT` every other scenario of the gateway's contexts against the running application, with one shared
Spring context (`CucumberSpringConfiguration`). The Cucumber suites run in their own Failsafe execution
(`run-cucumber-suites`, one JVM) and in no other group. A harness feature (`acceptance-harness.feature`) proves the
runner and its trace before the first use case's scenario.

Status: draft

Needs: scn, utest

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-8: Gherkin scenarios are OpenFastTrace scenario items
`dsn~scenarios-are-trace-items~1`

Each scenario declares `@id:scn~<context>.<use-case>-<behavior>~N` and `# Covers:` its requirement and use case; once implemented it adds `# Needs: at`, and the acceptance test's `@When` method carries `[at -> scn~...]`.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-9: Requirements and scenarios are filed by feature, requirement, and use case
`dsn~specifications-filed-by-feature-requirement-use-case~1`

`doc/design/domain/<context>/requirements/<requirement>/<use-case>/scenarios.feature`, indexed by `doc/system_requirements.md` and each `feature.md`; `SpecificationLayoutTest` keeps index and folders the same. A product-wide requirement lives in `doc/design/domain/requirements/global/<requirement>/` and covers `feat~sql-gateway-composer~1`; a security requirement that no context owns lives in `doc/design/domain/requirements/security/<requirement>/` and is listed under "Security Requirements" in `doc/system_requirements.md` (maintainer, 2026-12-08); `SpecificationLayoutTest` checks both groups.

Status: draft

Covers:
- `constr~changeset-driven-development~1`

Needs: utest

#### ADR-10: Actors, business processes, and use cases are OpenFastTrace items
`dsn~actors-processes-use-cases-are-trace-items~1`

`act~`, `bp~`, and `uc~` items: a use case covers its process and its actors, and its scenarios cover it; `ActorProcessUseCaseArchitectureTest` keeps the tables and the items the same.

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-11: Every workflow starts from the facts of the repository and ends with the same handoff
`dsn~workflow-starts-from-facts-ends-with-handoff~1`

Every workflow skill starts with `scripts/workflow-state.py` and ends with the handoff block of the developer guide.

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-12: A changeset passes a planning audit before any code is written
`dsn~planning-audit-before-code~1`

The changeset's `## Planning Audit` reaches `Overall: PASS` on its required gates before implementation starts; `WorkflowArchitectureTest` checks completed changesets.

Status: draft

Covers:
- `constr~changeset-driven-development~1`

Needs: utest

#### ADR-13: Each acceptance criterion is proven by named evidence before the changeset is completed
`dsn~acceptance-evidence~1`

The changeset's `## Acceptance Evidence` names a test, a trace item, or a document for each criterion, all `Verified`.

Status: draft

Covers:
- `constr~changeset-driven-development~1`

Needs: utest

#### ADR-17: ArchUnit tests enforce code-checkable decisions
`dsn~archunit-enforces-decisions~1`

Every code-checkable rule of an ADR has an `*ArchitectureTest` traced with `[utest -> dsn~...]` (`enforce-architecture-rules`).

Status: proposed

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-18: The domain model documents and the Java types are compared by a test
`dsn~domain-model-documents-match-code~1`

Each context's Code Mapping table names the Java type of every model element; `DomainModelSynchronizationArchitectureTest` compares it with the code, Cucumber proves the behavior (`sync-domain-model`).

Status: proposed

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-30: Orientation scenarios set the milestones
`dsn~orientation-scenarios-set-milestones~1`

OS-1, the first event reaches every database: one client, one gateway instance, one reference and one subscriber PostgreSQL database, the Rewind Bank demo end to end with verified replication, travel back in time, replay, evolution, and correction. OS-2, survive an outage of the reference: several instances and the promotion of a subscriber. Every backlog issue names its milestone (`doc/design/processes/orientation_scenarios.md`).

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-31: End-to-end tests are persona stories
`dsn~end-to-end-persona-stories~1`

Each global process has one persona scenario in `doc/end_to_end_testing_scenarios.md` and one test, pending until implemented (`maintain-end-to-end-scenarios`).

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-32: Unconfirmed assumptions are written down
`dsn~written-assumptions~1`

`doc/design/assumptions.md` lists each assumption with the issue that confirms it.

Status: proposed

Covers:
- `constr~recorded-assumptions~1`

#### ADR-33: Global processes reference the domain processes of each bounded context
`dsn~global-processes-reference-domain-processes~1`

`doc/design/processes/` holds the global processes; each context's `processes/` holds its domain processes.

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-35: Integration tests in two JVMs share one database container
`dsn~shared-test-database-container~1`

The integration tests of a module run in groups by the Docker environment they need, one group after another, and each
group in two JVMs at once (Failsafe `forkCount`, `integration-test.fork-count`): first the tests that need only the
one PostgreSQL container every test JVM of a build shares (`SharedTestDatabase`, Testcontainers reuse), then those
tagged `Keycloak`, which share one reused Keycloak container, then those tagged `ReverseProxy`, which start Traefik,
Vault, or another container of their own. `sgc-test-support` provides the framework:

* `BuildLock`: a file lock in `target/` that the test JVMs of one build share, so only one at a time starts a reused
  container or purges the database;
* `OncePerBuildPurge`: purges the shared database at most once per module build, recorded in `target/`, so no JVM
  purges while another JVM's tests use it; a clean build purges again;
* `TestNetwork`: creates `sgc_test_network` and treats a `409 Conflict` as success;
* `DatabaseCollisions`: repeats a test's statement that collided with another JVM's change of roles, grants, or
  schemas (PostgreSQL's `tuple concurrently updated`);
* `FreshDatabaseSetup`: applies exactly the SQL blocks of the user guide's database setup, so the documented setup is
  the one the tests prove;
* `Canary`: a planted value searched for in logs, exception messages, and metrics, the evidence of ADR-136.

The container is started before any `exposeHostPorts`, because port forwarding changes the reuse hash. Tests isolate
by unique names of their own users, roles, and schemas.

The shared container accepts TLS only (`hostssl` in its `pg_hba.conf`, plain text rejected), with a certificate of
`TestCertificateAuthority`, a CA created once per machine under a lock and renewed before it expires; its certificate
names every host a test reaches PostgreSQL or the gateway by, so drivers and the gateway verify it with `verify-full`
as in production (ADR-161, maintainer, 2026-12-08). The shared fixtures pass the CA and the key as `file:` secret
references; a test of its own reads them from Vault.

Status: draft

Needs: impl, utest, itest

Covers:
- `constr~changeset-driven-development~1`
- `thrt~the-gateway-trusts-an-unknown-database~1`

#### ADR-36: C4 diagrams are traceable structural evidence
`dsn~c4-diagrams-as-evidence~1`

The C1-C3 views in `doc/design/c4/` name the modules and items they show; `scripts/check-c4-arc42-oft-sync.sh` keeps them in step.

Status: draft

Covers:
- `constr~architecture-decision-evidence~1`

Needs: utest

#### ADR-37: C4 code views are generated from the Code Mapping and the code
`dsn~generated-c4-code-views~1`

`C4CodeViewArchitectureTest` writes the C4 code views from the Code Mapping tables.

Status: proposed

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-38: A unit-test marker sits on a test that asserts a rule of its decision
`dsn~utest-marker-asserts-rule~1`

`[utest -> dsn~...]` only on a test that fails when the decision is broken.

Status: proposed

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-39: Structure is added to requirements and tests only when it pays off
`dsn~structure-when-it-pays-off~1`

No folder, layer, or abstraction before the code shows it is needed.

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-40: Changed methods stay under CRAP 10 and have no near duplicate
`dsn~crap-limit-no-duplicates~1`

Checked by the local Sonar analysis and the copy-paste detector.

Status: proposed

Covers:
- `constr~architecture-decision-evidence~1`

#### ADR-41: Domain classes with business rules are specified by dom items
`dsn~domain-classes-specified-by-dom-items~1`

`domain/<class>.md` with a `dom~` item and `<class>.feature` with one scenario per rule, tagged `@domain`, run by a domain acceptance test (`specify-domain-classes`): one suite per module (`DomainClassCucumberTest` in the gateway) with the glue `<DomainClass>DomainAcceptanceTest` in the test package of its class.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-45: Every business process diagram is a sound flow
`dsn~sound-process-diagrams~1`

One start, reachable ends, no dead step (`ProcessGraphArchitectureTest`).

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-46: Every process step is a use case, a sub-process, or an actor task
`dsn~process-steps-are-use-cases~1`

`ProcessStepArchitectureTest` checks each step.

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-50: Every use case keeps its acceptance test and fixtures in the folders of its scenarios
`dsn~acceptance-test-fixtures-beside-scenarios~1`

Glue, fixture, and inline file templates of a use case live in the test package of its scenarios (`reconcile-acceptance-tests`).

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-96: Aggregates are tested given events, when a command, then events
`dsn~aggregate-given-when-then-fixture~1`

`sgc-test-support` provides `AggregateScenario.of(Account.class).given(events).when(command).then(events)` and `.thenRefused(errorCode)`, which runs the generated aggregate in memory with the same `AggregateLifecycle` and event-sourcing handlers as production, and checks that replaying the resulting events gives the same state. A domain step definition only translates Gherkin into that fixture. Test data is events, never table rows.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-97: Each kind of trace item is proven at its own test level, by the same scenarios where possible
`dsn~test-levels-by-trace-item~1`

A `dom` scenario runs as a unit acceptance test on the aggregate (`@domain`, ADR-96); a use-case scenario as an integration acceptance test through the generated repositories on the shared PostgreSQL (`@integration`, ADR-35); a scenario that crosses the gateway as a component acceptance test over the wire protocol with a reference and a subscriber database (`@component`); a process as an end-to-end test of personas (ADR-31). One `scenarios.feature` may carry several level tags: each level's Cucumber runner selects its tag and binds its own glue, so the same words are proven in memory and on the real system. A `dsn` is proven by `utest` (unit or ArchUnit) or `itest` tags; every acceptance test names its scenario with `[at -> scn~...]`.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

#### ADR-98: Every database plugin passes one compatibility kit
`dsn~database-plugin-compatibility-kit~1`

`sgc-test-support` holds an abstract suite of the SPI's contract (generated DDL, the append-only guard, validity periods, as-of reads, hash keys, login forwarding, the replication port, channel notification); a plugin's test extends it with its container. A new plugin is supported only when the whole kit passes.

Status: proposed

Covers:
- `constr~database-neutral-core~1`

#### ADR-99: Replay is proven deterministic on generated histories
`dsn~replay-determinism-property-tests~1`

Property-based tests generate random valid command sequences for an aggregate and assert: the stored state equals a replay of the events; `replay(id, upTo)` equals the state valid at that time; `rebuildAll()` changes nothing; a correction followed by a replay equals a history written correctly from the start, or parks exactly the events that break a rule. A shrunk counterexample becomes a Gherkin scenario.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

#### ADR-100: Application and gateway instances are stateless
`dsn~stateless-instances~1`

No instance holds state that is not rebuilt from events: any instance serves any command or session; writes are guarded by the expected version and retried; repeated requests carry idempotency keys; processor work is claimed in the database by segment (ADR-87); only the protocol pins a session to a connection (ADR-85). `StatelessInstanceArchitectureTest` refuses mutable fields in beans outside caches declared as derived, and every lifecycle scenario has a two-instance integration test.

Status: proposed

Covers:
- `constr~horizontal-scalability~1`

#### ADR-122: A context's model is derived from its scenarios by an event-storming timeline
`dsn~models-derived-by-event-storming~1`

Each context keeps `event_storming.md` beside `model.md`: a timeline of actor, command, aggregate, event, policy, read model, and external system, derived from its scenarios (When gives the actor and command, Then the events, Given the earlier events, a "whenever" the policy, a read in Then the read model). Contexts are cut at pivotal events and changes of persona. `EventStormingArchitectureTest` checks that every command and event of `model.md` is on the timeline and every command has an actor.

Status: proposed

Covers:
- `constr~cucumber-executable-specifications~1`

## Project Maintenance

#### ADR-3: Plain Maven plugins keep the build consistent
`dsn~plain-maven-build~1`

The version is the property `revision`; every library version comes from `parent/pom.xml` (the Spring Boot BOM first), every plugin version from its `pluginManagement`. Releases are documented in `doc/changes/changes_<version>.md` (`release`, `manage-issues`).

`scripts/project-files.py` keeps the generated and release files in step with their sources (maintainer, 2026-12-07),
and `check` fails `scripts/local-ci.sh` when one drifts:

* every module's parent is its generated `<module>/sgc_generated_parent.pom` (`generate-poms`), which carries the
  module's URL, source repository, and issue tracker from `parent/pom.xml` and inherits `sgc-parent`; it is never
  edited by hand;
* every completed changeset has its `* GH-<N>: <title>` line in its version's changes file, in the section of its
  GitHub label, and `doc/changes/changelog.md` lists the changes files (`sync-changes`);
* `## Dependency Updates` lists every direct dependency and plugin of every module added, removed, or updated since the
  previous release tag (`dependency-updates`); `update-dependencies` first raises the managed versions to their latest
  minor or patch release;
* a new version gets its changes file, changesets folder, and changelog entry (`new-version`), and a release its date
  (`release-date`).

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-34: Every change is checked locally, and GitHub Actions runs once a day
`dsn~local-checks-daily-ci~1`

`scripts/local-ci.sh --affected` checks the bounded contexts a change touched in about 7 minutes; the Daily CI on `main` runs everything, `Slow` tests included. A pull request has no GitHub checks.

The workflows (maintainer, 2026-12-07, the same set as the reference path): `ci-build.yml` builds and
tests on JDK 25 with Grype, the trace, copy-paste detection, and the coverage gate, builds on JDK 27, and lints the
workflows with zizmor; it stays disabled. `daily-ci.yml` enables it and starts it on `main` once a day, with the
`Slow` tests; `daily-ci-result.yml` reports the result and disables it again. `release.yml` attaches the gateway jar to
a release, started by hand only; `dependencies_check.yml` scans the dependencies weekly; `broken_links_checker.yml`
checks the Markdown links weekly. The generated and release files are kept by `scripts/project-files.py` (ADR-3).

Status: proposed

Covers:
- `constr~changeset-driven-development~1`

#### ADR-49: No internal environment reports telemetry
`dsn~no-telemetry~1`

Scripts, CI, and containers turn off every usage report (`TESTCONTAINERS_CHECKS_DISABLE`), and no request to an external service carries personal data.

Status: draft

Needs: utest

Covers:
- `constr~no-internal-telemetry~1`

#### ADR-54: Modularity and maintainability are measured and never get worse
`dsn~modularity-measured~1`

`ModularityMetricsTest` and the local Sonar ratchet (`scripts/quality-ratchet.py`) report and gate them.

Status: draft

Needs: utest

Covers:
- `constr~architecture-decision-evidence~1`
