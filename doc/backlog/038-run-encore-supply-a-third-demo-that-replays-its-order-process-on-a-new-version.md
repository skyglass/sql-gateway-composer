# Run Encore Supply, a Third Demo That Replays Its Order Process on a New Version

**Milestone:** OS-2 (moved from OS-1: OS-1 is proven by Rewind Bank alone; maintainer, 2026-12-27: "confirm your suggestions")

## Goal

Show, on a running shop, what a time-series event store makes possible: Encore Supply's order process changes while
orders are in it, and every running order is moved back in time to its nearest checkpoint and replayed from there in
the new version, so each one ends with a clean history, as if the new version had always run (maintainer, 2026-12-09).
Every step of this demo stays inside the shop's own event history: no payment provider, no e-mail, no carrier, nothing
outside that a rewind could not take back.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **The time-series event store at work:** each aggregate's events are rows of its append-only, time-series event table,
  the only source of truth; its state, at any time, is the replay of its events up to that time; a **state checkpoint**
  (ADR-110) records an aggregate's state at an event position, so a replay starts from the nearest checkpoint instead of
  the first event. The demo shows all three: the event history, the checkpoints, and replays from them.
* **The story** (`doc/demo/encore-supply/`, built as `doc/demo/rewind-bank/` was, with an event-storming timeline,
  ADR-122), on one screen per step for the operator Ada and the customer Chris:
  1. Chris places orders; `OrderProcess` v1 runs, every step an event of the shop's own aggregates: reserve stock in the
     central warehouse, issue the paper invoice, pack, ship, complete. Checkpoints are written as the orders go (every
     few events, and one when an order is placed). Six orders stand at different steps: just placed, stock reserved,
     invoiced, packed, shipped, completed.
  2. The shop changes its process. v2: **adds** a fraud check of orders above 500.00, a rule of `ordering`; **changes**
     the reservation to the nearest store with stock; **deletes** the separate paper invoice, which v2 issues with the
     shipment.
  3. One release ships v2 inactive beside v1. The preview shows, per running order, its event history, the checkpoint it
     will move back to, and the steps v2 will replay.
  4. Ada activates v2 (`DefinitionActivated`). Each running order moves back in time and is replayed:
     * **back to the nearest checkpoint** before v1's first step of that order: the order's state is loaded from it, as
       it was when the order was placed;
     * **the rewind is a bitemporal correction, nothing is removed:** `ProcessRewound` is appended with the activation's
       transaction time, naming the checkpoint's position; from then on the v1 steps after that position are no longer
       current, as a corrected event is not (ADR-74, ADR-174): the history tables close their system-time period, and
       the events stay in the log, unchanged;
     * **replayed from the checkpoint in v2, appended after the rewind:** the order's input events (Chris's order, the
       warehouse's packing and shipping confirmations) are appended again in their original order, with their original
       valid time and a link to the original event, and v2's steps run on them and append their events: the
       reservation in the nearest store, the fraud check, the invoice with the shipment;
     * the result: as of now, the order's history reads exactly as v2 would have written it, with no superseded or
       skipped step; as of 10:05 in transaction time, it still reads as v1 had it; new checkpoints are written.
  5. Input events that arrive during the replay wait in the order's mailbox and are applied after it, in v2.
  6. The order view counts the orders still in v1 until none is left; v1 then starts no order. No expanding and
     contracting releases are needed for a process change.
  7. Time travel on the time series, with two times: by recorded time, "what did the shop show for order `o-4` at 10:05,
     before the upgrade?" (`replay(id, asRecordedAt)`, SQL `FOR SYSTEM_TIME AS OF`); by business time, "what is
     `o-4`'s history under v2?" (`replay(id, upTo)`); both start from the nearest checkpoint and are one SQL query on
     the history tables too; the audit shows who activated v2 and which checkpoint each order moved back to.
* **Where the data lives:** in OS-1 the whole event history, both versions' events included, in PostgreSQL's
  time-partitioned event tables, with the checkpoints and the current and historical state beside them; the cold tier
  in Apache Iceberg comes after OS-1 (`keep-each-aggregates-event-history-in-s3-compatible-object-storage`, ADR-179)
  and changes nothing the demo shows but where old partitions are kept.
* **Contexts and aggregates:** `ordering` (`Order`, and `OrderProcess`, the process manager), `invoicing` (`Invoice`),
  `inventory` (`StockItem`, with reservations per store), and `shipping` (`Shipment`, recorded by the shop; no carrier).
* **Model elements** (`derive-the-domain-model-from-acceptance-criteria`, listed, not written):
  * commands `PlaceOrder`, `ReserveStock`, `IssueInvoice`, `PackOrder`, `ShipOrder`, v2 `CheckFraud` and
    `ReserveStockNearby`;
  * events with versions and channels: `OrderPlaced`, `StockReserved`, `InvoiceIssued`, `OrderPacked`, `OrderShipped`,
    `FraudChecked`, `OrderCompleted`, on the channels `orders`, `invoices`, `stock`, `shipments`;
  * the process events of ADR-170: `ProcessStarted`, `StepStarted`/`StepCompleted`, `BranchChosen`,
    `DefinitionActivated`, `ProcessRewound` (to a checkpoint), `ProcessReplayed`, `ProcessEnded`;
  * the state checkpoints of `Order` and `OrderProcess` (ADR-110), one at each placed order and every few events;
  * the upgrade rewinds and replays a deployed process in one release (`upgrade-a-deployed-domain-model`).
* **Clients:** `encore-app` (the contexts, generated repositories, the process manager), built and upgraded through
  `regenerate-the-domain-model`; the Compose file of Rewind Bank.
* **Security:** touches `accountability_compliance_and_auditability.md` (every activation, preview, rewind, and replay
  is audited with who decided) and `data_at_rest_pii_and_local_persistence.md` (customer names and addresses in orders
  and invoices, also in checkpoints); no new threat.

## Dependencies

* `use-dbeaver-and-cloudbeaver-with-sgc-jdbc`
* `evolve-business-processes-without-breaking-running-instances`
* `coordinate-aggregates-with-process-managers-that-are-safe-to-replay`
* `run-the-first-orientation-scenario-with-rewind-bank`

## Demo Slice (Encore Supply)

E2E: `docker compose up`; steps 1 to 7 of the story: six orders at six positions move back to their nearest checkpoint
and are replayed in v2 while input events keep arriving; the preview, each order's event history before and after, the
checkpoints used and written, the count of orders left in v1 falling to zero, and the travel back in time are shown.

## Acceptance Criteria

* The demo's closing queries show their results in CloudBeaver through `sgc-jdbc`, proven by the reusable
  CloudBeaver check of `use-dbeaver-and-cloudbeaver-with-sgc-jdbc` (C4, maintainer, 2026-12-11).
* (`Slow`) The end-to-end scenario of Encore Supply passes on Compose, and its steps are in
  `doc/end_to_end_testing_scenarios.md`.
* Each of the six orders moves back to the checkpoint its preview showed, by an appended `ProcessRewound`, and as of now
  its history is the one v2 would have written for its input events: no v1 step counted in its state, no
  superseded or skipped step, each v2 step once, also when an input event or the activation is delivered twice.
* Every order's state equals the fold of its whole stream as of now and the fold of its current events from the
  rewind's checkpoint, from the nearest checkpoint and from the first event alike (ADR-95, ADR-110); `replay(id, asRecordedAt)`
  before the activation shows the v1 state.
* No entry of the log is changed or removed: the v1 events stay in the log, no longer current as of the rewind's
  transaction time, and the audit names them.
* After the activation no order remains in v1, and v1 starts none.
* The demo's model, its annotated Java, its domain schema, and its tables are generated by `regenerate-the-domain-model`.
* The user guide has a ten-minute path for Encore Supply.

## Tasks

- [ ] Write `doc/demo/encore-supply/` (story, event-storming timeline, context map, model, glossary, scenarios, and the
      process diagrams of v1 and v2).
- [ ] Generate `encore-app`'s model and write its rules.
- [ ] Write the release with both versions, the Compose file, and the end-to-end test.
- [ ] Write the user guide's ten-minute path.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* dsn~process-definitions-evolve-by-replayed-upgrades~1
* dsn~configurable-derived-snapshots~1
* the requirement of the demo's order process, written at the start of this issue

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
