# Check the Provided Grants at Readiness and Report Health

**Milestone:** OS-1

## Goal

Report an instance ready only when the DBA's roles and grants exist and its databases answer, and never repair them.

## Design (proposed, to be confirmed with the maintainer)

* `GrantInspector` in the SPI; the PostgreSQL plugin reads `pg_roles` and `has_*_privilege`.
* Spring Boot health groups: liveness, and readiness with the configuration database, the reference, and the grant check (ADR-60).
* **Only eligible databases replicate a replicable virtual schema (maintainer, 2026-12-24):** a database is eligible
  for a schema when the schema exists there and the database has every permission its role needs: on the reference,
  the apply login may create in and write the schema's tables; on a subscriber, the same, and its structure is the
  reference's. This holds for every replicable virtual schema, exclusive or not, and for the sharded ones of
  `shard-a-replicable-virtual-schema-across-databases`.
  * *Reference:* a declaration whose reference lacks the schema or a permission is refused, with an error code and a
    mitigation that names the missing schema or grant; nothing is registered.
  * *Subscribers:* an ineligible subscriber does not subscribe. The declaration registers the eligible ones, records
    each ineligible one with its state and reason in `sgc_gateway_schema_database`, and answers with a warning that
    names each one. This replaces the refusal of the whole declaration for a subscriber that cannot be validated
    (`create-an-exclusive-replicable-virtual-schema`, G2).
  * *No eligible subscriber:* when the declaration names subscribers and none is eligible, replication does not start:
    the declaration is refused with an error code that names each subscriber and its reason, and nothing is
    registered.
  * *Monitoring:* a scheduled leader job, `SubscriberEligibilityMonitorJob` in the context's `internal/adapter/scheduler`
    package like `BufferedApplyJob` (Spring's `@Scheduled`, run only on the instance group's leader, ADR-52), checks every
    database of every replicable virtual schema each `sgc.gateway.replication.eligibility-interval` (default
    `1m`). It records the state of each database in `sgc_gateway_schema_database`, through the configuration schema's
    transaction log (ADR-77), so every instance sees it and readiness reads it without a catalog query of its own.
  * *Changes of state:* a subscriber that becomes ineligible stops its apply of the schema at its applied position,
    with a warning that names the reason, and the schema replicates on to the others. One that becomes eligible
    subscribes and catches up from its applied position through the log, as a copy that was down does; once the log
    is compacted, `replay-the-transaction-log-onto-a-new-database` brings it up to date. Every change of state is
    an event of the schema's lifecycle, in the audit, and replayable.
  * *Signals:* `SHOW GATEWAY SCHEMAS` shows each database's eligibility and reason; a gauge
    `sgc.replication.subscribers.ineligible` per schema; readiness names a schema whose reference became ineligible.

## Dependencies

* `pass-postgresql-statements-through-with-the-clients-own-login`

## Demo Slice (Rewind Bank)

Readiness reports the grants of `bank_app` and `payments_feed`.

## Acceptance Criteria

* The databases of every exclusive replicable virtual schema are inspected by a leader job at a configured interval,
  which records each database's state in `sgc_gateway_schema_database`; readiness reads the stored states and runs no
  catalog query of its own (ADR-52, maintainer, 2026-12-22, plan review of the GH-104 merge).
* The scenarios of `grant-readiness-checker` and `health-reporter` pass.
* A replicable virtual schema replicates only to eligible databases: a declaration on a reference that lacks the schema
  or a permission is refused; an ineligible subscriber does not subscribe, and the declaration names it in a warning;
  a declaration none of whose named subscribers is eligible is refused, and replication does not start. Each case has
  a scenario with its error code and mitigation.
* The eligibility monitor job runs on the leader only, at `sgc.gateway.replication.eligibility-interval`, and records
  each database's eligibility; a subscriber that loses a grant or the schema stops its apply and the others go on, and
  once its grant is back it subscribes again and catches up once, without a duplicate. Two instances run the check once
  per interval (ADR-52), tested with two instances.
* Readiness also checks, on every subscriber of an exclusive replicable virtual schema, that the roles of the clients
  that read it exist with their grants, and names a missing one in a warning with its mitigation, so a read routed
  there is not refused (gap review of GH-117, maintainer, 2026-12-27: "confirm all").
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the inspector and the health indicators.
- [ ] Check the eligibility of each database of a replicable virtual schema at its declaration, and write the
      eligibility monitor job, its setting, its gauge, and the scenarios of each case.
- [ ] Promote ADR-59 and ADR-60 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~check-the-provided-grants-at-readiness~1
* req~report-health-and-readiness~1
* dsn~readiness-checks-grants~1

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
