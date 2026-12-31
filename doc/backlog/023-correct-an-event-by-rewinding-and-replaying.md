# Correct an Event by Rewinding and Replaying

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Correct a wrong event without changing history, by rewinding to it and replaying every later event with the correction.

## Design (proposed, to be confirmed with the maintainer)

* A generated `EventCorrected(stream, version, payload)` event per aggregate; `correct(id, version, payload)` appends it and rebuilds the state from the corrected version with `replay` (`keep-events-as-the-only-source-of-truth`), in one transaction (ADR-74).
* The correction replicates like any transaction (`replicate-a-replicable-schema-to-a-subscriber-database`).
* **Sealed periods (H7):** a history is committed, then replicated, then sealed (a period end, such as a month-end
  close); a correction before the seal rewinds, and a correction of a sealed period is a new compensating event in the
  open period (amend ADR-74).

## Dependencies

* `keep-events-as-the-only-source-of-truth`
* `verify-every-replicated-transaction-by-a-chained-checksum`
* `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`

## Demo Slice (Rewind Bank)

`correct-a-wrong-deposit` passes at every level: 1045 instead of 55.

## Acceptance Criteria

* The scenarios of `event-corrector` pass, also on the subscriber.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the correction and its tests.
- [ ] Promote ADR-74 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~correct-an-event-by-rewinding-and-replaying~1
* dsn~correction-by-rewind-and-replay~1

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
