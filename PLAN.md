# Plan

## Milestones

* **OS-1, the first event reaches every database** (`doc/design/processes/orientation_scenarios.md`). It includes:
  * event sourcing composed with the client library Semantic Graph Composer: its annotations, the model generated from
    the specification, generated SQL and migrations, strict event sourcing, replay, and raw-SQL queries;
  * the gateway: pass-through with the client's own login and token logins, its own configuration in a replicable schema,
    message translation, channels, and replication to a subscriber with chained checksums;
  * evolution without breaking changes, and corrections by rewind and replay;
  * Rewind Bank end to end.
* **OS-2, survive an outage of the reference database.** Several instances, the promotion of a subscriber,
  snapshots, and partition maintenance; forgetting personal data in every copy (maintainer, 2026-12-08: no
  OS-1 issue needs it); views in asynchronous writes, the catalog of database connections, and the further integration
  patterns of process managers.
* **OS-3.** Extension syntax in the gateway (`AS OF TIMESTAMP`, `FROM STREAM`); audit-ledger schemas, comparing the functions replicated writes call on every database, and sharded replicable virtual schemas and sharded exclusive replicable virtual schemas.

## How the work is driven

Rewind Bank (`doc/demo/rewind-bank/`) is the driving example: every OS-1 issue has a `## Demo Slice` that must work at
its test level (`doc/design/testing_strategy.md`). The OS-1 story ends with dead letters and travel back in time.

## Delivery sequence

**Next issues:** `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`, `batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction`, `keep-a-dead-letter-log-of-the-transaction-logs-apply`, `compact-the-transaction-log-into-day-objects`, `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`, `check-the-provided-grants-at-readiness-and-report-health`, `replicate-a-replicable-schema-to-a-subscriber-database`, `create-an-exclusive-replicable-virtual-schema-based-on-a-postgresql-schema`, `verify-every-replicated-transaction-by-a-chained-checksum`, `write-the-threat-model`, `define-degraded-operation-when-a-dependency-is-unavailable`, `build-the-rest-api-foundation-with-problem-details`, `secure-the-administration-api-with-keycloak-roles`, `accept-any-openid-connect-provider`, `prove-http2-through-traefik-on-jetty`, `rotate-secrets-and-keys-without-a-restart`, `log-the-gateways-own-users-in-with-tokens-and-guide-the-cutover`

The line above names the next issues in order, in three phases, all three in OS-1, which ends with working demos
(maintainer, 2026-12-09: "we should still have a working demo in OS-1"; "first you need a working
prototype, that supports asynchronous SQL with asynchronous transactions, then the implementation of replicable virtual
schema, which replicates using transaction log, and then we must extend it for event-sourcing ... first we must lay
the foundation, and then build on top of it"):

1. **A working prototype:** Java, Python, and Go clients use the gateway as their PostgreSQL, logging in with their own
   Keycloak token, with asynchronous SQL and asynchronous transactions (`declare-each-schemas-configuration-and-route-statements-by-it` to `run-long-reads-asynchronously-and-fetch-their-results-later`).
2. **Replicable virtual schemas on a transaction log** (`run-one-raft-group-over-the-gateways-instances` to `verify-every-replicated-transaction-by-a-chained-checksum`).
3. **Event sourcing on top, with Semantic Graph Composer as the client library** (maintainer, 2026-12-17), after the enablers (`write-the-threat-model` to `log-the-gateways-own-users-in-with-tokens-and-guide-the-cutover`): the lowest-numbered OS-1 issue still in
   the backlog, starting with `save-and-load-an-aggregate-with-a-generated-repository` (its gap review and planning
   audit are done) and `adopt-semantic-graph-composer-in-the-demos-and-retire-sgc-composer`; the library's annotations,
   generated repositories, generated SQL, time-series schemas, and the demos, which close OS-1.

**OS-2 starts with the production-like environment (maintainer, 2026-12-12):**
`define-and-prove-the-products-quality-goals-on-load-profiles`, then
`find-where-a-large-results-chunk-waits-and-close-the-gap-to-direct`, before the partition groups and the sharding
demos; benchmarks beyond a quick comparison run there, not on a development machine.

Synchronized with the reference project's implemented issues on 2026-12-17 (`follow-the-reference-project`).

**The JDBC driver first (maintainer, 2026-12-10):** `sgc-jdbc` is the main client, needed as soon as possible so that
its defects are found early and real data is benchmarked before the demo; its chain (provider SPI, WebSocket protocol,
driver, benchmark) comes right after the PostgreSQL protocol, ahead of the DBA fixtures, the leader-only jobs, and the
Keycloak roles, none of which it depends on.

The next issue is the first of the line still in the backlog. In phases 1 and 2 the gateway keeps its configuration in
plain SQL tables, also in phase 3 (ADR-77), and an issue of these phases depends on no phase-3 issue; its gap review
replaces such a dependency with the simplest mechanism that works. Each plan follows the reference project's progress
(`follow-the-reference-project`).

Done: GH-1 `bootstrap-the-spec-driven-project` (skills, document layout, Maven modules, scripts, Daily CI,
the architecture tests, the gateway on Jetty with HTTP/2, and the specification and backlog of OS-1). GH-4
`adopt-the-spring-platform-and-the-general-architecture-tests` (module events with retries and dead letters, the
module views, the OpenAPI document, and the general architecture tests). GH-6 `register-background-jobs-and-purge-old-records`
(both registrars of periodic jobs on the shared scheduler, the scheduler's watchdog in liveness, `/actuator/jobs`, and
the record purge). GH-8 `read-every-secret-through-secret-references-from-vault` (error codes with mitigations, and
secret references read from Vault or mounted files at the moment of use). GH-11 `share-one-postgresql-container-across-test-jvms` (one PostgreSQL
container per build for every test JVM, the shared test network, and the Failsafe groups by Docker environment). GH-13
`share-a-real-keycloak-and-vault-in-the-test-environment` (the realm `sgc` of Rewind Bank, the demo's Keycloak, and one
shared Keycloak for the machine's tests, beside Vault on the test network). GH-15 `probe-which-protocol-postgresql-drivers-speak` (what the JDBC driver, psycopg, pgx, and `psql` send through a
proxy that ends TLS; the gateway presents the reference database's own certificate, so channel binding passes, ADR-161). GH-17 `probe-postgresqls-openid-login` (PostgreSQL 18 with Percona's `pg_oidc_validator` logs in pgx, `psql`,
and psycopg with Keycloak tokens, maps their subject to a role whose grants decide, and checks no audience, so the realm
gives the database its own scope, ADR-164). GH-19 `describe-aggregates-with-annotations-and-compile-a-domain-schema` (the
composer's annotations and its annotation processor write the domain schema of Rewind Bank's `Account` into its jar,
with domain types inferred or declared, and refusals with error codes, ADR-72). GH-21
`generate-the-event-state-and-outbox-tables-in-the-dialect-of-a-plugin` (the database SPI's `SqlDialect` and the
PostgreSQL plugin generate one migration per aggregate, `V1_<n>__sgc_<aggregate>.sql`, with the time-partitioned event
table, the stream, state, idempotency, and outbox tables; Rewind Bank's `account` and `transfer`, ADR-56, ADR-70). GH-25
`declare-each-schemas-configuration-and-route-statements-by-it` (one statement router decides every route from the
schemas' configurations in `sgc_gateway_schema`, read on every transaction; the PostgreSQL plugin's own ANTLR grammar
analyzes statements behind `StatementAnalyzer`; a route without its path is refused with `E-SGC-20`, ADR-177, ADR-178).
GH-27 `pass-postgresql-statements-through-with-the-clients-own-login` (the PostgreSQL protocol on its own connector of
the instance's Jetty server; the plugin relays each session with the client's own login to the reference its `database`
names, ends TLS with the database's own certificate for channel binding, and refuses a statement without its path with
`0A000`; the JDBC driver, psycopg, pgx, and `psql` get PostgreSQL's own answers, ADR-57, ADR-58, ADR-161).
GH-29 `declare-gateway-schemas-with-sql` (the gateway's own ANTLR grammar recognizes `CREATE`, `DROP`, and `SHOW
GATEWAY SCHEMA` statements, which the plugin answers in PostgreSQL's simple and extended protocol; a declaration is
decided in the client's own session by its role's ownership, written with its audit, and refused with an error code
and a mitigation otherwise, ADR-66, ADR-173).
GH-31 `log-in-with-an-openid-token-through-the-postgresql-protocol` (a client gives its Keycloak token as the password;
the gateway checks it through the pluggable identity provider and forwards it as SASL OAUTHBEARER, where PostgreSQL's
validator and `pg_ident.conf` decide; `password-logins=client-secret` exchanges a client ID and secret for the client's
token and renews it; a session ends when its token expires, ADR-58, ADR-61, ADR-169).
GH-33 `serve-the-postgresql-protocol-through-traefik-and-drain-it` (the protocol through Traefik's own TCP entry
point with TLS passed through; at most `max-sessions` sessions per instance, one more refused with `53300`; a drain
ends idle sessions at once with `57P01` and lets a transaction finish; counters of sessions and logins; the gateway's
own certificate by default, with a warning when an instance holds a database's key, ADR-161, ADR-181).
GH-35 `define-a-pluggable-database-provider-spi` (every database interaction behind `DatabaseProvider`, found by
`ServiceLoader` from the plugin jars; PostgreSQL as the first provider on its own JDBC driver with a password or a
Keycloak token; a missing, failing, or duplicate provider refuses the start with an error code; the providers in
readiness; a compatibility kit every provider passes; integration-test runs start without earlier Failsafe
summaries, ADR-151).
GH-37 `serve-the-gateways-database-neutral-protocol-over-websocket` (the gateway's own protocol on `/ws/v1` behind
Traefik's own entry point: password, token, and client-secret logins, statements, chunked fetches, batches, prepared
statements, transactions, metadata, and cancel on the provider SPI; browser origins, a first message other than
`login`, and oversized messages refused; the session limit and drain shared with the PostgreSQL protocol; a fast client
slowed down instead of ended; autocommit results read with a cursor, ADR-152, ADR-185 to ADR-187). GH-39
`connect-with-the-jdbc-driver` (`sgc-jdbc`, a JDBC driver of its own over the gateway's WebSocket protocol, with token
and client-secret logins, PostgreSQL's options, cancel, and a self-contained jar; the conformance corpus against
PostgreSQL's own driver; idle autocommit results released or closed and counted, ADR-153, ADR-187, ADR-192). GH-41
`benchmark-sgc-jdbc-against-postgresqls-driver-with-rewind-bank-data` (seven client paths on Rewind Bank's data at two
volumes; it found and fixed zoned times through the gateway, a 42 ms delay per statement, one write per row in the
relay, and a configuration read per statement; routing from a snapshot, ADR-193, ADR-194). GH-43
`log-in-with-sgc-jdbc-through-traefik-and-keycloak-and-reconnect` (token, token-supplier, and client-secret logins
through Traefik and the real Keycloak, refusals that teach, reconnect only between statements to the next host or
through Traefik's health check, a statement in flight never sent twice, prepared statements and attributes restored,
ADR-195). GH-45 `use-dbeaver-and-cloudbeaver-with-sgc-jdbc` (DBeaver with the user guide's template, checked by hand;
CloudBeaver Community Edition through a plugin of our own, `sgc-cloudbeaver`, proven through its API with a password, a
token, the navigator, a query, and a grid edit; a wrong password refused with `E-SGC-58`; a lost commit reported as
`08007`, ADR-199). GH-47 `bring-large-results-and-batches-through-the-gateway-close-to-the-direct-baseline` (the gateway
reads and encodes a result's next chunks ahead and answers a ready one at once, the driver keeps two fetches on their
way, `fetchesAhead`, and reads rows as plain values; `sgc-jdbc`'s large result from 351 ms to 72 ms against 39 ms
direct, its batches at 82%; the rest of the gap goes to the production-like profile of OS-2). GH-49 `keep-objects-in-s3-compatible-storage-behind-one-port` (the module
`sgc-object-storage`: one port with a conditional create that lets exactly one of two writers win, on a directory and
on SeaweedFS or Amazon S3; one contract test for all three; credentials as secret references; SeaweedFS in Compose;
Kafka-style batches appended 440,000 events a second to SeaweedFS, which led to ADR-204, the event history as a log in
object storage). GH-60 `authorize-clients-with-keycloak-roles-and-postgresql-grants` (Keycloak admits by
`sgc-gateway-client` at token logins, renewals, and before a password login is relayed; each instance ends the open
password sessions of a disabled account; refusals look like a wrong password; PostgreSQL's grants decide, ADR-145).
GH-62 `refuse-every-failed-protocol-login-alike-and-end-a-disabled-clients-session` (every refused client-secret
login answers like a wrong password, `E-SGC-81`; a disabled client's open session ends at its next renewal).
GH-64 `log-in-with-a-refresh-token` (a person's refresh token as the password, exchanged and renewed with the newest
one, ADR-205; refusals `E-SGC-82` to `E-SGC-84`; idle protocol sessions keep their own idle timeout).
GH-66 `check-buffered-writes-against-cached-structures-at-intake` (a buffered schema's writes checked against cached
structures read with a catalog login, refused only with PostgreSQL's certain SQLSTATE, `E-SGC-85` to `E-SGC-89`,
ADR-206 to ADR-208; nesting limited before parsing).
GH-68 `infer-types-and-cache-the-analysis-at-intake` (the types and literals a write assigns, refused only with
PostgreSQL's certain `42804`, `22P02`, `22003`, `22001`, `E-SGC-91` and `E-SGC-92`; each text parsed once, ADR-209).
GH-70 `buffer-asynchronous-writes-of-a-schema-in-the-gateway` (asynchronous transactions answered once durable in the
schema's write log on object storage and applied by the leader in batches with a savepoint each; dead letters with a
notice to the writing session, a backlog limit, retention of applied batches; ADR-149, ADR-150, ADR-180, ADR-210,
ADR-211).
GH-74 `remove-pass-through-declarations-and-require-an-existing-schema` (a schema needs no declaration: `CREATE GATEWAY
SCHEMA` and `DROP GATEWAY SCHEMA` refused with `E-SGC-118`, pass-through rows removed by migration V6 and at every start
with their audit; `SHOW GATEWAY SCHEMAS` lists only what the client's role may use, ADR-173).
GH-76 `end-a-buffered-registration-when-its-schema-is-gone` (the leader ends the registration of a schema the apply
login can no longer use once its log is applied, with an audit row and `W-SGC-119`; a one-table refusal ends nothing;
the next write registers it again, ADR-149).
GH-78 `steady-the-readiness-and-raft-rejoin-tests` (a peer that lost its storage leaves the group before it starts and
rejoins as a listener, which the leader now fills; the tests wait for readiness and the apply with short intervals of
their own).
GH-80 `read-your-asynchronous-writes-in-the-same-session` (a statement waits until the session's own asynchronous
writes into the schemas it names are applied, up to `sgc.gateway.buffer.read-your-writes-timeout`; a late read runs
with `W-SGC-120`, any other statement is refused with `E-SGC-121`; ADR-180).
GH-82 `decide-asynchronous-writes-by-grant-snapshots` (the leader records each buffered schema's grants in the instance
group when they change; intake refuses an asynchronous write the session's role may not make, `E-SGC-122` to `126`,
and reads the grants at once when the snapshot is missing, old, or lacks the table; ADR-146).
GH-84 `refuse-a-resend-that-is-not-the-same-transaction` (a key belongs to its first transaction's digest of statements,
values, search path, and role; the same transaction is answered `W-SGC-96`, another is refused with `22023` and
`E-SGC-131`, which names the key only; ADR-149).
GH-86 `record-asynchronous-writes-that-changed-no-row` (each commit's row counts per statement in `apply_batch` and on
the applied entry of the instance group, the last 100,000 kept; `W-SGC-132` and `sgc.gateway.apply.unchanged-writes`
for a statement that changed no row; ADR-210).
GH-88 `keep-an-asynchronous-transaction-after-a-committed-synchronous-one` (the PostgreSQL session relay decides a
named statement again at each `Bind`, so a `COMMIT` pgjdbc prepared at an earlier commit ends held asynchronous writes
through the gateway; DB-12).
GH-92 `show-the-outcome-of-an-asynchronous-transaction` (`SHOW GATEWAY OUTCOME '<key or transaction ID>' [WAIT]`
answers from the instance group: `buffered`, `applied` with row counts, or `dead letter` with SQLSTATE and `W-SGC-97`;
a key answers only its own role; the last 100,000 transactions are known; the user guide's version guard).
GH-94 `confirm-a-grant-refusal-by-a-fresh-catalog-read` (a write the grant snapshot refuses is decided again by a
fresh catalog read, at most once per schema and instance per `snapshot-min-interval`, 1 s; a failed read keeps
`E-SGC-122` and logs `W-SGC-129`; the flaky grant-snapshot scenario waits for its own refresh).
GH-96 `order-buffered-writes-with-producer-sessions-and-deadlines` (a producer names itself, its epoch, and its
sequence number in the marker; the instance group takes its writes into a schema only in sequence, refuses a gap
(`E-SGC-135`), a taken number (`E-SGC-136`), a fenced epoch (`E-SGC-137`), and a write beyond the group-wide in-flight
limit (`E-SGC-138`); a write past its `deadline` becomes a dead letter (`57014`, `W-SGC-139`)).
GH-98 `write-synchronously-and-asynchronously-with-three-clients` (Java, Python with psycopg, and Go with pgx choose
the write mode per transaction by the marker; WebSocket sessions are decided as on PostgreSQL's protocol, with
`warnings` and `getWarnings()`; the user guide's examples, migration, and producer resend run as scenarios; a new
write log no longer waits on the keys of an earlier one).
GH-100 `run-long-reads-asynchronously-and-fetch-their-results-later` (`sgc.submit_query` answers a query ID at once;
the read runs on a second session of the client's own login into a result table that any instance follows, pages, and
cancels, also through `sgc-jdbc`; results stay until `result-ttl`; relayed passwords, short-lived tokens, and role
changes are refused with a mitigation; a stopped instance's read fails after its lease).
GH-102 `prove-that-logical-decoding-reveals-every-change-of-a-postgresql-table` (logical decoding reports every row
change with its commit time but no role; the gateway's own commits carry a replication origin; change capture is three
optional parts of a database provider, proven by `ChangeCaptureCompatibilityKit` and implemented for PostgreSQL;
ADR-212 stops a database of an exclusive replicable virtual schema on a direct write by default, ADR-213).
GH-104 `create-an-exclusive-replicable-virtual-schema` (`CREATE` and `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA`
on a reference and its subscribers; the DBA provides an empty schema owned by a role whose only writer is the apply
login; each database's state is shown and turns readiness down when another writer appears; writes wait for the
transaction log; a login that may act as the apply login is the operator's trust, ADR-154).
GH-106 `pin-non-deterministic-values-and-refuse-what-cannot-be-replicated` (a write into an exclusive replicable
virtual schema is rewritten into typed slots by its database provider: one acceptance time per write, drawn values and
the session's login and schema pinned; what cannot be kept the same is refused with what to write instead, logged, and
counted; `/* sgc: preview */` shows the rewrite; only a member, without its privileges, of a writer role may write,
ADR-214).
GH-108 `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` (a declared exclusive replicable virtual
schema takes writes and structure changes through its own log in object storage, applied once and in log order to the
reference and every subscriber, under the owner role; a constraint violation answers PostgreSQL's SQLSTATE and names
no value; a damaged chunk halts the log until it is restored; a former leader is fenced; a drop keeps the log, ADR-156).
GH-111 `batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction` (a transaction that changes more
rows than the apply's limit is a dead letter at apply; a schema whose oldest unapplied transaction waits too long is
measured and warned of once; the leader keeps one apply session per database for its term; a write whose deadline
passes while its batch waits never runs late; each transaction is applied exactly once after a failed commit, a stop,
or a former leader's apply).
GH-113 `keep-a-dead-letter-log-of-the-transaction-logs-apply` (every database follows the reference's dead letters,
also when it is far behind and after a restart; a copy that fails what the reference applied waits and warns instead of
diverging; an outage or a former leader never makes a dead letter; `RETRY GATEWAY DEAD LETTER` applies a repaired dead
letter once on every database; dead letters are deleted after their retention and counted before it).
GH-115 `compact-the-transaction-log-into-day-objects` (an exclusive schema's log moves into chained per-log objects
under `logs/` and outlives the write log's retention; a database restored from an old backup replays from its restored
position; a lost index is rebuilt from the per-log objects, and a gap or a broken chain refuses the rebuild).

Planned, in order: [`doc/backlog/`](doc/backlog/) `001` to `025` with their dotted issues for OS-1, then `026` to `030`; `031` to `044` later (`018.5`, time-series schemas, is OS-1).
