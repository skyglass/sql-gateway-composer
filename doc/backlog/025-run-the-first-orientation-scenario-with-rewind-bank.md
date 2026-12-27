# Run the First Orientation Scenario with Rewind Bank

**Milestone:** OS-1

## Goal

Run the whole OS-1 story of Rewind Bank, grown slice by slice since `prove-rewind-banks-rules-with-given-when-then-scenarios`, as one end-to-end scenario through the gateway on a reference and a subscriber PostgreSQL database, with replication, travel back in time, replay, a detected direct write, a correction that replays every later event, and evolution.

## Design (proposed, to be confirmed with the maintainer)

* `sgc-demo`: the slices already built from `doc/demo/rewind-bank/`; this issue adds `bank-app` with its `CommandGateway`, repositories, raw-SQL queries, and the `account-summary` processor, `payments-feed` sending messages, and `statement-worker` on channel `ledger`.
* A Docker Compose file with Keycloak importing `config/keycloak/realm-sgc.json` (the same rules as the tests), Vault
  with the AppRole and the secrets of the gateway and the demo's applications, Traefik in front of the gateway (HTTP/2 as `h2c` and the wire protocol as TCP, ADR-133), the gateway, `bank-app` with `replicas: 3`, CloudBeaver with the product's JDBC driver, `pg-config`, `pg-reference`, and `pg-replica`, and the user guide's DBA setup SQL.
* `EndToEndScenariosIT#theFirstEventReachesEveryDatabase` runs the nine steps of OS-1 (`maintain-end-to-end-scenarios`), and the user guide gets a ten-minute path per persona, ending with the correction of Anna's deposit.
* `ActorProcessUseCaseArchitectureTest` (ADR-10) and `EndToEndScenarioArchitectureTest` (ADR-31) check the actors, processes, use cases, and the end-to-end scenario.

## Dependencies

* `use-dbeaver-and-cloudbeaver-with-sgc-jdbc`
* `measure-the-gateways-throughput-against-direct-connections`
* `park-events-that-a-correction-cannot-replay`
* `schedule-durable-deadlines`
* `coordinate-client-actors-through-the-gateway`
* `keep-every-bounded-context-ready-to-run-as-its-own-service`
* `publish-the-event-api-of-each-context`
* `describe-every-context-as-a-data-product-in-a-catalog`
* `authorize-clients-with-keycloak-roles-and-postgresql-grants`
* `secure-the-administration-api-with-keycloak-roles`
* `write-synchronously-and-asynchronously-with-three-clients`
* `run-long-reads-asynchronously-and-fetch-their-results-later`
* `read-every-secret-through-secret-references-from-vault`

## Demo Slice (Rewind Bank)

E2E-1: the whole story on Docker Compose, with step 14: the analyst finds the data products in `sgc_catalog` and reads
`reporting_published.daily_balances`, built by the `reporting` context only from published ports.

## Acceptance Criteria

* The demo's closing queries show their results in CloudBeaver through `sgc-jdbc`, proven by the reusable
  CloudBeaver check of `use-dbeaver-and-cloudbeaver-with-sgc-jdbc` (C4, maintainer, 2026-12-11).
* Before the demo, the maintainer uses CloudBeaver's web interface by hand, started by the Compose file, with the user
  guide's template: logs in with a password and with a pasted token, browses Rewind Bank's accounts in the navigator,
  runs a query, edits a row in the grid, and sees a wrong password's refusal with what to check; the result is recorded
  in this changeset (maintainer, 2026-12-11: the automated check drives CloudBeaver's API, not its screens).
* E2E-1 passes on the Compose environment.
* Every OS-1 requirement is `draft` with green scenarios.
* `bank-app`'s model is generated from `doc/demo/rewind-bank/` by `regenerate-the-domain-model`: annotated aggregates,
  commands, and versioned events with their channels, the domain schema in its jar, and its tables, with no hand-written
  shape (maintainer, 2026-12-08).
* The demo slice works at its test level, and its scenarios are no longer `@pending`.

## Tasks

- [ ] Route the gateway through Traefik in the Compose file; prove with `TraefikTopologyIT` (`Slow`) that HTTP/2
      arrives at the instance as `h2c` on one upstream connection and that a draining instance gets no new connection
      on either entry point; promote ADR-133 to `draft`.
- [ ] Specify and write Rewind Bank, the Compose file, and the end-to-end test; generate `bank-app`'s annotated model,
      schema, and tables from the demo's domain model (`regenerate-the-domain-model`), replacing the hand-annotated
      `Account` of GH-19.
- [ ] Write the user guide's ten-minute paths.
- [ ] Before the demo, use CloudBeaver's web interface by hand with the template (a password, a pasted token, the
  navigator, a query, a grid edit, a wrong password), and record the result.
- [ ] Add `ActorProcessUseCaseArchitectureTest` and `EndToEndScenarioArchitectureTest`; promote ADR-10 and ADR-31 to `draft`.
- [ ] Add `ProcessGraphArchitectureTest` (every process diagram is a sound flow: one start, reachable ends, no dead
      step) and `ProcessStepArchitectureTest` (every step is of a known kind and sits in its lane) (ADR-33) (from
      `adopt-the-spring-platform-and-the-general-architecture-tests`).
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* dsn~http2-through-traefik~1
* bp~build-and-run-an-event-sourced-application~1
* dsn~actors-processes-use-cases-are-trace-items~1
* dsn~end-to-end-persona-stories~1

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
