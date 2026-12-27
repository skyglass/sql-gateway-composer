# Statement Intake Domain Classes

The domain classes of statement intake that hold business rules, each specified by a `dom` item with one scenario per
rule (ADR-41), run by `DomainClassCucumberTest`.

| Domain class | Item | Scenarios |
|---|---|---|
| [Statement Router Domain Service](statement_router_domain_service.md) | `dom~statement-router-domain-service~1` | [statement_router_domain_service.feature](statement_router_domain_service.feature) |
| [Write Mode Marker](write_mode_marker.md) | `dom~write-mode-marker~1` | [write_mode_marker.feature](write_mode_marker.feature) |
| [Client Transaction](client_transaction.md) | `dom~client-transaction~1` | [client_transaction.feature](client_transaction.feature) |
| [Schema Declaration Domain Service](schema_declaration_domain_service.md) | `dom~schema-declaration-domain-service~1` | [schema_declaration_domain_service.feature](schema_declaration_domain_service.feature) |
| [Protocol Sessions](protocol_sessions.md) | `dom~protocol-sessions~1` | [protocol_sessions.feature](protocol_sessions.feature) |
| [Database Provider Catalog](database_provider_catalog.md) | `dom~database-provider-catalog~1` | [database_provider_catalog.feature](database_provider_catalog.feature) |
| [Neutral Protocol Admission](neutral_protocol_admission.md) | `dom~neutral-protocol-admission~1` | [neutral_protocol_admission.feature](neutral_protocol_admission.feature) |
| [Own Asynchronous Writes](own_asynchronous_writes.md) | `dom~own-asynchronous-writes~1` | [own_asynchronous_writes.feature](own_asynchronous_writes.feature) |
| [Long Read](long_read.md) | `dom~long-read~1` | [long_read.feature](long_read.feature) |
| [Replicated Write Pinner Domain Service](replicated_write_pinner_domain_service.md) | `dom~replicated-write-pinner-domain-service~1` | [replicated_write_pinner_domain_service.feature](replicated_write_pinner_domain_service.feature) |
| [Read Floor](read_floor.md) | `dom~read-floor~1` | [read_floor.feature](read_floor.feature) |
