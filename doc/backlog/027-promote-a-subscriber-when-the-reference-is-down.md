# Promote a Subscriber When the Reference Is Down

**Milestone:** OS-2

## Goal

Promote the most advanced subscriber when the reference has been unreachable longer than the configured time, and let the old reference rejoin as a subscriber.

## Design (proposed, to be confirmed with the maintainer)

* `promotion-time` is a setting (`keep-the-gateways-configuration-as-events-in-a-configuration-database`); a `PromotionProcess` actor (ADR-121) promotes and records `ReferenceChanged` (ADR-65); intake routes new sessions to the new reference.

## Dependencies

* `run-several-gateway-instances-with-one-replication-leader`

## Acceptance Criteria

* The scenarios of `subscriber-promoter` pass; E2E-2 passes.
* While a subscriber is promoted, the gateway holds a client's statement up to a configured bound and answers it once
  the new reference answers; past the bound it refuses it with a retryable error code and its mitigation
  (`publish-a-retry-class-for-every-error-code`). A scenario writes during the promotion, and its answer either succeeds
  or names the retry (article review, maintainer, 2026-12-24: "confirm").

## Tasks

- [ ] Write the promotion and the rejoin.
- [ ] Hold the statements that arrive during a promotion up to their bound, with the setting in the user guide.
- [ ] Promote ADR-65 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~promote-a-subscriber-when-the-reference-is-down~1
* bp~survive-an-outage-of-the-reference-database~1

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
