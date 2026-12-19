# Statement Intake

`feat~statement-intake~1`

Statement Intake serves the wire protocol of the reference database (the PostgreSQL protocol v3 for now, through the database plugin), opens each session with the client's own login, passes every SQL statement through unchanged, so that clients use their usual drivers and tools and change only the host, and translates event-sourcing messages into the same SQL the generated repositories run.

Status: proposed

Covers:
- `feat~sql-gateway-composer~1`

Needs: req

## Requirements

| Requirement | Scenarios (use case) |
|-------------|----------------------|
| [`req~pass-statements-through-unchanged~1`](requirements/pass-statements-through-unchanged/requirement.md) Pass Statements Through Unchanged | [statement-forwarder](requirements/pass-statements-through-unchanged/statement-forwarder/scenarios.feature) |
| [`req~translate-event-sourcing-messages-into-sql~1`](requirements/translate-event-sourcing-messages-into-sql/requirement.md) Translate Event-Sourcing Messages into SQL | [message-translator](requirements/translate-event-sourcing-messages-into-sql/message-translator/scenarios.feature), [domain-schema-publisher](requirements/translate-event-sourcing-messages-into-sql/domain-schema-publisher/scenarios.feature) |
| [`req~connect-with-the-jdbc-driver~1`](requirements/connect-with-the-jdbc-driver/requirement.md) Connect with the JDBC Driver | [jdbc-driver](requirements/connect-with-the-jdbc-driver/jdbc-driver/scenarios.feature) |
| [`req~run-long-reads-asynchronously~1`](requirements/run-long-reads-asynchronously/requirement.md) Run Long Reads Asynchronously | [long-read-runner](requirements/run-long-reads-asynchronously/long-read-runner/scenarios.feature) |
| [`req~serve-many-sessions-with-few-database-connections~1`](requirements/serve-many-sessions-with-few-database-connections/requirement.md) Serve Many Sessions with Few Database Connections | [connection-pooler](requirements/serve-many-sessions-with-few-database-connections/connection-pooler/scenarios.feature) |
| [`req~route-reads-to-subscribers-and-writes-to-the-reference~1`](requirements/route-reads-to-subscribers-and-writes-to-the-reference/requirement.md) Route Reads to Subscribers and Writes to the Reference | [statement-router](requirements/route-reads-to-subscribers-and-writes-to-the-reference/statement-router/scenarios.feature) |
| [`req~open-sessions-with-the-clients-own-login~1`](requirements/open-sessions-with-the-clients-own-login/requirement.md) Open Sessions with the Client's Own Login | [client-session-opener](requirements/open-sessions-with-the-clients-own-login/client-session-opener/scenarios.feature) |
| [`req~route-each-statement-by-its-schemas-configuration~1`](requirements/route-each-statement-by-its-schemas-configuration/requirement.md) Route Each Statement by Its Schema's Configuration | [statement-route-resolver](requirements/route-each-statement-by-its-schemas-configuration/statement-route-resolver/scenarios.feature) |
| [`req~bound-and-drain-protocol-sessions~1`](requirements/bound-and-drain-protocol-sessions/requirement.md) Bound and Drain Protocol Sessions | [protocol-session-keeper](requirements/bound-and-drain-protocol-sessions/protocol-session-keeper/scenarios.feature) |
| [`req~serve-a-database-neutral-protocol~1`](requirements/serve-a-database-neutral-protocol/requirement.md) Serve a Database-Neutral Protocol | [neutral-protocol-session-server](requirements/serve-a-database-neutral-protocol/neutral-protocol-session-server/scenarios.feature) |
| [`req~plug-in-database-providers~1`](requirements/plug-in-database-providers/requirement.md) Plug In Database Providers | [database-provider-finder](requirements/plug-in-database-providers/database-provider-finder/scenarios.feature) |

Model: [model](model.md), [glossary](glossary.md), [entity model](entity_model_relationship.md), [use cases](use_cases.md), [processes](processes/README.md).
