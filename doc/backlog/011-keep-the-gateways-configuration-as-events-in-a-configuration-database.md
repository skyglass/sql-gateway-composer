# Keep the Gateway's Configuration as Events in a Configuration Database

**Milestone:** OS-1

## Goal

Give the gateway its configuration database, migrated by Flyway, and persist its own state as event-sourced aggregates with repositories the composer generates.

## Design (proposed, to be confirmed with the maintainer)

* `sgc-gateway` runs the composer as its own annotation processor (ADR-77); `ConfigurationSetting` is an `@Aggregate` with `SettingChanged` events; its generated migration and `V1__create_configuration_schema.sql` run with Flyway at startup, under Flyway's lock, so instances that start together migrate once (ADR-6).
* Spring Modulith's event publication registry uses the same database (ADR-5).
* Settings are read from the state table; an instance learns of a change from LISTEN/NOTIFY as a wake-up and the state as the truth (ADR-47, ADR-52).
* `HexagonalArchitectureTest` (ADR-20) checks the layers since GH-6; it gains the rules of aggregates, entities, and
  repositories with the gateway's first aggregate, and `JMoleculesArchitectureTest` (ADR-42) starts here.

## Dependencies


## Demo Slice (Rewind Bank)

The gateway that serves Rewind Bank keeps its settings as events.

## Acceptance Criteria

* The scenarios of `statement-policy-evaluator` (`req~client-authorization~1`) pass, rewritten to ADR-147 (moved from
  `authorize-clients-with-keycloak-roles-and-postgresql-grants`, maintainer, 2026-12-14).
* The scenarios of `configuration-database-migrator` and `configuration-event-recorder` pass.
* Two instances starting together migrate once (`ConfigurationDatabaseIT`).
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Wire the composer into the gateway build.
- [ ] Write `ConfigurationSetting` and its use cases.
- [ ] Promote ADR-6, ADR-67, ADR-77 to `draft`.
- [ ] Add the aggregate, entity, and repository rules to `HexagonalArchitectureTest`; add `JMoleculesArchitectureTest`;
      promote ADR-42 to `draft`.
- [ ] Add the use-case tests of the first use case (from `adopt-the-spring-platform-and-the-general-architecture-tests`):
      `UseCaseArchitectureTest` (every use case has its `<Name>UseCaseAcceptanceTest` glue and fixture, and its `@When`
      steps call exactly one use case, ADR-7, ADR-21), `CommandArchitectureTest` (every command of `model.md` names its
      actor, aggregate, events, and failures), and `UseCaseDrivenApiArchitectureTest` (endpoints run use cases over the
      domain model, never CRUD on tables, ADR-19, ADR-20).
- [ ] Remove `failIfNoTests = false` from `DomainClassCucumberTest` with the first `@domain` scenario (ADR-7).
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~keep-the-configuration-in-a-configuration-database~1
* req~keep-the-gateways-own-state-as-events~1
* dsn~gateway-configuration-in-replicable-sql-tables~1
* dsn~hexagonal-layers~1
* dsn~jmolecules-building-blocks~1

## Planning Audit

Overall: PENDING

Sources read: none yet; the first workflow step of this issue completes the audit.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PENDING | | |
| trace-targets-exist | REQUIRED | PENDING | | |
| dependencies-done | REQUIRED | PENDING | | |
| open-questions-resolved | REQUIRED | PENDING | | |
| scope-stays-in-bounds | FLAG | PENDING | | |
| failure-paths-tested | FLAG | PENDING | | |
| scales-without-architecture-change | FLAG | PENDING | | |
| events-stay-the-source-of-truth | FLAG | PENDING | | |
| built-as-the-gateways-own-client | FLAG | PENDING | | |
