# User Guide

The user guide grows with each issue and gets a ten-minute path per persona with Rewind Bank
(`run-the-first-orientation-scenario-with-rewind-bank`).

* **Developers:** annotate or specify your aggregates, add `sgc-composer` as an annotation processor with
  `-Asgc.database=postgresql`, and use the generated repositories. Choose per transaction whether a write is answered
  by the database or once it is durable, from Java, Python, or Go:
  [Write synchronously or asynchronously](write-synchronously-or-asynchronously.md). Preview how the gateway keeps a
  write into an exclusive schema the same on every database: [Write an exclusive schema](write-an-exclusive-schema.md).
* **DBAs:** the setup SQL of roles, grants, and schemas for the gateway and its clients, and the settings of managed
  PostgreSQL, in [Set up the database](set-up-the-database.md); token logins in
  [Log in with an OpenID token](log-in-with-an-openid-token.md).
* **Analysts:** connect any PostgreSQL tool to the gateway's host, or a JDBC tool with the gateway's own driver
  ([Connect with the JDBC driver](connect-with-the-jdbc-driver.md)). Read `<aggregate>_event` and `<aggregate>_state`,
  and use `WHERE valid @> timestamptz '...'` for the state as of a time. Run a report that reads for minutes without
  holding a connection open: [Run long reads](run-long-reads.md).
* **Administrators:** the admin REST API, health, and the audit.
* **Provider authors:** support another database with a provider of your own:
  [Write a database provider](write-a-database-provider.md).

## Describing aggregates with annotations

Annotate an aggregate and its events, and add `sgc-composer` and a database plugin as annotation processors: every
build writes the domain schema, `META-INF/sgc/domain-schema.json`, and the migrations of your tables into your jar.
Rewind Bank's `Account` (`sgc-demo`):

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
        <annotationProcessorPaths>
            <path>
                <groupId>net.skycomposer.sgc</groupId>
                <artifactId>sgc-composer</artifactId>
                <version>${sgc.version}</version>
            </path>
            <path>
                <groupId>net.skycomposer.sgc</groupId>
                <artifactId>sgc-database-postgresql</artifactId>
                <version>${sgc.version}</version>
            </path>
        </annotationProcessorPaths>
        <compilerArgs>
            <arg>-Asgc.database=postgresql</arg>
        </compilerArgs>
    </configuration>
</plugin>
```

```java
@Aggregate("account")
public class Account {
    @AggregateId private String accountId;
    @Field private String owner;
    @Field(type = "DECIMAL(12,2)") private BigDecimal balance;
    @Field private boolean needsDecision;
}

@DomainEvent(aggregate = "account", channels = "ledger")
public record AccountOpened(String accountId, String owner) {}
```

The schema names each aggregate with its identity and fields, and each event with its version, its aggregate, its
fields, and its channels:

```json
{
  "aggregates" : [ { "name" : "account", "identity" : { "name" : "accountId", "type" : "TEXT" },
                     "fields" : [ { "name" : "owner", "type" : "TEXT" }, { "name" : "balance", "type" : "DECIMAL(12,2)" }, ... ] } ],
  "events" : [ { "name" : "AccountOpened", "version" : 1, "aggregate" : "account", ..., "channels" : [ "ledger" ] } ],
  "channels" : [ "ledger" ]
}
```

A domain type is `TEXT`, `INTEGER`, `DECIMAL(p,s)`, `BOOLEAN`, `TIMESTAMP`, `UUID`, or `JSON`. `@Field` without a type
infers it from the Java type; a `BigDecimal` always names its precision and scale. A field the composer cannot store
fails the build, reported on that field, with every refusal of the build at once and nothing written:

```text
E-COMP-3: The decimal field 'Account.balance' names no precision and scale. Declare them, for example @Field(type = "DECIMAL(12,2)").
```

### The generated tables

The build also writes one migration per aggregate into `db/migration/sgc/`, numbered by the aggregates' names
(`V1_1__sgc_account.sql`, `V1_2__sgc_transfer.sql`). You write no DDL. Each migration creates, for PostgreSQL:

| Table | What it holds |
|---|---|
| `account_event` | every event, append-only, the only source of truth; partitioned by `recorded_at` by month, with the next 12 months and a default partition |
| `account_stream` | one row per account with its current version, so two saves of the same version never both commit |
| `account_state` | every state of every account with its validity period `valid`, one typed column per field (`balance numeric(12,2)`) |
| `account_idempotency` | the client keys of saves already made |
| `account_outbox` | the events still to send to their channels |

Domain types become `text`, `bigint`, `numeric(p,s)`, `boolean`, `timestamptz`, `uuid`, and `jsonb`. Run the
migrations with a Flyway instance of their own, apart from your application's migrations, with
`locations=classpath:db/migration/sgc` and the history table `table=sgc_schema_history`.

The state tables need the PostgreSQL extension `btree_gist`, which the DBA creates once per database with the roles and
grants: `CREATE EXTENSION btree_gist;`. Without it, the migration stops before it changes anything:

```text
E-PG-1: The extension btree_gist, which the state tables' validity periods need, is not installed. Ask the DBA to run 'CREATE EXTENSION btree_gist' in this database, then run the migration again.
```

A build without a database plugin, or with one that is not on the annotation processor path, writes nothing:

```text
E-COMP-7: No database plugin of the name '' is on the annotation processor path; available: postgresql. Add a database plugin, such as sgc-database-postgresql, to the annotation processor path and choose it with -Asgc.database=<name>.
```

## Connecting through the gateway

A client connects to the gateway as to its PostgreSQL database and changes the host and port: the same driver, the
same login, and `sslmode=verify-full`. The gateway forwards the client's own login to the database, which
authenticates it; the gateway has no login of its own for a client's session. By default the gateway presents a
certificate of its own, so a password client adds `channel_binding=disable` (`channelBinding=disable` in JDBC), and a
token client changes nothing else; see "Choosing the certificate" below. What works, statement by statement and driver by driver, is on the page
[Works exactly as with PostgreSQL](works-exactly-as-with-postgresql.md).

```shell
psql "host=gateway.bank.example port=5432 dbname=rewind-bank user=teller sslmode=verify-full sslrootcert=gateway-ca.pem channel_binding=disable"
```

```text
jdbc:postgresql://gateway.bank.example:5432/rewind-bank?sslmode=verify-full&sslrootcert=gateway-ca.pem&channelBinding=disable
```

The login's database names the reference database: `rewind-bank` reaches the reference of that name, and a database
that names no reference goes to the default reference under its own name. The gateway accepts encrypted connections
only (`E-PG-4` otherwise), and refuses a reference whose certificate is not signed by the configured CA or does not
name its host (`E-PG-2`), or that it cannot reach (`E-PG-3`).

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.protocol.port` | `5432` | the port of the protocol connector, a second connector of the gateway's Jetty server |
| `sgc.gateway.protocol.keystore` | none | a secret reference to the PKCS12 key store of the certificate the connector presents, base64-encoded: the gateway's own (recommended) or a reference database's; the connector starts only when it is set |
| `sgc.gateway.protocol.keystore-password` | none | a secret reference to the key store's password |
| `sgc.gateway.protocol.upstream-trust` | none | a secret reference to the PEM certificates of the CA that signed the reference databases' certificates |
| `sgc.gateway.protocol.login-timeout` | `10s` | how long connecting to a reference database and its login may take |
| `sgc.gateway.protocol.idle-timeout` | `1h` | how long a session may stay idle before the gateway closes it; keep a connection pool's maximum lifetime below it |
| `sgc.gateway.references.<name>.url` | none | where reference `<name>` is: `<provider>://<host>:<port>/<database>`, such as `postgresql://db:5432/bank`; the scheme names its [database provider](write-a-database-provider.md), which must be installed, or the instance refuses to start with `E-SGC-49` |
| `sgc.gateway.protocol.max-sessions` | `10000` | the most protocol sessions one instance takes; each holds one database connection, so size it with the database's `max_connections` |
| `sgc.gateway.protocol.drain-timeout` | `20s` | how long a session in a transaction may still run when its instance shuts down; above 20s, raise `spring.lifecycle.timeout-per-shutdown-phase` and the pod's grace period with it |

### Choosing the certificate

The certificate in `sgc.gateway.protocol.keystore` decides what a compromised gateway instance could take, and what
clients change. The gateway's own certificate is the safest choice and costs nothing in speed:

| Certificate the connector presents | What a compromised instance could take | What clients change | Cost |
|---|---|---|---|
| the gateway's own (recommended) | no database key and no reusable password: SCRAM is relayed, and a token works only at the database | password clients add `channel_binding=disable`; token clients nothing | none |
| a reference database's own | that database's private key, to impersonate it to every client, also those that connect directly | nothing but the host | none; rotate the database's key after any suspected compromise |

With the gateway's own certificate, a password client that keeps channel binding on (`prefer`, the driver's default,
or `require`) is refused with `E-PG-9`, whose mitigation names `channel_binding=disable` and token logins. The gateway
compares the two certificates when it connects to each reference: when it presents a database's own, it warns once per
reference with `W-SGC-45` in its own log, and with `W-SGC-46` at every start when
`sgc.gateway.protocol.password-logins` is `client-secret`, because clients' reusable secrets then pass through it.
Nothing leaves the installation: the warnings are only in the operator's log.

### When an instance is full or shuts down

A full instance refuses one more session the way PostgreSQL refuses one connection too many, so your connection pool
tries again, ideally through another instance. An instance that shuts down stops taking sessions, ends the idle ones at
once, and lets a transaction commit within the drain timeout; your pool sees PostgreSQL's own answer to a shutdown and
reconnects to a running instance:

```text
FATAL: E-SGC-42: This gateway instance is shutting down. Reconnect: the new connection goes to a running gateway instance.
```

| What happened | SQLSTATE | Error code |
|---|---|---|
| the instance already serves `sgc.gateway.protocol.max-sessions` sessions: run more instances or raise the limit | `53300` | `E-SGC-41` |
| the instance shuts down: reconnect | `57P01` | `E-SGC-42` |

Each instance counts its protocol sessions, so you see when to add instances or why logins fail:

| Meter | Tags | What it shows |
|---|---|---|
| `sgc.gateway.protocol.sessions.open` | `protocol`: `postgresql` or `websocket` | the open sessions of the instance; both protocols together count against `sgc.gateway.protocol.max-sessions` |
| `sgc.gateway.protocol.sessions.refused` | `protocol`; `reason`: `limit` or `drain` | the sessions the instance refused |
| `sgc.gateway.protocol.logins` | `protocol`; `kind`: `password`, `token`, or `client-secret`; `outcome`: `accepted` or `refused` | the logins, with their outcome |
| `sgc.gateway.ws.idle-cursors` | `outcome`: `released` or `closed` | the WebSocket results whose clients stopped reading them: `released` kept their rest in memory, `closed` were above `sgc.gateway.ws.idle-cursor-max-bytes`; many `closed` mean the limit is too small for your readers |

The meters are in the instance's Micrometer registry. The actuator does not publish them by default; to read them over
HTTP, add `metrics` to `management.endpoints.web.exposure.include` on the internal network only:

```shell
curl http://gateway:8080/actuator/metrics/sgc.gateway.protocol.sessions.open
{"name":"sgc.gateway.protocol.sessions.open","measurements":[{"statistic":"VALUE","value":42.0}],...}
```

### The gateway's own protocol over WebSocket

Besides PostgreSQL's protocol, the gateway speaks a protocol of its own that is the same for every database: one JSON
message per command, on `wss://<gateway>:8765/ws/v1`, through a Traefik TCP entry point of its own with TLS passed
through. A driver logs in with a database password, an access token, or a client's secret, and runs SQL, batches,
prepared statements, and transactions; large results come in chunks:

```json
{"command": "login", "protocolVersion": 1, "database": "rewind-bank", "user": "teller", "password": "..."}
{"status": "ok", "responseData": {"protocolVersion": 1, "provider": "postgresql", "sessionId": "..."}}
```

Its sessions share the instance's session limit and drain with PostgreSQL's protocol. Every command and answer is in
[the protocol document](../api/websocket-protocol-v1.md). A Java application or a JDBC tool connects with the gateway's own JDBC
driver: [Connect with the JDBC driver](connect-with-the-jdbc-driver.md).

The gateway decides a session's statements as on PostgreSQL's protocol: the `/* sgc: async */` marker,
`SET sgc.write_mode`, and the write log apply alike, and an answer carries the gateway's warnings, such as
`W-SGC-96`, in its `warnings`, which `sgc-jdbc` returns from `getWarnings()`. The gateway's own statements answer
here too, their values as text, such as the long reads of [Run long reads](run-long-reads.md); those that ask the
session about its schemas, `SHOW GATEWAY SCHEMAS` and `SHOW GATEWAY OUTCOME`, run on PostgreSQL's protocol only for
now (`0A000`, `E-SGC-154`).

| Setting | Default | What it does |
|---|---|---|
| `sgc.gateway.ws.port` | `8765` | the port of the protocol's TLS connector, with the protocol's certificate (`sgc.gateway.protocol.keystore`) |
| `sgc.gateway.ws.max-message-size` | `1048576` | the largest message a client may send, in bytes; a larger one ends the session with `E-SGC-53` |
| `sgc.gateway.ws.max-waiting-size` | `4194304` | the most bytes of a session's messages that may wait for their answers; above it, or at 1024 waiting messages, the gateway stops reading the session's messages until answers went out, so a fast client is slowed down instead of cut off |
| `sgc.gateway.ws.idle-timeout` | `1h` | how long a session may stay silent before the gateway closes it |
| `sgc.gateway.ws.idle-cursor-timeout` | `30s` | how long a client may leave an autocommit result unread before the gateway keeps its rest in memory and ends the transaction that held it |
| `sgc.gateway.ws.idle-cursor-max-bytes` | `16777216` | the most bytes of such a rest the gateway keeps; above it, the result is closed, and the client's next fetch gets SQLSTATE `54000` and `E-SPI-6` |
| `sgc.gateway.ws.allowed-origins` | empty | the web pages (`https://host`) whose browsers may open the protocol; a handshake from any other page is refused with HTTP 403 and `E-SGC-50`, and drivers send no origin |

A client can also log in with an OpenID access token of the identity provider as its password: the DBA's setup, the
gateway's settings, and the refusals are on the page [Log in with an OpenID token](log-in-with-an-openid-token.md).

## Schema configurations and routes

The gateway routes every statement by the schemas it names. A schema without a configuration passes through unchanged to
its reference database, so nothing needs declaring. A configuration says how the gateway treats one schema:

| Mode | A read | A write or a structure change |
|---|---|---|
| none | goes unchanged to the schema's reference | goes unchanged to the schema's reference |
| `BUFFERED` | goes unchanged to the schema's reference | is refused with `E-SGC-20` until buffered writes arrive |
| `REPLICABLE` | goes unchanged to the schema's reference | is refused with `E-SGC-20` until replication arrives |
| `EXCLUSIVE_REPLICABLE` | goes unchanged to the schema's reference | goes into the schema's transaction log and is applied to every database ([Write an exclusive schema](write-an-exclusive-schema.md)) |

### Schemas need no declaration

The DBA creates each schema with its roles and grants ([Set up the database](set-up-the-database.md)), and the gateway
passes it through to your session's reference: nothing needs declaring. The gateway registers a schema as `BUFFERED` at
its first asynchronous write. A schema that only the gateway writes, on its reference and its subscribers, is declared
with `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA` (below); the replicable declarations that exist already stay, and are
listed.

`CREATE GATEWAY SCHEMA` and `DROP GATEWAY SCHEMA` were removed: the gateway refuses them with SQLSTATE `0A000`, inside
a transaction or not, and changes nothing.

```text
ERROR:  E-SGC-118: 'CREATE GATEWAY SCHEMA' was removed: a schema needs no declaration. Ask the DBA to create the schema
with its grants. The gateway passes every schema through, and registers it at its first asynchronous write.
```

The upgrade removes the pass-through declarations of earlier releases, each with an audit row by `migration V6` in
`sgc.sgc_gateway_schema_audit`. During a rolling upgrade, a pass-through declaration that an instance of the earlier
release still writes changes no route and is not listed; the next instance that starts removes it, with an audit row by
`gateway start`.

`SHOW GATEWAY SCHEMAS` lists the registrations and declarations of your session's reference that your role may use
(`USAGE` on the schema, as PostgreSQL decides in your own session), and names who declared one only when that is you:

```sql
SHOW GATEWAY SCHEMAS;
```

```text
  schema  |         mode         |  reference  | declared_by |         declared_at         |                  databases
----------+----------------------+-------------+-------------+-----------------------------+--------------------------------------------
 accounts | BUFFERED             | rewind-bank | teller      | 2026-12-16T10:00:00.123456Z |
 bank     | EXCLUSIVE_REPLICABLE | rewind-bank | dana        | 2026-12-20T10:00:00.123456Z | rewind-bank: ready, rewind-bank-copy: ready
 ledger   | REPLICABLE           | rewind-bank |             | 2026-12-09T10:00:00.123456Z |
```

The column `databases` names each database of an exclusive replicable virtual schema with its state: `ready` when only
the gateway's apply login may write the schema there, `unreachable` when the database did not answer the gateway's
latest check, and `deviating` when another login may write it or the schema is gone.

Run it outside a transaction; inside one it is refused with SQLSTATE `25001` and `E-SGC-30`.

In the extended protocol, send a gateway statement on its own before `Sync`, as every driver does for one statement;
a round that mixes it with database statements is refused with `E-PG-7`.

### Declare an exclusive replicable virtual schema

An exclusive replicable virtual schema is written only by the gateway, through its own transaction log, on your
session's reference and on each subscriber you name. The gateway never creates the schema: on every database, the DBA
creates it empty, owned by a role whose only member with its privileges is that database's apply login, and makes you
a member of that role without its privileges ([Set up the database](set-up-the-database.md#an-exclusive-replicable-virtual-schema)).
Then you declare it once, outside a transaction:

```sql
CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT "rewind-bank", "rewind-bank-copy";
```

The gateway inspects every database it names through its catalog login before it writes anything, and declares the
schema on all of them or on none, with an audit row that names you. A problem of a database's change capture, such as
a missing publication, does not stop the declaration: the answer carries it as a notice with `W-SGC-163` and the
problem's own code. Until the gateway writes the schema's transaction log, every write and structure change of a client
into the schema is refused with `E-SGC-20`, and reads pass.

| Refusal | SQLSTATE | Code | What to do |
|---|---|---|---|
| inside a transaction | `25001` | `E-SGC-30` | run it outside a transaction |
| an option of a later release: `WITH TRANSACTION_LOG`, `BASED ON ICEBERG`, `BASED ON POSTGRESQL SCHEMA` | `0A000` | `E-SGC-160` | leave it out: the schema starts empty |
| a database that is not a reference of the gateway | `42704` | `E-SGC-156` | name only configured references with a catalog login |
| the schema is declared already | `42P06` | `E-SGC-159` | look at `SHOW GATEWAY SCHEMAS`; end the declaration first |
| a database does not answer | `08001` | `E-SGC-162` | check the database and its catalog login, then run it again |
| a database has no such schema, or you are no member of its owner role | `42501` | `E-SGC-155` | ask the DBA for the setup below |
| the schema holds tables | `55000` | `E-SGC-157` | declare an empty schema |
| another login may write the schema | `55000` | `E-SGC-158` | revoke its write privileges and its membership with `SET` in the owner role |

The gateway checks the databases in the order the statement names them, and refuses with the first one that is not
fit. Later, the readiness checks every declared database again: a database where another login may write the schema
turns `deviating`, and the gateway's readiness is down, naming the schema, the database, and `E-SGC-158`. Each batch of
the schema's transaction log is checked against the SHA-256 its commit recorded whenever a database reads it from object
storage: a batch that is missing or changed there halts the schema's log at its first position, so no database applies a
transaction at or after it, and the readiness is down with `E-SGC-177`, naming the schema, the position, and the object.
Restore the object from a backup of the object storage, and the log goes on by itself.

Every database applies what the first database it names, the reference, decided: a transaction the reference refused
is skipped everywhere, and a transaction the reference applied is never skipped on another database. When
`rewind-bank-copy` refuses a transaction that `rewind-bank` applied, for example because a row was written into the
copy by hand, the copy's apply of the schema stops before it, keeps no dead letter of its own, and the gateway logs
`W-SGC-180` once, naming the database, the schema, the position, and the SQLSTATE. The copy tries the transaction again
in every apply period: make its rows the same as the reference's, and it applies on by itself.

Once the cause of a dead letter of an exclusive replicable virtual schema is repaired, a login that may write the
schema retries it by its transaction ID, on a session of the schema's reference:

```sql
RETRY GATEWAY DEAD LETTER '7a1e…';
-- WARNING:  W-SGC-182: The dead letter '7a1e…' of schema 'bank' is retried as the transaction '5c2d…', which every
--           database applies once, in log order; another retry of it adds nothing.
```

The gateway appends the dead letter's writes, with their values, as a new transaction at the end of the schema's
transaction log, under the idempotency key `sgc-retry:<transaction ID>`, so a second retry adds nothing and answers the
first retry's transaction ID. Every database applies the retry like any other transaction; one that fails again is a
dead letter of its own, and the first dead letter stays as it was. `SHOW GATEWAY OUTCOME '7a1e…'` names the retry in
its `retried_as` column. The retry's writes are admitted as the login's own writes: a login that may not write the
schema is refused with the same error as for such a write, and nothing is appended; a transaction ID that is no dead
letter of the reference is refused with `42704` and `E-SGC-181`. Every retry is logged with the login that ran it.

`DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank` ends the declaration with an audit row and leaves the schema to the
DBA; a schema that is not declared is refused with SQLSTATE `42704` and `E-SGC-161`. It also ends the declaration's
transaction log: a write the log holds that no database applied yet is never applied, the log's objects stay in object
storage for `sgc.gateway.buffer.retention`, and a write sent later for the dropped declaration is refused with `55000`
and `E-SGC-175`. While the instance group cannot end the log, the drop is refused with `57P03` and `E-SGC-176`, and the
declaration stays. A new declaration of the schema gets a log of its own, with another identity, whose positions go on
from the old log's last one.

#### Reads from the schema's databases

A read of an exclusive replicable virtual schema through `sgc-jdbc`, logged in with a token or a password, runs on one of the
schema's databases: the subscribers first, in their declared order, then the reference. It runs on the first one that
has applied the session's read floor: the session's own writes and the newest position its earlier reads saw. That
way a session reads its own writes and never sees time go backwards. The gateway reads each database's applied position
with the database's apply login, just before the read, and names it in the answer as the read boundary. The answer
includes every write of the schema's transaction log up to that position:

```java
try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM bank.transfers")) {
    OptionalLong boundary = rows.unwrap(net.skycomposer.sgc.jdbc.RoutedResult.class).readBoundary();
}
```

A new session's first read comes from a database that has applied at least what the reference had applied when it
started. So when `sgc-jdbc` reconnects to another gateway instance, the read after the failover never comes from a
database behind the last read.

A session that accepts only a little lag says so with `maxReadLagTransactions` in its URL, for example
`jdbc:sgc://gateway:8765/rewind-bank?login=token&maxReadLagTransactions=0`. A read that no database can answer within
it waits up to `sgc.gateway.intake.read-position-wait` (`5s`), and is then refused with `55000` and `E-SGC-187`;
send it again once the apply caught up. A subscriber runs the read in a read-only session of the client's own login.
When it refuses the read, for example because the role lacks `SELECT` there, or when it fails before the first row,
the next database answers. The gateway then logs `W-SGC-186` once, naming the database and the role: grant the role
the same privileges on every database of the schema.

The reference answers every other read, with its read boundary:

* the reads of PostgreSQL's own driver;
* the reads inside an explicit transaction;
* the reads of a prepared statement;
* the reads of a session that changed a setting or its role.

Until then, a replicable configuration of the older kind is written by the DBA into the configuration database, without
an audit row:

```sql
INSERT INTO sgc.sgc_gateway_schema (schema_name, mode, reference, declared_by, declared_at)
VALUES ('ledger', 'REPLICABLE', 'rewind-bank', 'dba', now());
```

Every transaction reads the configuration afresh, so a change routes the next statement on every instance. How the
gateway reads a statement:

* A name without a schema belongs to the session's schema, the first schema of its `search_path`.
* Transaction control and session settings (`BEGIN`, `COMMIT`, `SET`, `SHOW`) go to the session schema's reference.
* A statement the gateway's grammar does not cover, such as `CALL` or `GRANT`, is routed as a write on the session's
  schema: it passes through on a schema without a configuration and is refused on the others.
* A statement that names schemas on two reference databases is refused with `E-SGC-21`; send one statement per
  database.
* Through a client's session, a schema without a configuration belongs to the session's own reference, and a statement
  on another reference than the session's is refused with `E-SGC-28`: connect to that reference's database instead.
* A refused statement reaches the client as a database error with SQLSTATE `0A000` and the gateway's message, and
  the session goes on; after `SET search_path`, the next statement is routed by the new schema.

A refusal names the route and the issue that brings it:

```text
E-SGC-20: The route 'BUFFER' of schema 'transfers' is not available yet: it comes with the issue
'buffer-asynchronous-writes-of-a-schema-in-the-gateway'. Write to a schema without a replicable declaration until then.
```

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.database` | `postgresql` | the database plugin whose grammar reads the statements; an unknown plugin stops the start with `E-SGC-22` |
| `sgc.gateway.default-reference` | `reference` | the reference database of every schema without a configuration |
| `sgc.gateway.schema-configurations.refresh-interval` | `5s` | how long routing uses one read of every schema's configuration; a schema declared, changed, or ended on another instance is routed by its new configuration within this time, on the instance that changed it at once; `0s` reads the configuration database for every statement |

The counter `sgc.gateway.statement.route`, tagged with `route` and `schema`, shows which routes the statements take.

### Checks of buffered writes

Before the gateway takes a write of a `BUFFERED` schema, it checks the write's names, and the values it assigns, against
the structures of the reference database, and refuses at once, with PostgreSQL's own SQLSTATE, what PostgreSQL would
certainly refuse later:

| The write names | SQLSTATE | Error code |
|---|---|---|
| a relation that no schema of the session's search path has | `42P01` | `E-SGC-85` |
| a column its relation does not have | `42703` | `E-SGC-86` |
| a function that no function of its name takes that many arguments, defaults and `VARIADIC` counted | `42883` | `E-SGC-87` |
| a column that several of its relations have, unqualified | `42702` | `E-SGC-88` |
| a value whose type its column cannot take, such as `true` or a `date` for a `numeric` column | `42804` | `E-SGC-91` |
| a literal its column cannot read in any session: not a number for a number, out of an integer's range, longer than a `varchar(n)` or `char(n)`, not a `boolean`, `uuid`, or `json` | `22P02`, `22003`, `22001` | `E-SGC-92` |

```text
E-SGC-86: The column 'colour' of relation 'transfer' does not exist. Check the column's name against the relation's
columns.
```

The checks of values look at an `INSERT` with a column list and `VALUES`, and at `UPDATE ... SET column = value`. A
refusal names the column and its type, never the value, which may be customer data. A literal whose reading depends on
the session passes, such as a date (`DateStyle`) or an amount of `money` (`lc_monetary`), and so does any expression the
gateway cannot type, such as a function call.

What the checks cannot judge passes, and PostgreSQL decides: a common table expression, a subquery in `FROM`, a
`NATURAL` join, `ON CONFLICT`, a temporary table that could hide another, or a name the catalog did not answer for
within `sgc.gateway.intake.metadata-wait`. A column the DBA added a moment ago is never refused: before a refusal, the
gateway reads the name's structure from the catalog again. It reads them with each reference's
[catalog login](set-up-the-database.md#the-gateways-catalog-login); a reference without one passes every write, and the
warning `W-SGC-90` says why. A structure change through the gateway forgets the cached structures of its schemas at
once.

Every statement is refused with SQLSTATE `54001` and `E-SGC-89` when it nests brackets or `CASE` expressions deeper
than `sgc.gateway.intake.max-expression-depth`, before the gateway parses it.

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.references.<name>.catalog-user` | none | the catalog login of reference `<name>`, which reads its structures and no row |
| `sgc.gateway.references.<name>.catalog-password` | none | a secret reference to the catalog login's password |
| `sgc.gateway.intake.metadata-wait` | `1s` | how long a write waits for the catalog to read a name it has not cached; a slower name passes |
| `sgc.gateway.intake.read-position-wait` | `5s` | how long a read of an exclusive replicable virtual schema waits for a database at the session's read floor and within its accepted lag; then it is refused with `55000` and `E-SGC-187` |
| `sgc.gateway.intake.unknown-name-ttl` | `10s` | how long a refused name is refused without reading the catalog again |
| `sgc.gateway.intake.structure-max-age` | `60s` | how old a cached structure may become before it is read again, which catches a change the DBA made directly |
| `sgc.gateway.intake.max-expression-depth` | `200` | the deepest nesting the gateway parses; the parser takes about 1200 on the default 1 MB thread stack |
| `sgc.gateway.intake.analysis-cache-size` | `10000` | how many statement texts each instance keeps parsed, the least recently used dropped first |
| `sgc.gateway.intake.analysis-cache-max-statement-length` | `4096` | the longest statement text, in characters, that is kept parsed; a longer one is parsed every time |

The counter `sgc.intake.refused`, tagged with `check` (`unknown-table`, `unknown-column`, `unknown-function`,
`ambiguous-column`, `nesting`, `type`, `value`), counts the refusals; `sgc.intake.structure.reads`, tagged with
`reference` and `relation`, counts the reads of the catalog. The gateway parses a statement text once: the counter
`sgc.intake.analysis.cache`, tagged with `result` (`hit`, `miss`), counts the texts it found parsed, and the timer
`sgc.intake.analysis.time` measures the analysis; on a developer machine a kept text takes about 0.1 µs and a new 10 KB
statement under 2 ms at p99.

## Running the gateway behind Traefik

The gateway runs on embedded Jetty. Put Traefik in front of it: Traefik terminates TLS and forwards HTTP/2 to each
instance as `h2c` on the internal network (service URL `h2c://<instance>:8080`), and checks
`/actuator/health/readiness` to choose instances. An instance that shuts down reports readiness down for 10 seconds
first, so Traefik stops sending it new work and no request is lost.

```shell
curl --http2-prior-knowledge http://gateway:8080/actuator/health/readiness
{"status":"UP"}
```

Readiness also lists the [database providers](write-a-database-provider.md) the instance found, under
`databaseProviders`, such as `{"providers":["postgresql"]}`.

Settings, with their defaults:

| Setting | Default | What it limits |
|---|---|---|
| `sgc.gateway.http2.max-concurrent-streams` | 128 | HTTP/2 streams per connection |
| `sgc.gateway.http2.max-frames-per-second` | 10000 | frames per connection and second, against floods |
| `sgc.gateway.http2.max-settings-keys` | 16 | entries of one SETTINGS frame |
| `sgc.gateway.http2.stream-receive-window` | 2MB | the window of each request stream |
| `sgc.gateway.http2.session-receive-window` | 16MB | the window of each connection, shared by its streams |
| `sgc.gateway.http.max-concurrent-requests` | 10000 | requests in progress per instance, each on a virtual thread |
| `server.jetty.max-connections` | 10000 | open connections per instance |
| `server.jetty.connection-idle-timeout` | 5s | how long an idle connection stays open |
| `sgc.gateway.shutdown.readiness-drain` | 10s | how long readiness is down before the server stops |
| `sgc.gateway.background.shutdown-timeout` | 30s | how long a stopping instance waits for running background work: jobs, retries, and module listeners |
| `sgc.gateway.background.heartbeat-interval` | 5s | how often the shared scheduler proves that it ticks |
| `sgc.gateway.background.heartbeat-misses` | 3 | missed heartbeats after which liveness is DOWN and the instance restarts |

## API documentation

Each instance publishes its OpenAPI document and an interactive Swagger UI:

* `/v3/api-docs`: the OpenAPI document, in JSON (`/v3/api-docs.yaml` in YAML). Every error answer is the problem detail
  of its `ProblemDetail` schema: a `status`, a `title`, a `detail`, and the error code with its mitigations.
* `/swagger-ui.html`: Swagger UI for the same document, to try a request from the browser.

```shell
curl http://gateway:8080/v3/api-docs
{"openapi":"3.1.0","info":{"title":"SQL Gateway Composer Gateway API","version":"v1",...}
```

The database wire protocol gets its own Traefik TCP entry point with TLS passed through to the gateway; it comes with
`pass-postgresql-statements-through-with-the-clients-own-login`.

## Module events

The gateway's modules exchange events through a publication registry in the configuration database. A listener that
fails is retried 3 times, 1s, 2s, and 4s apart; after that its event waits as a failed publication until it is
resubmitted, and an instance that starts delivers what a stopped one left incomplete.

| Setting | Default | What it limits |
|---|---|---|
| `sgc.gateway.module-events.retry.max-retries` | 3 | retries after a listener's first failed attempt |
| `sgc.gateway.module-events.retry.delay` | 1s | the wait before the first retry |
| `sgc.gateway.module-events.retry.multiplier` | 2 | how much each further wait grows |
| `sgc.gateway.module-events.retry.max-delay` | 30s | the longest wait between two attempts |

## Background jobs and the record purge

Every periodic job of an instance runs on its one shared scheduler. `/actuator/jobs` lists them: each job's kind
(`INSTANCE` on every instance, `LEADER` once across the installation), interval, last start, last success, last failure
(its exception type and time; the log has the details), when it runs next, and whether it is overdue.

```shell
curl http://gateway:8080/actuator/jobs
[{"name":"record-purge","kind":"LEADER","interval":"PT1H",...,"active":true,...,"overdue":false},
 {"name":"scheduler-heartbeat","kind":"INSTANCE","interval":"PT5S",...,"overdue":false}]
```

* **Liveness** (`/actuator/health/liveness`) is DOWN when the scheduler stopped ticking, so the orchestrator restarts
  the instance. An outage of a dependency never touches liveness.
* **Readiness** (`/actuator/health/readiness`) lists overdue jobs in its details but stays UP, so an overdue job alerts
  without taking the instance out of traffic.
* **Metrics:** `sgc.gateway.job.runs`, `sgc.gateway.job.failures`, and `sgc.gateway.job.overdue` per job, and
  `sgc.gateway.scheduler.heartbeat.age` in seconds.

A `LEADER` job runs only on the leader of the instance group (see "The instance group" below): it starts when the
instance becomes the leader and stops at once when it loses the leadership, so stopping the leader moves its jobs to the
instance elected next, within about one election timeout. `active` in `/actuator/jobs` shows where it runs; only an
active job counts as overdue.

* **Heartbeat:** each success is committed through the instance group, so every instance knows when a job last
  succeeded, also after a restart or a change of leader. A job that has not succeeded within its overdue limit raises
  `W-SGC-66` and the counter `sgc.gateway.leader-job.overdue`.
* **A stuck run** past its run timeout (by default `sgc.gateway.instance-group.request-timeout`) is cancelled and
  started again on the same instance.
* **Failures:** a failure of a dependency, such as the configuration database being down, only alerts (`W-SGC-67`),
  because every instance sees the same outage. A local failure (`W-SGC-68`) three times in a row transfers the
  leadership to another peer, at most once a minute; with no healthy peer it warns `W-SGC-69`. The counters
  `sgc.gateway.leader-job.dependency-failures`, `.local-failures`, and `.transfers` count them per job.
* **Fencing:** a job's writes to the configuration database carry the leader's term and are refused once a later
  leader wrote (`E-SGC-65`), so a former leader that was only paused changes nothing.

The record purge deletes, every hour, what ended longer than the retention ago: completed module event publications,
failed publications (each named in the log first), and processed marks. Two consequences of the retention:

* **A failed publication must be resubmitted within it**, or it is deleted unresolved.
* **It is the idempotency window:** an event resent after its processed mark is gone has its effect again.

| Setting | Default | What it limits |
|---|---|---|
| `sgc.gateway.purge.interval` | 1h | how often the purge runs |
| `sgc.gateway.purge.retention` | 7d | how long a record stays after it ended |
| `sgc.gateway.purge.batch-size` | 1000 | most records of each kind deleted in one run; the rest go in the next runs |

The gateway refuses to start on a JVM whose default charset is not UTF-8; start it with `-Dfile.encoding=UTF-8`.

## Secrets

The gateway never takes a secret's value from its configuration: it takes a **secret reference** to where the secret
lives, and reads it at the moment of use (ADR-137). A rotated secret takes effect at its next use, without a restart.

| Reference | Reads | Example |
|---|---|---|
| `vault:<mount>/<path>#<field>` | a field of a Vault KV version 2 secret | `vault:secret/sgc-gateway/configuration-database#password` |
| `file:<path>`, or a plain path | a mounted file, trimmed | `file:/run/secrets/configuration-database-password` |
| `env:<NAME>` | an environment variable; refused by the `production` profile | `env:SGC_CONFIGURATION_DATABASE_PASSWORD` |

**The configuration database's password** is `sgc.gateway.configuration-database.password`, a reference (environment
variable `SGC_CONFIGURATION_DATABASE_PASSWORD_REFERENCE`, by default `env:SGC_CONFIGURATION_DATABASE_PASSWORD`). The
pool reads it for every new connection: to rotate it, write the new password where the reference points, then change
it in PostgreSQL. Open connections keep working, and the next one uses the new password.

**Vault.** Set the address and the gateway's AppRole; the secret ID is a mounted file, read again at every login, so you
can rotate it too:

```properties
sgc.gateway.vault.uri=https://vault.example.com:8200
sgc.gateway.vault.app-role.role-id=<the role ID>
sgc.gateway.vault.app-role.secret-id-file=/run/secrets/vault-secret-id
```

The role needs only read access to its secrets, for example:

```shell
vault auth enable approle
vault policy write sgc-gateway - <<'POLICY'
path "secret/data/sgc-gateway/*" { capabilities = ["read"] }
POLICY
vault write auth/approle/role/sgc-gateway token_policies=sgc-gateway token_ttl=1h token_max_ttl=24h
vault read auth/approle/role/sgc-gateway/role-id
vault write -f auth/approle/role/sgc-gateway/secret-id
```

The gateway renews its token before it expires and logs in again when it can no longer renew it.

**While Vault is down,** a secret read before stays in use, and the warning `W-SGC-15` names its reference once; a
secret never read fails with `E-SGC-16` and keeps readiness down, its reference listed under the health check
`secrets`. Neither a log line, a message, a metric, nor the health shows a value.

**The production profile** (`spring.profiles.active=production`) refuses an `env:` reference (`E-SGC-13`), a secret
file that others than the gateway's user may read (`E-SGC-14`, use `chmod 400`), and Vault without TLS (`E-SGC-18`).

**Metrics:** `sgc.gateway.secret.reads` and `sgc.gateway.secret.failures` count the reads by store kind (`env`, `file`,
`vault`), and `sgc.gateway.secret.stale` the values served from the last read while Vault cannot be reached.

## Object storage

The gateway keeps objects in an S3-compatible bucket: SeaweedFS locally, Amazon S3 on AWS (ADR-155). The write log
of asynchronous writes is its first user (see "The buffered write log"). The gateway creates the store only when an
endpoint is set, and the two credentials are secret references, read at every call, so a rotated key applies at the
next one:

```properties
sgc.gateway.object-storage.endpoint=http://seaweedfs:8333
sgc.gateway.object-storage.bucket=sgc-gateway
sgc.gateway.object-storage.access-key-id=vault:secret/sgc-gateway/object-storage#access-key-id
sgc.gateway.object-storage.secret-access-key=vault:secret/sgc-gateway/object-storage#secret-access-key
```

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.object-storage.endpoint` | none: no store | the storage's URL; for Amazon S3 `https://s3.<region>.amazonaws.com` |
| `sgc.gateway.object-storage.bucket` | required with an endpoint | the bucket, which you create; the gateway refuses to start without it (`E-OBJ-3`) |
| `sgc.gateway.object-storage.region` | `us-east-1` | the signing region; Amazon S3 needs the bucket's, SeaweedFS accepts any |
| `sgc.gateway.object-storage.access-key-id` | required with an endpoint | a secret reference |
| `sgc.gateway.object-storage.secret-access-key` | required with an endpoint | a secret reference |
| `sgc.gateway.object-storage.connect-timeout` | 5s | how long opening a connection may take |
| `sgc.gateway.object-storage.request-timeout` | 30s | how long a whole call may take |
| `sgc.gateway.object-storage.prefix` | empty: the bucket's root | the prefix of this installation's objects; give every installation that shares a bucket a prefix of its own. The first instance claims it in the object `<prefix>/installation`; on a prefix another installation claimed, asynchronous writes are refused with `E-SGC-116` and nothing is removed there |
| `sgc.gateway.object-storage.directory` | none | a directory as the bucket, for one instance alone, as in development, instead of an endpoint; setting both refuses to start (`E-SGC-102`) |

Give the gateway a bucket of its own, with credentials of its own and a bucket policy that grants only them
(`thrt~others-than-the-gateway-use-its-bucket~1`). The gateway never overwrites an object: a write that finds its key
taken loses to the first writer. A refusal names its cause and what to do: `E-OBJ-5` with refused credentials (check
the key and the bucket policy), a missing bucket (create it), or an unreachable store (check the endpoint).

## The buffered write log

An asynchronous write (`/* sgc: async */`) is answered once it is durable in the write log, before PostgreSQL applies
it (ADR-149); [Write synchronously or asynchronously](write-synchronously-or-asynchronously.md) shows it from Java,
Python, and Go. The gateway gathers the asynchronous transactions of all schemas for a short time, writes them as one
object `intake/<instance-id>/<term>/<sequence>` into object storage, and commits the object's key in the instance group,
which gives each transaction its position in its schema's log. A resend with the same idempotency key gets the first
transaction's ID and adds nothing, also after that transaction became a dead letter: never resend a refused
transaction, and send a new change with a new key. A resend is the same transaction only with the same statements,
values, search path, and role; anything else under a key the log already holds is refused with SQLSTATE `22023` and
`E-SGC-131`, which names the key and nothing of the first transaction, and is counted by the metric
`sgc.gateway.buffer.refused-resends` per reference and schema. The log remembers the last 100,000 keys; a resend after
that is applied again. The write log needs object storage and the instance group; without either, an
asynchronous write is refused with `E-SGC-107`, which names the missing one, and a synchronous write runs as always.

### Producers and deadlines

A client that sends its asynchronous writes at least once, such as a feed that resends after a lost answer, names
itself as a producer, and the gateway takes its writes into a schema only in their order:

```sql
/* sgc: async key='feed-17' producer='payments-feed' epoch='1' seq='17' */ INSERT INTO transfers.transfer (id, amount) VALUES (17, 10);
```

The sequence starts at 1 in each epoch and counts per role and schema. A resend with the same key gets the first
answer and keeps its place. A producer that starts again, or a second node that takes over, sends a higher epoch from
sequence number 1; the older epoch's later writes are then refused. Nothing of a refused write is buffered:

| Code | SQLSTATE | When | What to do |
|---|---|---|---|
| `E-SGC-135` | `55000` | a gap: the sequence number is beyond the next one, which the message names | send the missing writes first; send a producer's writes over one connection when their order matters, since a pool can reorder them |
| `E-SGC-136` | `22023` | the sequence number is taken by a write with another key | resend with the same key, or send the new write with the expected number |
| `E-SGC-137` | `55000` | the epoch is older than the producer's newest | stop this node: a newer one took over |
| `E-SGC-138` | `53400` | the producer has `sgc.gateway.buffer.producer-max-in-flight` writes in the schema that wait for the apply, counted in the whole instance group | retry the same write once the apply caught up |

The metric `sgc.gateway.buffer.producer-refusals` counts these refusals per reference, schema, and reason. The
instance group keeps 100,000 producer sessions; beyond that, it forgets the one whose last write is oldest and that has
nothing waiting, which then starts again from sequence number 1 in a higher epoch.

A write may also carry a deadline, `deadline='5 s'` (`ms`, `s`, or `min`), after the key and the producer. The
deadline counts from the moment the gateway took the write, as the write log records it; a write whose deadline passed
before its apply is not applied and becomes a dead letter with SQLSTATE `57014`, which `SHOW GATEWAY OUTCOME` shows
with `W-SGC-139`. The database checks the deadline again right before it runs the write, so a write whose batch waited
past its deadline, for example on a lock, is kept as the same dead letter and never runs late. A synchronous write keeps PostgreSQL's own `statement_timeout`.

The gateway's apply login writes an asynchronous transaction, so the gateway decides at intake whether the client's
own role may make it, from a snapshot of the schema's grants (ADR-146). The leader reads the grants of every buffered
schema through the catalog login every `sgc.gateway.authorization.snapshot-interval`, and every instance decides from
the same snapshot; a write reads the grants at once when the snapshot does not know its schema, table, or columns
yet, or is older than `sgc.gateway.authorization.snapshot-max-age`. A write the snapshot refuses is decided again from
the grants read at once, so a write the DBA just granted is taken without waiting for the next refresh; each instance
reads a schema's grants for this at most once per `sgc.gateway.authorization.snapshot-min-interval`, so a group of N
instances reads them at most N times per interval. A write the role may not make is refused before it enters the write
log, as PostgreSQL would refuse it:

| Code | SQLSTATE | When |
|---|---|---|
| `E-SGC-122` | `42501` | the role lacks a privilege the write needs: `USAGE` on the schema, `INSERT`, `UPDATE`, or `SELECT` on a column it writes or reads, `DELETE` on the table, or `USAGE` on the sequence of a column's default; the message names the first one missing; when the catalog cannot be read for the fresh read, the refusal stands and the gateway logs `W-SGC-129` |
| `E-SGC-123` | `0A000` | the table has row-level security, and the role does not bypass it: write it synchronously |
| `E-SGC-124` | `0A000` | the session runs as another role than its login (`SET ROLE`, `SET SESSION AUTHORIZATION`): write synchronously, or `RESET ROLE` |
| `E-SGC-125` | `57P03` | the gateway does not know the schema's grants: its snapshot is older than `sgc.gateway.authorization.snapshot-max-age` or lacks the table, and the catalog login cannot read them now; retry once the catalog answers |
| `E-SGC-126` | `0A000` | the snapshot cannot decide the write: `MERGE`, a subquery, another relation, a sequence function, or a function of a schema other than `pg_catalog`; write it synchronously |

A grant reaches asynchronous writes at once, or after `snapshot-min-interval` when the schema was just read; a revoke
reaches them within the snapshot interval, until then the old snapshot decides. A
reference without a catalog login has no snapshot: its refresh logs `E-SGC-127`, and its asynchronous writes are
refused with `E-SGC-125`.

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.buffer.flush-interval` | `2ms` | how long a transaction waits for others at most before its batch is written |
| `sgc.gateway.buffer.flush-size` | `1MB` | how many bytes of transactions write a batch at once |
| `sgc.gateway.buffer.max-backlog` | `100000` | how many committed transactions of a schema's log may wait for the apply; past it, a new asynchronous transaction is refused (`53400`, `E-SGC-95`) until the apply catches up |
| `sgc.gateway.buffer.producer-max-in-flight` | `1000` | how many writes of one producer into one schema may wait for the apply, in the whole instance group; past it, the producer's next write is refused (`53400`, `E-SGC-138`) |
| `sgc.gateway.buffer.read-your-writes-timeout` | `5s` | how long a read or a synchronous statement waits for the session's own asynchronous writes into the schemas it names; then a read runs with `W-SGC-120` and a synchronous statement is refused with `E-SGC-121` (SQLSTATE `55000`); the wait is the metric `sgc.gateway.buffer.read-your-writes.wait` |
| `sgc.gateway.buffer.retention` | `7d` | how long a batch of the write log stays in object storage after every transaction in it was applied, and how long an upload no commit refers to stays |
| `sgc.gateway.authorization.snapshot-interval` | `10s` | how often the leader reads the grants of every buffered schema; a grant or a revoke decides asynchronous writes at most this long after it |
| `sgc.gateway.authorization.snapshot-min-interval` | `1s` | how often an instance reads a schema's grants at most to decide again a write its snapshot refuses; the bound holds per instance |
| `sgc.gateway.authorization.snapshot-max-age` | `60s` | how old a grant snapshot may become before an asynchronous write reads the grants from the catalog at once; when the catalog cannot be read, the write is refused with `E-SGC-125` |
| `sgc.gateway.buffer.cleanup-period` | `1h` | how often the leader removes what the retention allows; `sgc.buffer.retention.removed{kind=applied\|orphan}` counts the removed objects |
| `sgc.gateway.log.compaction.max-object-size` | `128MB` | how many bytes of transactions one per-log object of an exclusive schema's transaction log holds at most |
| `sgc.gateway.log.compaction.max-age` | `1h` | how old the oldest applied transaction of an exclusive log may become before the leader writes it into a per-log object below the size |
| `sgc.gateway.log.compaction.interval` | `1m` | how often the leader compacts the exclusive logs; `sgc.log.compaction.objects` counts the per-log objects it wrote |

The transaction log of an exclusive replicable virtual schema is kept for good: once every database applied a
transaction, the leader rewrites it into a per-log object under `logs/<log-id>/`, with a checksum chained to the
transaction before, and only then does `sgc.gateway.buffer.retention` remove the intake batch. So a database restored
from a backup of any age, older than the retention too, catches up by itself: the gateway reads its applied position
again within `sgc.gateway.schema-configurations.refresh-interval` and applies every later transaction once, in log
order. Restore the apply schema's tables with the database, as a backup holds them. If the instance group's state is
lost, the leader rebuilds each log's index from its per-log objects and names the position it reached with
`W-SGC-185`; a missing or changed object refuses the rebuild with `E-SGC-184` until it is restored from a backup of
the object storage.

One instance alone, as in development, needs only a directory for each:

```properties
sgc.gateway.instance-group.instance-id=gw-1
sgc.gateway.instance-group.directory=/var/lib/sgc-gateway/instance-group
sgc.gateway.object-storage.directory=/var/lib/sgc-gateway/objects
```

The answer reports 0 rows, because the rows are known only when PostgreSQL applies the write (`INSERT 0 0`, `UPDATE 0`,
`DELETE 0`, `MERGE 0`), and a notice with `W-SGC-96` and the transaction's ID, which JDBC shows as the statement's
warning:

```text
INSERT 0 0
WARNING:  W-SGC-96: The transaction '3f9c…' is in the write log of the schema 'transfers': the gateway applies it to the database later, and its rows are not counted.
```

A client that checks row counts, such as an ORM's optimistic locking, writes synchronously (`/* sgc: sync */`). Its
parameters are bound as text, as drivers do by default (`E-PG-10` for a binary one).

A transaction is asynchronous when its first write is: the gateway answers each of its writes `INSERT 0 0` at once
and holds them, and at `COMMIT` it takes them into the write log as one transaction, answers `COMMIT` with
`W-SGC-96` and the transaction's ID, and commits the session's own transaction in PostgreSQL; JDBC shows this warning
on the connection after `commit()` (`Connection.getWarnings()`), not on a statement, while in autocommit it is the
statement's warning. `ROLLBACK` drops the held writes. A later write of the transaction without a marker is asynchronous too; one with `/* sgc: sync */` is
refused (`25000`, `E-SGC-94`) and fails the transaction, whose further statements are refused (`25P02`, `E-SGC-109`)
until `ROLLBACK`, as PostgreSQL does. An asynchronous transaction writes into one schema (`E-SGC-110`) and has no
savepoints (`E-SGC-111`). When the write log refuses the transaction at `COMMIT`, the gateway rolls it back and
answers the error.

Only a write whose answer is its row count can wait for the apply: one `INSERT ... VALUES`, `UPDATE`, `DELETE`, or
`MERGE` without `RETURNING`. Anything else with the asynchronous marker, such as `TRUNCATE` or `INSERT ... SELECT`, is
refused (`0A000`, `E-SGC-93`); send it synchronously. A value bound to a parameter is checked like a literal
(`22P02`, `E-SGC-92`). The gauge `sgc.buffer.backlog` shows each schema's committed transactions that are not applied
yet; a client refused with `E-SGC-95` retries later.

```sql
BEGIN;
/* sgc: async key='pay-4711' */ INSERT INTO transfers.transfer (id, amount) VALUES (7, 10);   -- INSERT 0 0
INSERT INTO transfers.transfer (id, amount) VALUES (8, -10);                                  -- INSERT 0 0
COMMIT;                                                         -- COMMIT, WARNING: W-SGC-96 ... transaction '3f9c…'
```

A driver that strips comments chooses with the session's settings instead, which PostgreSQL keeps as custom settings
and the gateway reads: `SET sgc.write_mode = 'async'` for the session, `SET LOCAL sgc.write_mode = 'async'` for one
transaction, and `SET LOCAL sgc.idempotency_key = 'pay-4712'` for the transaction's key. A marker wins over both, and
`sgc.write_mode` takes only `async` and `sync` (`22023`, `E-SGC-112`).

A batch whose object or commit fails fails each of its transactions with `E-SGC-105`: resend it with its idempotency
key. A transaction without a key may be logged twice when the commit succeeded but its answer was lost, so give a
transaction that must take effect once a key. An object whose commit failed stays in object storage without a position
and is never applied.

### The outcome of an asynchronous transaction

A client asks what became of its asynchronous transaction with `SHOW GATEWAY OUTCOME`, by its idempotency key or by the
transaction ID of its `W-SGC-96`, on any instance and without a grant on the gateway's apply schema:

```sql
SHOW GATEWAY OUTCOME 'pay-4711';
--  schema    | position | transaction_id | state       | row_counts | sqlstate | error_code | retried_as
-- -----------+----------+----------------+-------------+------------+----------+------------+------------
--  transfers |       42 | 3f9c…          | applied     | 1,1        |          |            |
SHOW GATEWAY OUTCOME 'pay-4754' WAIT '2 s';
--  transfers |       43 | 7a1e…          | dead letter |            | P0001    | W-SGC-97   |
```

* `retried_as` names the transaction ID of a dead letter's retry (`RETRY GATEWAY DEAD LETTER`), and is empty for
  every other transaction.

* `state` is `buffered` while the transaction waits for the apply, `applied` with the row count of each of its
  statements (`1,0`: the second statement changed no row), and `dead letter` with the SQLSTATE PostgreSQL refused it
  with and the warning code its session was told. The database's message, which may hold values, stays in the apply
  schema for the DBA.
* The gateway remembers the last 100,000 asynchronous transactions, and the row counts of the last 100,000 it applied:
  an older transaction answers no row, and one applied before its row counts were kept answers `applied` without
  them.
* A key answers only the transactions the client's own role wrote; the transaction ID, which nobody can guess, answers
  any role that may use the schema. A transaction of a schema the role may not use, or an unknown key, answers no row.
* `WAIT '<duration>'` answers as soon as the transaction is applied or a dead letter, or after the duration with its
  state then, at most `sgc.gateway.buffer.read-your-writes-timeout` (`5s`); the duration is a number of `ms`, `s`, or
  `min` (`22007`, `E-SGC-133` otherwise). Ask outside a transaction (`25001`, `E-SGC-134` inside one).

An asynchronous `UPDATE` is applied later, so it may overwrite a newer row. A version guard turns such a lost update
into a dead letter the client can see: the table gets a `version` column, the DBA adds the trigger of
[the version guard](set-up-the-database.md), and each update sets the next version without a version predicate, which
would only change no row:

```sql
/* sgc: async key='pay-4754' */ UPDATE transfers.account SET balance = 30, version = 2 WHERE id = 4754;
```

If another update set version 2 first, the trigger refuses this one with `P0001`, and `SHOW GATEWAY OUTCOME 'pay-4754'`
shows the dead letter.

## The apply of the write log

The leader of the instance group applies each buffered schema's write log to its database in log order, many
transactions in one database commit, with the reference's apply login (`sgc.gateway.references.<name>.apply-user`),
which acts for no one ([Set up the database](set-up-the-database.md)). Each transaction runs in a savepoint of its own
with its session's `search_path` at intake; time functions such as `now()` give the time of the apply, so a client
that needs the time of its write sends it as a value. In the same way, `current_user`, `session_user`, and a column
default that reads them name the apply login, not the client: a client that records who acted writes its login as a
value. The applied position moves in the same commit, so a crash or a
new leader applies every transaction once.

* **A transaction PostgreSQL refuses** is rolled back to its savepoint and kept as a dead letter in the apply schema's
  table `dead_letter`, with its SQLSTATE, the database's message, and its writes; the rest of its batch is applied, and
  the gateway logs `W-SGC-97` with its transaction ID, without the client's values. The session that wrote it gets
  the same warning as a notice with the answer of its next statement, on whichever instance it is connected to; JDBC
  shows it as that statement's warning.
* **A transaction whose deadline passed** before its apply is kept as a dead letter the same way, with SQLSTATE
  `57014` and the message `W-SGC-139`, and none of its writes runs.
* **A conflict** (`40001`, `40P01`, or `55P03` after the apply login waited 5 s for a lock a client holds) commits the transactions before it, and the next run starts at it;
  `sgc.buffer.apply.conflicts` counts it.
* **A lost connection or a failed commit** retries the whole batch at the next run; `W-SGC-114` names the reference.
* **A schema the DBA dropped**, or on which the apply login lost `USAGE`, loses its registration once its log is
  applied, checked at most once per `sgc.gateway.schema-configurations.refresh-interval` (default `5s`): what was still unapplied becomes dead letters first (a write to a dropped schema fails with `42P01`), then
  the leader removes the registration with an audit row by `gateway apply`, `SHOW GATEWAY SCHEMAS` no longer lists it,
  and the gateway logs `W-SGC-119`. A refusal on one table, such as a table the apply login has no grant on, ends
  nothing. The next asynchronous write to a schema of that name registers it again and continues its log.

```text
W-SGC-119: The registration of the buffered schema 'card_feed' of reference 'rewind-bank' ended, because the apply login
can no longer use the schema and its write log is applied. To buffer it again, have the DBA create the schema and grant
the apply login its writes; the next asynchronous write registers it. Its earlier dead letters stay in the apply
schema's table dead_letter.
```

```sql
SELECT position, transaction_id, sqlstate, message, writes FROM sgc_apply.dead_letter WHERE schema_name = 'transfers';
```

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.buffer.apply.period` | `1s` | how often the leader looks for unapplied transactions; a commit into the write log also wakes it at once, so the period is the fallback |
| `sgc.gateway.buffer.apply.max-delay` | `0ms` | how long a commit's wake may wait to gather more transactions into one batch |
| `sgc.gateway.buffer.apply.schema` | `sgc_apply` | the schema of the apply's tables, which the DBA creates for the apply login |
| `sgc.gateway.buffer.apply.max-transactions` | `100` | the most transactions of one database commit |
| `sgc.gateway.buffer.apply.max-statements` | `1000` | the most statements of one database commit |
| `sgc.gateway.buffer.apply.max-bytes` | `8MB` | the most bytes of statements and values of one database commit |
| `sgc.gateway.buffer.apply.unapplied-age-limit` | `1h` | how long a schema's oldest unapplied transaction may wait before the leader logs `W-SGC-178` once; it logs again only after the schema caught up |
| `sgc.gateway.buffer.apply.max-changed-rows` | `1000000000` | the most rows one transaction may change at apply; a transaction that changes more is rolled back and kept as a dead letter with SQLSTATE `54000` and `E-PG-23`; the default is large on purpose and only catches a runaway statement until measured values replace it |
| `sgc.gateway.apply.dead-letter-retention` | `7d` | how long a dead letter of the apply is kept; the leader's purge, every `sgc.gateway.purge.interval`, deletes an older one on every database, with the exclusion the instance group keeps of it once every database applied past it |
| `sgc.gateway.apply.dead-letter-alert-age` | `3d` | the age past which a dead letter is counted in the gauge `sgc.apply.dead-letters.overdue` of its database (tag `reference`); alert on a value above 0, so a person looks at it before the purge deletes it. A start with an alert age not shorter than the retention is refused with `E-SGC-183` |

The batch limits bound a batch and refuse nothing: a transaction larger than a limit is applied alone. Only
`max-changed-rows` refuses, at apply: it catches an asynchronous `UPDATE` or `DELETE` whose `WHERE` clause matched far
more rows than meant, and keeps it as a dead letter while the transactions before and after it are applied. Each batch is
measured, tagged by reference, schema, and outcome (`committed`, `partly_committed`, `rolled_back`), to tune them:
`sgc.buffer.apply.batch.duration`, `sgc.buffer.apply.batch.commit`, `sgc.buffer.apply.batch.transactions`, and
`sgc.buffer.apply.transactions` by outcome (`applied`, `dead_letter`, `already_applied`), and
`sgc.buffer.apply.oldest-unapplied-age`, the seconds each schema's oldest unapplied transaction has waited since the
instance group accepted it, 0 when the schema is caught up: alert on it to see a stuck apply before clients ask.

The leader keeps one session of the apply login to each reference database for its whole term, so a later write costs
one commit and no new connection; count one connection of the apply login per reference database. After a lost
connection or a new leader, the next run opens a new session and reads the applied positions again. Every committed
batch also leaves a row in the apply schema's table `apply_batch`, in its own commit, so the history of the apply stays
in the database:

```sql
SELECT from_position, to_position, applied, dead_letters, changed_rows, stopped_by, applied_at
FROM sgc_apply.apply_batch WHERE schema_name = 'transfers' ORDER BY to_position DESC LIMIT 20;
```

The client is answered before the apply, so an asynchronous `UPDATE` or `DELETE` that finds no row, because another
write changed the row first, is a lost update nobody would see. The gateway records each transaction's row count per
statement: a transaction with a statement that changed no row is logged with `W-SGC-132`, which names its transaction,
its idempotency key, and the numbers of those statements, and is counted by `sgc.gateway.apply.unchanged-writes` per
reference and schema. It is a signal, never a refusal: an `INSERT ... ON CONFLICT DO NOTHING` or a cleanup `DELETE`
may change nothing on purpose. Guard a row that two writers may change by a version column, or write synchronously
when the row count matters. The outcomes stay in `apply_batch`, without the client's values; find a key's with:

```sql
SELECT o.position, o.transaction_id, o.row_counts, o.sqlstate, b.applied_at
FROM sgc_apply.apply_batch b,
     jsonb_to_recordset(b.outcomes) AS o(position bigint, transaction_id text, idempotency_key text,
                                         row_counts jsonb, sqlstate text)
WHERE b.schema_name = 'transfers' AND o.idempotency_key = 'pay-4731-b';
```

Every instance also keeps the outcomes of the last 100,000 transactions in the instance group.

## The instance group

The instances of an installation elect one leader among themselves and agree on one order of their entries, in one
Raft group embedded in each instance (ADR-196). Nothing proposes entries yet; the transaction log will be the first.
The group is on when `sgc.gateway.instance-group.instance-id` is set. One instance without peers runs alone, as in
development:

```properties
sgc.gateway.instance-group.instance-id=gw-1
sgc.gateway.instance-group.directory=/var/lib/sgc-gateway/instance-group
```

An installation of three instances lists every peer on each instance, the same list everywhere, and gives each its own
`instance-id`. The peers talk gRPC with mutual TLS: each presents the installation's certificate, and trusts only the
installation's CA, so a process without that certificate can neither join nor read an entry
(`thrt~a-foreign-process-joins-the-instance-group~1`). The certificate needs both server and client authentication
among its extended key usages, and its names must cover every peer's host:

```properties
sgc.gateway.instance-group.instance-id=gw-1
sgc.gateway.instance-group.peers=gw-1@gw-1.internal:9871,gw-2@gw-2.internal:9871,gw-3@gw-3.internal:9871
sgc.gateway.instance-group.host=0.0.0.0
sgc.gateway.instance-group.port=9871
sgc.gateway.instance-group.directory=/var/lib/sgc-gateway/instance-group
sgc.gateway.instance-group.keystore=vault:secret/sgc-gateway/instance-group#keystore
sgc.gateway.instance-group.keystore-password=vault:secret/sgc-gateway/instance-group#keystore-password
sgc.gateway.instance-group.trusted-certificates=vault:secret/sgc-gateway/instance-group#ca
```

| Setting | Default | Meaning |
|---|---|---|
| `sgc.gateway.instance-group.instance-id` | none: no group | this instance's peer |
| `sgc.gateway.instance-group.peers` | none: alone | every peer of the installation, this one included, as `<id>@<host>:<port>`, comma-separated |
| `sgc.gateway.instance-group.host` | `127.0.0.1` | where this peer listens |
| `sgc.gateway.instance-group.port` | `0`: any free port | its port; open it only between the instances |
| `sgc.gateway.instance-group.directory` | required | where the peer keeps the group's log and snapshots; on a volume of its own |
| `sgc.gateway.instance-group.election-timeout` | `1s` | how long a follower waits for its leader before it asks for votes, at most twice as long |
| `sgc.gateway.instance-group.request-timeout` | `5s` | how long a proposal waits for its acknowledgement |
| `sgc.gateway.instance-group.snapshot-entries` | `10000` | after how many entries a peer takes a snapshot |
| `sgc.gateway.instance-group.keystore` | required with peers | a secret reference to the installation's PKCS12 key store, base64-encoded |
| `sgc.gateway.instance-group.keystore-password` | required with peers | a secret reference to its password |
| `sgc.gateway.instance-group.trusted-certificates` | required with peers | a secret reference to the PEM certificate of the installation's CA |

Readiness shows the group as `instanceGroup`: the leader, the term, the peers, and this peer's role. An instance that
knows no leader is out of service, because nothing it proposes can be acknowledged; start enough instances that a
majority of the peers runs. The gauges `sgc.gateway.instance-group.term`, `.leader`, `.peers`, and `.ready` show the
same. A peer whose storage is lost rejoins the running group as a listener and votes again only once it caught up.
Start the JVM with `--sun-misc-unsafe-memory-access=allow`: the group's gRPC transport uses `sun.misc.Unsafe`. A
refusal names its cause and what to do: `E-SGC-59` for an entry above 64 KiB (keep the data in object storage),
`E-SGC-60` when no majority acknowledged an entry, `E-SGC-61` for invalid settings, `E-SGC-64` for a key store
without its password or trusted certificates, `E-SGC-62` for unreadable TLS material, and `E-SGC-63` when the peer
cannot start.
