# SQL Gateway Composer 0.1.2, released ????-??-??

## Summary

* `sgc-jdbc` reads a time with a time zone in the application's time zone, as PostgreSQL's driver does.
* The transaction log's own format is proven on SeaweedFS: mixed batches of several logs are uploaded, committed in
  the instance group, and compacted into per-log objects with a chained checksum, every entry once and in order; two
  compactors racing for one position never overwrite each other (`doc/experiments/transaction-logs.md`).
* A DBA sets up the database from one page of the user guide, as SQL: the DBA without superuser, the gateway's own
  user, each client's login, schemas, and grants, and the settings of managed PostgreSQL; every test runs exactly
  those blocks, and the gateway needs no superuser and creates no role or grant.
* A job that runs once in the installation, such as the record purge, runs only on the leader of the instance group:
  stop the leader and another instance takes the job over within about one election timeout. Every instance sees
  when a job last succeeded; a stuck run is restarted, a job that keeps failing locally moves the leadership, and a
  former leader's writes are refused once its successor wrote.
* Keycloak admits, PostgreSQL authorizes: a client reaches the database through the gateway only while its Keycloak
  account is enabled and holds `sgc-gateway-client`, checked at a token login and its renewals, before a password login
  is relayed, and every few minutes for open password sessions, which end when their account is disabled. A refused
  login looks like a wrong password; a client refused 20 times a minute raises one warning and a metric. Error codes of
  the gateway are now `E-SGC-<n>` and `W-SGC-<n>`.
* A client-secret login that fails, for a wrong secret, an unknown client, or a disabled one, gets the same answer as a
  wrong password, so nobody learns which clients exist; a client disabled in Keycloak loses its open session at its
  next token renewal.
* A person's tool, such as DBeaver, `psql`, or `sgc-jdbc` with `refreshToken`, logs in with her refresh token instead
  of a short-lived access token: the gateway exchanges it for her own access token and keeps her session going with
  the newest refresh token, until the realm refuses a renewal.
* A write to a buffered schema that names a table, column, or function PostgreSQL does not have, or an ambiguous
  column, is refused at once with PostgreSQL's own SQLSTATE and an error code; what the checks cannot judge passes, a
  column the DBA just added is never refused, and every statement nested deeper than
  `sgc.gateway.intake.max-expression-depth` is refused before parsing. The gateway reads structures with a catalog login
  that reads no row.
* A deposit whose amount is `'eleven'`, or a `true` for a number, is refused at once with PostgreSQL's own SQLSTATE,
  naming the column and never the value; a date and anything the gateway cannot type pass. Each statement text is parsed
  once per instance: a kept text takes about 0.1 µs, a new 10 KB statement under 2 ms at p99.
* A client writes asynchronously with `/* sgc: async */` or `SET sgc.write_mode = 'async'` and is answered in about
  9 ms, once its transaction is durable in the schema's write log in object storage, before PostgreSQL has it. The
  leader applies the log in order, many transactions in one commit, with the gateway's apply login; a resend with the
  same idempotency key is applied once, also after a crash or through another instance. A transaction PostgreSQL
  refuses becomes a dead letter while the rest of its batch is applied, and the session that wrote it gets
  `W-SGC-97` with its next answer; a full backlog is refused with a retryable `E-SGC-95`.
* A schema needs no declaration: the DBA creates it with its grants, and the gateway passes it through.
  `CREATE GATEWAY SCHEMA` and `DROP GATEWAY SCHEMA` are removed and refused with `E-SGC-118`, which says so; the
  upgrade removes the pass-through declarations of earlier releases, with an audit row each. `SHOW GATEWAY SCHEMAS`
  lists only the schemas of your reference that your role may use, and names who declared one only to that role.
* When the DBA drops a buffered schema, or takes the apply login's `USAGE` on it, the leader ends its registration
  once its write log is applied, unapplied transactions becoming dead letters first, with an audit row and
  `W-SGC-119`; a refusal on one table ends nothing, and the next asynchronous write registers the schema again.
* A gateway instance that lost its Raft storage leaves the instance group before it starts, rejoins as a listener,
  and votes again once it caught up; it had stayed a listener whose log the leader never filled. The tests wait for
  readiness and the apply instead of asking once, with short intervals of their own.
* The gateway sees every change of a schema in PostgreSQL's own log, also an `UPDATE` a DBA makes directly on the
  database, and tells its own commits apart by their mark. Capture is a plugin of the database provider, proven by a
  compatibility kit any database can run; before a capture starts, the gateway names each missing setting, right, or
  key with `E-PG-13` to `E-PG-17` and what to do (`doc/experiments/change-visibility.md`).
* Dana declares an empty schema exclusive with `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT
  "rewind-bank", "rewind-bank-copy"`: the gateway checks on every database that the schema exists, is empty, and only
  the apply login may write it, and `SHOW GATEWAY SCHEMAS` shows each database `ready`, `unreachable`, or
  `deviating`; a later grant to another writer turns readiness down. Writes wait for the transaction log, and the user
  guide shows the DBA's setup of the owner role.

* Rewind Bank's teller writes an exclusive replicable virtual schema through the gateway: each write and structure
  change enters the schema's own log in object storage and reaches the reference and every subscriber once, in log
  order, with the same `now()` and `gen_random_uuid()` values. A constraint violation answers PostgreSQL's own SQLSTATE
  without the value; a damaged log chunk halts the log and turns readiness down until it is restored.
* The apply of a transaction log watches itself: `sgc.buffer.apply.oldest-unapplied-age` shows how long each schema's
  oldest unapplied transaction has waited, and `W-SGC-178` warns once when it passes
  `sgc.gateway.buffer.apply.unapplied-age-limit`. A transaction that changes more rows than
  `sgc.gateway.buffer.apply.max-changed-rows` becomes a dead letter at apply, and a write whose deadline passes while
  its batch waits is never applied late.
* A dead letter of a transaction log is the same on every database: a copy that was far behind, or restarted, skips
  exactly what the reference refused, and a copy that fails what the reference applied waits with `W-SGC-180` instead
  of diverging. A writer of the schema repairs the cause and runs `RETRY GATEWAY DEAD LETTER '<transaction ID>'`,
  which applies the writes once on every database; `SHOW GATEWAY OUTCOME` names the retry. Dead letters are deleted
  after `sgc.gateway.apply.dead-letter-retention`, and `sgc.apply.dead-letters.overdue` counts them before that.

## Features

* GH-54: Probe Transaction Logs in Object Storage
* GH-56: Return Database Administration to the DBA with Fixtures
* GH-58: Run Scheduled Jobs on the Leader Only
* GH-60: Authorize Clients with Keycloak Roles and PostgreSQL Grants
* GH-62: Refuse Every Failed Protocol Login Alike and End a Disabled Client's Session
* GH-64: Log In with a Refresh Token
* GH-66: Check Buffered Writes against Cached Structures at Intake
* GH-68: Infer Types and Cache the Analysis at Intake
* GH-70: Buffer Asynchronous Writes of a Schema in the Gateway
* GH-74: Remove Pass-Through Declarations and Require an Existing Schema
* GH-76: End a Buffered Registration When Its Schema Is Gone
* GH-80: Read Your Asynchronous Writes in the Same Session
* GH-82: Decide Asynchronous Writes by Grant Snapshots
* GH-84: Refuse a Resend That Is Not the Same Transaction
* GH-86: Record Asynchronous Writes That Changed No Row
* GH-92: Show the Outcome of an Asynchronous Transaction
* GH-94: Confirm a Grant Refusal by a Fresh Catalog Read
* GH-96: Order Buffered Writes with Producer Sessions and Deadlines
* GH-98: Write Synchronously and Asynchronously with Three Clients
* GH-100: Run Long Reads Asynchronously and Fetch Their Results Later
* GH-102: Prove That Logical Decoding Reveals Every Change of a PostgreSQL Table
* GH-104: Create an Exclusive Replicable Virtual Schema
* GH-106: Pin Non-Deterministic Values and Refuse What Cannot Be Replicated
* GH-108: Commit Writes to the Transaction Log and Apply Them to PostgreSQL
* GH-111: Batch the Apply of the Transaction Log and Isolate a Failing Transaction
* GH-113: Keep a Dead-Letter Log of the Transaction Log's Apply
* GH-115: Compact the Transaction Log into Day Objects

## Bug Fixes

* `sgc-jdbc` returned a `timetz` value in its own offset instead of the application's time zone.
* The realm's own application clients were refused at token and client-secret logins after GH-60, because their
  tokens lacked `sgc-gateway-client`; their scope mappings now carry it.
* A PostgreSQL-protocol session idle for more than 5 seconds was closed without an answer, because Spring Boot set
  `server.jetty.connection-idle-timeout` on the protocol connector too; it now keeps `sgc.gateway.protocol.idle-timeout`.
* GH-78: Steady the Readiness and Raft Rejoin Tests
* GH-88: Keep an Asynchronous Transaction After a Committed Synchronous One
