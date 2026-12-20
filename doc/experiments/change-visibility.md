# What the Gateway Can See of a Change Made Directly on PostgreSQL

Whether the gateway can see every change of a table of a replicable schema, also one a client makes directly on
PostgreSQL and not through the gateway, and what that costs, measured on 2026-12-20
(`prove-that-logical-decoding-reveals-every-change-of-a-postgresql-table`). It informs ADR-160
(`dsn~replicable-schemas-share-the-gateways-transaction-log~1`, the `NativeTransactionLogReader`) and the
requirement `req~journal-only-writer~1` (`refuse-direct-writes-to-an-exclusive-replicable-virtual-schema`).

## How it was measured

`ChangeVisibilityProbeIT` (module `sgc-database-postgresql`, not `Slow`, about 2 s) runs on the shared test database,
PostgreSQL 18.7 (`postgres:18`) with pgjdbc, which `SharedTestDatabase` starts with `wal_level=logical`,
`track_commit_timestamp=on`, `max_replication_slots=10`, and `max_slot_wal_keep_size=1GB`. A lost slot is proved by
`SlotRetentionProbeIT` (`Slow`) on a server of its own with `max_slot_wal_keep_size=32MB`, because the bound is the
server's and would lose every slot of the shared one. Each test has a schema, a publication `FOR TABLES IN SCHEMA`, and
a logical replication slot of its own (`pgoutput`), and drops them. It reads the slot with
`pg_logical_slot_peek_binary_changes` (protocol version 1) and decodes the first byte of each message
(`B`egin, `R`elation, `I`nsert, `U`pdate, `D`elete, `T`runcate, `O`rigin, `C`ommit). Writers are the shared container's
DBA, `sgc_dba`, who is no superuser as on a managed PostgreSQL (ADR-59), and the container's superuser.

## Results

| Question | Answer | Test |
|---|---|---|
| Does decoding report `INSERT`, `UPDATE`, `DELETE`, `COPY`, and `TRUNCATE`? | Yes, every one, each transaction with its commit time in its `Begin` message. `COPY` arrives as inserts. | `decodingReportsEveryKindOfRowChangeWithItsCommitTime` |
| Does it name the committing role? | **No.** No message carries the role or the session (DB-13). | `decodingNamesNoRoleAndMissesDdlSequencesAndLargeObjects` |
| What does it miss? | DDL (`ALTER TABLE`), sequence increments, and large objects: none of them reaches the slot. A changed table shows only as a new `Relation` message before its next row change. | same |
| Can it tell the gateway's own writes from foreign ones? | **Yes, by a replication origin.** A session that sets up an origin (`pg_replication_origin_session_setup`) marks its commits; decoding reports them with an `Origin` message naming it, and the option `origin = none` leaves them out, so only foreign writes remain. Creating and using an origin needs a superuser or a grant of the origin functions (DB-15). | `aReplicationOriginMarksTheGatewaysOwnCommitsSoDecodingCanLeaveThemOut` |
| Does the commit time of a table's rows show every direct write (the reference project's detector)? | **No.** The newest `pg_xact_commit_timestamp(xmin)` of the rows moves with `INSERT`, `UPDATE`, and `COPY`, but a `DELETE` leaves it unchanged, and a `TRUNCATE` leaves no rows to ask (DB-14). A `TRUNCATE` changes the table's `relfilenode`, a `DELETE` nothing visible. | `theCommitTimesOfRowsMissADeleteAndATruncateButTheTablesFileShowsATruncate` |
| What does an event trigger capture of DDL? | Every DDL command with its tag and object (`ALTER TABLE probe.account`), but only a superuser may create one: the DBA is refused with `42501`. | `onlyASuperuserCreatesAnEventTriggerWhichSeesTheDdlOfTheSchema` |
| Which login may create a slot? | One with the `REPLICATION` attribute (or a superuser). The DBA of a managed PostgreSQL has neither: the slot is refused with `42501`, and the readiness check reports it (`E-PG-14`). | `aSlotNeedsTheReplicationAttributeWhichTheDbaDoesNotHave` |
| What does a slot cost while nobody reads it? | It keeps every segment of the write-ahead log from its position on. `max_slot_wal_keep_size` bounds it: past the bound and a checkpoint, the slot's `wal_status` is `lost`, and reading it fails with `55000`; the changes in between are gone for the gateway. Without the bound (the default, `-1`), the log grows until the disk is full. | `SlotRetentionProbeIT` |

## What follows

* **Decoding sees every row change, but not who made it.** A gateway that replicates a schema from the write-ahead log
  (ADR-160) receives every row change of a direct writer; to tell a foreign write from its own, its apply login marks
  its own commits with a replication origin, and the capture reads the slot twice in effect: everything for the
  transaction log, and the writes without the gateway's origin as foreign writes.
* **The commit-time comparison is not enough on PostgreSQL:** it misses `DELETE` and `TRUNCATE`. It is cheap and needs
  no rights, but it would leave a replica silently stale after a deleted row.
* **DDL needs a second detector:** an event trigger (a superuser installs it once) or a comparison of the schema's
  catalog with the one the gateway recorded.
* **The rights are a security decision:** a login with `REPLICATION` reads every row change of every published table,
  past the grants of the tables, and an unread slot can fill the database's disk. The DBA's guide must set
  `max_slot_wal_keep_size`, and a lost slot must be reported as a gap that needs a new baseline.
* **A managed PostgreSQL** needs its own switch for logical decoding (a parameter such as
  `rds.logical_replication` or `cloudsql.logical_decoding`) and a role the provider gives the replication right; this
  probe ran on a self-managed container only (unproven there).

The detection of foreign writers was decided with the maintainer from these results (ADR-212, 2026-12-20), and change
capture became three optional parts of a database provider (ADR-213): `ChangeCaptureCompatibilityKit` proves them for
any provider, and `PostgresqlChangeCaptureIT` runs it on PostgreSQL, where it found two more limits: a replication
origin is used by one session at a time (DB-16), and a published table without a key refuses its updates and deletes
(DB-17).
