# Publish Domain Schemas and Translate Event-Sourcing Messages

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Let clients that do not use the generated repositories send event-sourcing messages, which the gateway validates against a published domain schema and translates into the same SQL.

## Design (proposed, to be confirmed with the maintainer)

* `PublishedDomainSchema` is an event-sourced aggregate of the gateway; publishing checks compatibility as the build does (ADR-73).
* A message arrives as a JSON statement text through the protocol (a statement that starts with `{` and names `aggregate`) or through `POST /v1/aggregates/{aggregate}/{id}:append`; the gateway runs the dialect's statements of the generated repository in one transaction on the reference (ADR-72).
* The gateway runs the same generated statement set that a Java client's repository runs, so both paths write the same
  SQL (ADR-172).
* A message names its expected version in the same four modes as a repository's save: an exact version, `NO_STREAM`,
  `STREAM_EXISTS`, or `ANY` (ADR-69, E2), and a message to an ended stream is refused (ADR-198, E3).
* Every other statement still passes through unparsed.

## Dependencies

* `audit-administrator-actions-through-the-admin-rest-api`
* `evolve-the-domain-model-without-breaking-older-clients`
* `record-the-source-of-every-event`

## Demo Slice (Rewind Bank)

`@component`: `accept-payments-from-a-feed` passes for `payments-feed`.

## Acceptance Criteria

* The scenarios of `message-translator` and `domain-schema-publisher` pass.
* The demo slice works at its test level, and its scenarios are no longer `@pending`.

## Tasks

- [ ] Write the publication, the translation, and the tests.
- [ ] Write Rewind Bank's `PaymentsFeedTranslator` in `adapter/in/payments-feed` of `accounts` (ADR-124): feed rows
      become `Deposit` commands keyed by the feed's message ID; add the ArchUnit rule that no domain package depends on
      a foreign format or another context's domain, and promote ADR-124 to `draft`.
- [ ] Add `ChannelAdapterArchitectureTest`: every client channel is a thin inbound adapter that calls use cases and
      holds no domain logic (ADR-21) (from `adopt-the-spring-platform-and-the-general-architecture-tests`).
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~translate-event-sourcing-messages-into-sql~1
* req~record-the-source-of-every-event~1
* dsn~anti-corruption-layer-at-foreign-boundaries~1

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
