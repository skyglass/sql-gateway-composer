# Evolve the Domain Model Without Breaking Older Clients

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Refuse breaking domain-model changes at build time unless an upcast is declared, and load every older event version as the current one.

## Design (proposed, to be confirmed with the maintainer)

* The processor reads the previous published schema (`sgc.previousSchema` option or the last released artifact) and classifies each change: an added optional field with a default is compatible, a removed or retyped field needs an `@Upcast` (ADR-73).
* Generated repositories upcast older events when loading and older commands when saving; the stored event keeps its version.

## Dependencies

* `save-and-load-an-aggregate-with-a-generated-repository`

## Demo Slice (Rewind Bank)

`add-a-currency-without-breaking-older-clients` passes.

## Acceptance Criteria

* The scenarios of `domain-schema-evolution-checker` and `event-upcaster` pass.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write `SchemaCompatibility` and the upcasting in the generator.
- [ ] Promote ADR-73 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~evolve-the-domain-model-without-breaking-older-clients~1
* dsn~no-breaking-change-through-upcasts~1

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
