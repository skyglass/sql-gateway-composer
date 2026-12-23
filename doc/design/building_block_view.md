# Building Block View

| Module | Responsibility | Depends on |
|---|---|---|
| `sgc-errors` | error codes with mitigations | |
| `sgc-database-spi` | `DatabaseProvider` (ADR-151), with the optional ports `SqlDialect`, `WireProtocolServer`, `LoginForwarder`, `GrantInspector`, `NativeTransactionLogReader` (required of a reference database), `ChannelNotifier` | `sgc-errors` |
| `sgc-database-postgresql` | the PostgreSQL provider, the first of the pluggable database providers | `sgc-database-spi` |
| `sgc-database-postgresql-transaction-logs` (planned, created by `keep-the-transaction-log-in-iceberg-format`; in OS-1 the log applier of `sgc-database-postgresql` applies the proprietary format) | the PostgreSQL adapters of both transaction log formats, part of the PostgreSQL provider's distribution (ADR-156) | `sgc-database-spi` |
| `sgc-identity-spi`, `sgc-identity-keycloak` | token validation, subject mapping | `sgc-errors` |
| `sgc-object-storage` | `ObjectStorage`, one port to keep objects in S3-compatible storage with a conditional create: a directory for tests, and S3 for SeaweedFS and Amazon S3 (ADR-155) | `sgc-errors` |
| `sgc-model` | annotations, `AggregateLifecycle`, domain schema, event envelope, REST model | |
| `sgc-composer` | annotation processor: model from specification, domain schema, repositories, DDL | `sgc-model`, `sgc-database-spi` |
| `sgc-jdbc` | JDBC driver `jdbc:sgc://`: a thin driver over the gateway's WebSocket protocol, failover, Keycloak login, messages (ADR-153) | `sgc-errors` |
| `sgc-cloudbeaver` | A CloudBeaver Community Edition plugin that declares and enables `sgc-jdbc`, and a Dockerfile of CloudBeaver with it (ADR-199) | none; the image takes `sgc-jdbc`'s self-contained jar |
| `sgc-client` | `CommandGateway`, `EventProcessor`, `ChannelConsumer`, admin client | `sgc-model` |
| `sgc-gateway` | `intake`, `access`, `operations`, `replication` (Spring Modulith) | SPIs, plugins at runtime, composer at build time |
| `sgc-test-support` | the shared PostgreSQL container | |
| `sgc-demo` | Rewind Bank, on a configured number of nodes | `sgc-client`, `sgc-jdbc`, `sgc-composer` |
| `sgc-coverage` | the combined coverage reports of every product module, built, never shipped | every product module |

`DatabaseNeutralityArchitectureTest` keeps every database-specific dependency inside a plugin (ADR-56).
