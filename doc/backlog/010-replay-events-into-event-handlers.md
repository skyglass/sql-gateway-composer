# Replay Events into Event Handlers

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Let the event processors of a client application handle events in global order from a kept position, and reset and replay them, from the start or up to a time.

## Design (proposed, to be confirmed with the maintainer)

* `sgc-client` gets `EventProcessor`: it reads the event tables by global position, calls the `@EventHandler` methods, and stores its position as an event-sourced aggregate of the application (a generated table).
* `reset()` calls the `@ResetHandler` methods and replays from position 0; `replay(upTo)` stops at a time (ADR-81).
* `sgc-client` gets the `CommandGateway`: it loads the target aggregate, runs its command handler, and saves it with
  its repository (ADR-81; moved from `save-and-load-an-aggregate-with-a-generated-repository`, maintainer, 2026-12-09).
* Work is split into segments by stream hash, claimed with an expiring claim in the database, so several application instances process in parallel (ADR-87).
* One position sequence per schema orders all its event tables, and the processor reads them merged in that order (ADR-104, E4); its position moves up to the visibility horizon also when no event matched its handlers (ADR-87, E5).

## Dependencies

* `keep-events-as-the-only-source-of-truth`
* `save-and-load-an-aggregate-with-a-generated-repository`

## Demo Slice (Rewind Bank)

`account-summary` resets and replays, split into segments.

## Acceptance Criteria

* The scenarios of `event-processor-replayer` pass.
* A command sent through the `CommandGateway` loads its aggregate, runs its handler, and saves its events once, also
  when it is sent twice with the same idempotency key.
* A processor that handles Account and Transfer events sees them in one order, the same on every replay (E4).
* A processor whose handlers match a rare event restarts from its position, without rescanning the events it skipped (E5).
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the processor, the `CommandGateway`, and their tests.
- [ ] Promote ADR-81, ADR-87, and ADR-104 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~replay-events-into-event-handlers~1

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
