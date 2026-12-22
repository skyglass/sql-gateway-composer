# Schema Declaration Domain Service

`dom~schema-declaration-domain-service~1`

The Schema Declaration decides what a removed declaration statement gets, and what a client sees when it lists the
declarations and registrations (ADR-173). A schema needs no declaration, so `CREATE GATEWAY SCHEMA` and `DROP GATEWAY
SCHEMA` are refused, inside a transaction or not, with SQLSTATE `0A000` and an error code whose mitigation says that
the DBA creates the schema and the gateway passes it through. A listing shows only the session's reference, only the
schemas the session's role may use (as the database decides in the client's own session), and no pass-through row an
older release left; it names who declared a schema only to that role. A listing inside a transaction is refused, since
the database's answer about the role's privileges must not depend on the transaction's state.

It also decides the declaration of an exclusive replicable virtual schema (ADR-154, ADR-173,
`create-an-exclusive-replicable-virtual-schema`) from what an inspection of each database found: a statement inside a
transaction (`E-SGC-30`), an option of a later issue (`E-SGC-160`), an unknown database (`E-SGC-156`), and a schema
already declared (`E-SGC-159`) are refused first; then each database, in the statement's order, refuses the
declaration when it does not answer (`E-SGC-162`), does not hold the schema or the declarer is no member of its owner
role (`42501`, `E-SGC-155`, the same refusal for both), holds a table (`E-SGC-157`), or lets another login than its
apply login write the schema (`E-SGC-158`, naming the login). Only when every database is fit is the schema declared,
each database `ready`, with a warning `W-SGC-163` for each problem of a database's change capture. Later, a database
that does not answer is `unreachable`, and one that lets another login write is `deviating`. A `DROP` of a schema
that is not declared is refused (`E-SGC-161`). Its rules are the
scenarios of [schema_declaration_domain_service.feature](schema_declaration_domain_service.feature), run by
`SchemaDeclarationDomainServiceDomainAcceptanceTest`.

Needs: scn
