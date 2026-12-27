# Deliver Events to Their Channels

**Milestone:** OS-2 (moved from OS-1: superseded by Semantic Graph Composer, which builds the domain-driven design elements and their persistence; the gateway keeps only what the client library asks of it, after the consultation of 2026-12-27; maintainer, 2026-12-27: "confirm all")

## Goal

Deliver each event to the channels its annotation names, in stream order, at least once, from the transactional outbox.

## Design (proposed, to be confirmed with the maintainer)

* The generated save writes outbox rows (`save-and-load-an-aggregate-with-a-generated-repository`); `ChannelNotifier` in the SPI, `NOTIFY sgc_<channel>` for PostgreSQL in the same transaction (ADR-78).
* `sgc-client` gets `ChannelConsumer`: `LISTEN` as a wake-up, read rows after the confirmed position, confirm by position (a consumer-position table, generated).
* A channel consumer is a consumer group: it retries, dead-letters, applies once, and is reconciled like any other (ADR-115 to ADR-118).

## Dependencies

* `save-and-load-an-aggregate-with-a-generated-repository`
* `pass-postgresql-statements-through-with-the-clients-own-login`
* `account-for-every-event-of-every-consumer-group`

## Demo Slice (Rewind Bank)

`statement-worker` receives `ledger` in order.

## Acceptance Criteria

* The scenarios of `channel-event-publisher` pass.
* A rolled-back save sends nothing to a channel, also after the outbox relay runs (ADR-43, ADR-78).
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [ ] Write the notifier, the consumer, and the tests.
- [ ] Promote ADR-78 to `draft`.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~deliver-events-to-their-channels~1
* dsn~channels-read-the-event-log-by-position~1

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
