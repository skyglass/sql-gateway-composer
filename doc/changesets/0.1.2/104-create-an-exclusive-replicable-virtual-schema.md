# GH-104 Create an Exclusive Replicable Virtual Schema

**Milestone:** OS-1

## Goal

A client creates an exclusive replicable virtual schema with one statement; it starts empty, and from then on only the
gateway writes it. Starting from a customer's Iceberg namespace moves to OS-2 with
`create-an-exclusive-replicable-virtual-schema-based-on-iceberg` (maintainer, 2026-12-13: "move iceberg out of OS-1
and move it to OS-2").

Context (maintainer, 2026-12-07): an exclusive replicable virtual schema has its own transaction log, in object storage,
written only through the gateway; its PostgreSQL reference and subscribers follow it (ADR-154, ADR-156), on SeaweedFS
(ADR-155).

## Design (proposed, to be confirmed with the maintainer)

* `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema> USING POSTGRESQL AT <reference> [, <subscriber> ...]` and
  `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema>`, through the gateway. The DBA has created the empty schema on
  every PostgreSQL database (ADR-58). `BASED ON POSTGRESQL SCHEMA` comes with
  `create-an-exclusive-replicable-virtual-schema-based-on-a-postgresql-schema`, `BASED ON ICEBERG` and
  `TRANSACTION_LOG = 'ICEBERG'` in OS-2; both are refused before with an error code and a mitigation.
* The schema starts empty, and its first structure version, the empty one, is recorded with the declaration for
  `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` and `apply-ddl-safely`.
* **No write before the log (G1):** until `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` writes
  the schema's log, a declared schema refuses every write and every structure change through the gateway with an error
  code and a mitigation that says the log is not written yet; reads pass (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **A state per database (G2):** the reference and each subscriber have their own state, `ready`, `unreachable`, or
  `deviating`, shown by `SHOW GATEWAY SCHEMAS`. A database that cannot be validated at `CREATE` refuses the whole
  statement and names the database, so a declaration is all or nothing (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **Who owns and who declares (maintainer, 2026-12-20: "confirm all", proven by DB-18):** on every database the
  schema is owned by a role whose only member with its privileges is that database's apply login (or by the apply
  login itself); the DBA who declares it is a member of the owner role without `SET` or `INHERIT`, which ADR-173's
  `pg_has_role(..., 'MEMBER')` admits and which cannot write; clients get `SELECT` only.
* **Exclusive, as far as grants can tell (G5):** at the declaration and at every readiness check, no login other than
  the database's apply login (`sgc.gateway.references.<name>.apply-user`) owns the schema or holds `INSERT`, `UPDATE`,
  `DELETE`, or `TRUNCATE` on it or its tables, also inherited, or may `SET ROLE` to a login that does; a deviation refuses the declaration, or later sets the database's state
  to `deviating` and turns readiness down. A superuser passes every grant, so only the detection of
  `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema` (ADR-212) finds its write; the user guide says so
  (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **Subscribers are references (G4):** `AT <reference> [, <subscriber> ...]` names configured references, each with its
  own apply and catalog login; an unknown name is refused with an error code and a mitigation (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **One declaration, also with several instances (G6):** a second declaration of the same schema, also from another
  instance at the same moment, is refused (ADR-52). `DROP` ends the declaration; the schema stays for the DBA. Keeping the log
  objects for the retention moves to `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`, which
  writes the first ones (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **Capture readiness reported early (G7):** the declaration runs the provider's `CaptureReadiness` (ADR-213) on each
  database and answers each problem as a warning with its error code; it refuses nothing until
  `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema` needs the capture (gap review of GH-104, maintainer, 2026-12-20: "confirm all").
* **A row, not an aggregate (G3):** the declaration is a row of `sgc_gateway_schema` with its audit rows (ADR-173,
  ADR-77); travelling back in time and replaying it come with
  `replicate-the-gateways-configuration-as-an-exclusive-replicable-virtual-schema` (gap review of GH-104, maintainer, 2026-12-20: "confirm all").

### Contract

* **Precondition:** the DBA created the empty schema on every database the statement names; each is a configured
  reference with an apply and a catalog login; the session's login owns the schema or is the DBA (`pg_has_role`).
* **Postcondition of `CREATE`:** one row of `sgc_gateway_schema` with its audit row and a state per database, every
  database `ready`, the empty structure version recorded; or a refusal that names the first database and its reason,
  with nothing registered.
* **Invariants:** a schema has at most one declaration; until its log is written, no write or structure change of a
  client reaches its databases through the gateway; a database is `ready` only while no login other than its apply
  login may write the schema.
* **Interruption:** an instance that stops after validating and before registering has registered nothing, and the
  client sends the statement again; one that stops after registering and before answering has registered the schema,
  and the resent `CREATE` is refused as already declared, which `SHOW GATEWAY SCHEMAS` confirms; `DROP` is the same
  the other way round.

## Dependencies

* `declare-gateway-schemas-with-sql`
* `probe-transaction-logs-in-object-storage`
* `declare-each-schemas-configuration-and-route-statements-by-it`
* `pass-postgresql-statements-through-with-the-clients-own-login`

## Demo Slice (Rewind Bank)

Dana creates the exclusive replicable virtual schema `bank` on a PostgreSQL reference and one subscriber, and
`SHOW GATEWAY SCHEMAS` shows both databases `ready`; a `CREATE TABLE bank.accounts` is refused until the log is
written (creating `accounts` moved to `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`).

## Acceptance Criteria

* A declaration never creates the schema (ADR-173): a schema missing on a database is refused with SQLSTATE `42501`,
  an error code, and a mitigation that names the DBA's step; an existing one is validated (empty, only the apply login
  may write it) before it is registered, and the client gets a success answer.
* `SHOW GATEWAY SCHEMAS` lists the mode `EXCLUSIVE_REPLICABLE` and a last column `databases` with each database's
  state; a client that reads the columns by name is unaffected (maintainer, 2026-12-20: "confirm all").
* (`Slow`) The statement declares the schema on the reference and the subscriber; a missing schema on a database, an
  unknown reference, `BASED ON ICEBERG`, and `TRANSACTION_LOG = 'ICEBERG'` are refused with their reasons; `DROP` ends
  the declaration.
* A write or a structure change into a declared schema is refused with its error code until the log is written; a read
  passes.
* Each database's state is shown; a grant that lets another login than the apply login write the schema refuses the
  declaration, and when it appears later, sets the database to `deviating` and turns readiness down.
* Two instances declaring the same schema at once register it once, and the other is refused.
* A capture readiness problem of a database is answered as a warning with its error code.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [x] Specify the requirement and its scenarios; add "exclusive replicable virtual schema" and "transaction log" to the
      context's glossary.
- [x] Write the statements, the declaration row with its per-database state, the grant check, and the status view.
- [x] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* dsn~exclusive-replicable-virtual-schemas~1

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, `PLAN.md`, `doc/design/open_issues.md` (none open), ADR-77, ADR-154, ADR-156, ADR-173,
ADR-212, ADR-213, the changesets of the four dependencies, `doc/backlog/033.2-...`, `033.2.5-...`, `033.3.1-...`,
`033.1.1-...`, `033.4.1-...`, the user guide's reference settings, and the reference project's declaration of
replicable virtual schemas with SQL (its per-schema state that refuses statements until ready).

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | each criterion maps to a design bullet and ADR-154 or ADR-173; was: time travel unreachable before 033.3.1 (G3) | |
| trace-targets-exist | REQUIRED | PASS | `dsn~exclusive-replicable-virtual-schemas~1` exists (ADR-154) | |
| dependencies-done | REQUIRED | PASS | changesets 025, 027, 029, and 054 | |
| open-questions-resolved | REQUIRED | PASS | G1 to G7 confirmed (maintainer, 2026-12-20: "confirm all") | |
| scope-stays-in-bounds | FLAG | PASS | writes wait for 033.2 (G1); the detection of direct writes is 033.2.5 (G5) | |
| failure-paths-tested | FLAG | PASS | a missing schema, an unknown reference, a foreign write grant, two instances at once, and Iceberg options have criteria | |
| scales-without-architecture-change | FLAG | PASS | one row per declaration and a grant check per readiness run; no per-write cost | |
| events-stay-the-source-of-truth | FLAG | PASS | the declaration is configuration in plain tables with audit rows (ADR-77); its log comes with 033.3.1 | |
| built-as-the-gateways-own-client | FLAG | PASS | a row of the configuration schema, as ADR-77 and ADR-173 require | |
| contract-derived-before-code | FLAG | PASS | the contract above, with the interruption between registering and answering | |

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| A declaration never creates the schema; a missing schema is refused with `42501`, an error code, and the DBA's step; an existing one is validated before it is registered, and the client gets a success answer | `exclusive-schema-declarer/scenarios.feature` in `GatewayCucumberIT` (`ExclusiveSchemaDeclarerUseCaseAcceptanceTest`, real PostgreSQL, 20 of 20 examples green on 2026-12-20); `schema_declaration_domain_service.feature` in `DomainClassCucumberTest`; `ExclusiveSchemaDeclarerUseCaseTest` | Verified |
| `SHOW GATEWAY SCHEMAS` lists `EXCLUSIVE_REPLICABLE` and a last column `databases` | the listing steps of the use-case scenarios; `ProtocolGatewayStatementsTest` (six columns, `databases` last) | Verified |
| (`Slow`) declares on the reference and the subscriber; a missing schema, an unknown reference, `BASED ON ICEBERG`, and `TRANSACTION_LOG = 'ICEBERG'` are refused; `DROP` ends the declaration | the use-case scenarios on the reference `rewind-bank` and the subscriber `rewind-bank-copy`; `AntlrGatewayStatementParserTest` | Verified |
| A write or a structure change into a declared schema is refused until the log is written; a read passes | `statement_router_domain_service.feature` (refuses a write to an exclusive schema until its log is written) | Verified |
| Each database's state is shown; another writer refuses the declaration, and later sets `deviating` and turns readiness down | the use-case scenarios (grant before and after the declaration, readiness through `exclusiveSchemasHealthIndicator`); `CatalogDatabaseInspectorTest`, `ExclusiveSchemasHealthIndicatorTest`, `PostgresqlStructureCatalogTest` | Verified |
| Two instances declaring at once register it once, and the other is refused | the use-case scenario through both instances at the same moment; `ExclusiveSchemaDeclarerUseCaseTest.refusesTheSecondOfTwoDeclarationsThatInspectedAtTheSameMoment` | Verified |
| A capture readiness problem is answered as a warning with its error code | the use-case scenario with W-SGC-163; `CatalogDatabaseInspectorTest` | Verified |
| The demo slice's documents exist and are traced | `doc/demo/rewind-bank/requirements/create-the-bank-schema-exclusively/` (`@pending @component`, like every Rewind Bank slice until `sgc-demo` runs it); OpenFastTrace trace green | Verified |
