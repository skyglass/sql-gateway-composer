# Statement Router Domain Service

`dom~statement-router-domain-service~1`

The Statement Router decides the route of one analyzed statement from the configurations of the schemas it names
(ADR-177) and the transaction's write mode (ADR-150): a read passes through to its reference database; a write, a DDL
statement, or a statement outside the grammar on a replicable or an exclusive replicable schema takes the route
`REPLICATE`, which is refused until its issue adds the path, except a write or a DDL statement on an exclusive
replicable schema, which goes into the schema's transaction log (`commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`); an asynchronous one on any other schema takes the route `BUFFER`, also on a schema that no
statement declared, and a synchronous one passes through, also on a buffered schema; a session statement (transaction control, `SET`, `SHOW`) goes to the session
schema's reference. A name without a schema belongs to the session's schema, and a schema without a configuration is
pass-through on the default reference; in a client session, on the session's reference, and a statement on another
reference than the session's is refused, since the session reaches only its own. Its rules are the scenarios of
[statement_router_domain_service.feature](statement_router_domain_service.feature), run by
`StatementRouterDomainServiceDomainAcceptanceTest`.

Needs: scn
