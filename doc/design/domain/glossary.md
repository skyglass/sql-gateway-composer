# Glossary

The terms that every bounded context shares. Each context's own terms are in its `glossary.md`; the actors are in
[actors.md](actors.md).

| Term | Definition |
|---|---|
| Event sourcing | Storing every change as an immutable event and deriving the state from the events. |
| Failed publication | A module event whose listener failed its last retry; it waits in the publication registry as the listener's dead letter until it is resubmitted or purged (ADR-134, ADR-159). |
| Module event | An event between the gateway's application modules, delivered after the publishing transaction commits; its ID is its idempotency key (ADR-134). |
| Processed mark | The record that a listener had the effect of an event, written in the transaction of the effect, so a redelivered or resent event has none (ADR-117, ADR-134). |
| Database plugin | The module that implements the database SPI for one database (PostgreSQL for now). |
| Reference database | The database that decides every transaction; the others are its subscribers. |
| Configuration database | The gateway's own PostgreSQL database, holding its event-sourced state. |
| Domain schema | The JSON description of an application's aggregates, events, and channels (composition). |
| Replicable schema | A schema the gateway replicates to subscriber databases through its own transaction log, in one of two kinds: a captured replicable schema or an exclusive replicable virtual schema (ADR-160). |
| Captured replicable schema | A replicable schema declared with `CREATE REPLICABLE SCHEMA`: the gateway captures every committed transaction from the reference database's native transaction log (PostgreSQL: the write-ahead log, by logical decoding) into its own transaction log, and applies it to every subscriber; clients may also write the reference directly (replication, ADR-160). |
| State checkpoint | The derived state of one aggregate at a recorded event position, from which a load, an as-of read, or a rebuild replays only later events; written by the instance that owns the aggregate's partition (ADR-110). Not an Iceberg table snapshot; older IDs and slugs say "snapshot" and keep their names. |
| Exclusive replicable virtual schema | A schema whose PostgreSQL databases, its reference and its subscribers, follow its own transaction log, which only the gateway writes; it may start from a customer's Iceberg namespace or an existing PostgreSQL schema and is independent of it afterwards (ADR-154, ADR-160). |
| Native transaction log | A database's own record of its committed transactions, read through the provider's `NativeTransactionLogReader`, which every provider of a reference database implements (replication, ADR-160). |
| Transaction log | The ordered, checksummed entries of a replicable schema in object storage, in the proprietary or the Iceberg-compatible format (ADR-156). |
