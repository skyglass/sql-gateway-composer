# Replication Glossary

The ubiquitous language of the replication bounded context (naming: ADR-23). Actors and shared terms are in the [global glossary](../glossary.md).

| Term | Definition |
|---|---|
| Replicable schema | A schema the gateway replicates to subscriber databases through its own transaction log, in one of two kinds: a captured replicable schema or an exclusive replicable virtual schema (ADR-160). |
| Captured replicable schema | A replicable schema declared with `CREATE REPLICABLE SCHEMA`, whose committed transactions the gateway captures from the reference database's native transaction log into its transaction log and applies to every subscriber (ADR-160). |
| Exclusive replicable virtual schema | A replicable schema that only the gateway writes: a write commits to the transaction log first, and the reference and the subscribers follow it (ADR-154, ADR-160). |
| Native transaction log | A database's own record of its committed transactions, such as PostgreSQL's write-ahead log; the gateway reads it through the provider's `NativeTransactionLogReader` and translates it into its transaction log (ADR-160). |
| Subscriber | A database that receives every transaction of a replicable schema in commit order and can become the reference. |
| Journal | The ordered record of the committed transactions of the replicable schemas, kept in the configuration database. |
| Chained checksum | The checksum of a transaction's canonical rows together with the checksum of the previous journal entry, so that a lost, reordered, or changed transaction changes every later checksum. |
| Applied position | The last journal position a subscriber applied, stored in the subscriber in the same transaction. |
| Promotion | Making a subscriber the reference after the reference has been unreachable for the configured time. |
