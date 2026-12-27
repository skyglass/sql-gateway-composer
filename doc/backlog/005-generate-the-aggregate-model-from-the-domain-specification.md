# Generate the Aggregate Model from the Domain Specification

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Generate the annotated aggregate model from the domain specification of a bounded context, so the specification is the one source of the model's shape and the developer writes only the business logic.

## Design (proposed, to be confirmed with the maintainer)

* The composer reads the context's `model.md` Commands table (command, actor, aggregate, fields, events, failures; ADR-44) and the types of its `glossary.md`, given by the processor option `sgc.specification`.
* It generates the command records (`@TargetAggregateId`), the event records (`@DomainEvent`), and `<Aggregate>Base` with the identity, abstract command handlers, and event-sourcing handlers that set the fields; the developer's `<Aggregate> extends <Aggregate>Base` is never written (ADR-82).
* A command without events or aggregate fails the build with an error code.

## Dependencies

* `describe-aggregates-with-annotations-and-compile-a-domain-schema`

## Demo Slice (Rewind Bank)

`AccountBase`, `TransferBase`, and the command and event records are generated from `model.md`.

## Acceptance Criteria

* The scenarios of `aggregate-model-generator` pass.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Define the Commands table format of `model.md` in the `sync-domain-model` skill.
- [ ] Write the generator and its tests.
- [ ] Add `EventStormingArchitectureTest` (every command and event of `model.md` is on the context's timeline, and every
      command has an actor), and promote ADR-122 to `draft`.
- [ ] Promote ADR-82 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~generate-the-aggregate-model-from-the-specification~1
* dsn~aggregate-model-from-specification~1
* dsn~models-derived-by-event-storming~1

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
