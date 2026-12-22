# Check the Provided Grants at Readiness and Report Health

**Milestone:** OS-1

## Goal

Report an instance ready only when the DBA's roles and grants exist and its databases answer, and never repair them.

## Design (proposed, to be confirmed with the maintainer)

* `GrantInspector` in the SPI; the PostgreSQL plugin reads `pg_roles` and `has_*_privilege`.
* Spring Boot health groups: liveness, and readiness with the configuration database, the reference, and the grant check (ADR-60).

## Dependencies

* `pass-postgresql-statements-through-with-the-clients-own-login`

## Demo Slice (Rewind Bank)

Readiness reports the grants of `bank_app` and `payments_feed`.

## Acceptance Criteria

* The databases of every exclusive replicable virtual schema are inspected by a leader job at a configured interval,
  which records each database's state in `sgc_gateway_schema_database`; readiness reads the stored states and runs no
  catalog query of its own (ADR-52, maintainer, 2026-12-22, plan review of the GH-104 merge).
* The scenarios of `grant-readiness-checker` and `health-reporter` pass.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the inspector and the health indicators.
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
