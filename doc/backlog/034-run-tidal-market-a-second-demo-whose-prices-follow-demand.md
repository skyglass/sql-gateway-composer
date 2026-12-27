# Run Tidal Market, a Second Demo Whose Prices Follow Demand

**Milestone:** OS-2 (moved from OS-1: OS-1 is proven by Rewind Bank alone; maintainer, 2026-12-27: "confirm your suggestions")

## Goal

Show that the annotations, the gateway, and its SQL carry an event-driven application of a different kind than Rewind
Bank: a small shop whose prices follow demand, inventory, competitors, and flash sales, built only from the gateway,
PostgreSQL, and object storage (SeaweedFS locally), with no message broker, no change-data capture, and no stream
processor. Every price can be explained, traced back in time, and recomputed after a correction.

Source (maintainer, 2026-12-08): a dynamic-pricing workshop application built from a broker, change-data capture, a
stream processor, a machine-learning model, and a web UI, reduced to what shows the product. Its banking services are
left out, because Rewind Bank already shows transfers and their compensation.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **The story** (`doc/demo/tidal-market/`, built as `doc/demo/rewind-bank/` was, with an event-storming timeline,
  ADR-122):
  1. Dana sets a price rule for `p-1` (base 10.00, min 8.00, max 15.00) and records a competitor price of 11.00.
  2. `shop-feed` sends product views, orders, and inventory changes as event-sourcing messages with idempotency keys
     (ADR-117); a resent message is stored once.
  3. Demand rises: the `pricing` group recommends 12.40, with every input in the event (`PriceRecommended`).
  4. Ten orders in one minute start a flash sale (`FlashSaleStarted`, +20%), which a deadline ends after 15 minutes
     (`FlashSaleEnded`, ADR-112).
  5. Inventory falls below 10: the price rises; a change of more than 50% raises `PriceChangeAlerted`, which notifies
     Dana once and never on replay (ADR-102).
  6. Back in time: "why did `p-1` cost 12.40 at 10:05?" is one SQL query on the history table, or `replay(id, upTo)`.
  7. A correction: the competitor price was 21.00, not 11.00; it is corrected, and every later recommendation is
     replayed (ADR-162: each recomputation is a step with a derived key, so nothing takes effect twice).
  8. Ben reads demand per product over the last 5 and 60 minutes, and the price history, through the JDBC driver in
     CloudBeaver, from the subscriber.
* **Simpler than its source, richer than Rewind Bank:** three bounded contexts, `catalog` (products, price rules,
  competitor prices), `sales` (views, orders, inventory), and `pricing` (recommendations, flash sales, alerts), each with
  its own schema (ADR-126); four consumer groups; a deadline per flash sale; a correction that cascades through derived
  prices.
* **Demand is SQL, not a stream processor:** sliding windows are queries over the typed event views of `sales` (`count(*)`
  of `ProductViewed` in the last 5 and 60 minutes, `OrderPlaced` in the last minute), run by the `pricing` group when
  an event or its per-product minute deadline arrives; the windows are reproducible as of any time. The events are in
  PostgreSQL: the reference and the subscriber apply every entry of the schema's transaction log (ADR-154), and
  checkpoints only speed up as-of reads (ADR-110).
* **Retention and demand buckets (maintainer, 2026-12-08):** the hot window keeps at least the longest window (60
  minutes) in the log's batch objects before older history is compacted into Iceberg (ADR-179); a consumer group keeps `demand_by_minute` (product, minute, views,
  orders), so a window is a sum of 5 or 60 rows; a replay rebuilds it, so it stays reproducible as of any time.
* **The price formula instead of a model:** base price × demand factor × inventory factor, blended 70/30 with the
  competitor price, times the flash-sale multiplier, clamped to the rule's min and max; a domain service with one
  scenario per rule (ADR-41).
* **Storage:** `market` is an exclusive replicable virtual schema based on a PostgreSQL schema (ADR-154), with its
  transaction log in SeaweedFS (ADR-155, ADR-156), so the second demo shows the other `BASED ON` path than Rewind Bank;
  the subscriber serves the reads (`route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`).
* **Clients:** `market-app` (generated repositories, REST for rules and competitor prices, `replicas: 2`) and
  `shop-feed` (messages); logins through Keycloak's realm `sgc`; the demo's Compose file adds only SeaweedFS to the one
  of Rewind Bank.
* **Not in OS-1** (OS-2 slices): the stream processor (`analyze-tidal-markets-events-with-flink`), the trained model and
  the live price board (`recommend-tidal-market-prices-with-a-model-in-object-storage`).

## Dependencies

* `use-dbeaver-and-cloudbeaver-with-sgc-jdbc`
* `run-the-first-orientation-scenario-with-rewind-bank`
* `create-an-exclusive-replicable-virtual-schema-based-on-a-postgresql-schema`
* `route-reads-and-run-the-exclusive-replicable-virtual-schema-demo`

## Demo Slice (Tidal Market)

E2E: `docker compose up`; steps 1 to 8 of the story; SeaweedFS holds the `market` schema's transaction log, and no
broker, change-data capture, or stream processor runs.

## Acceptance Criteria

* The demo's closing queries show their results in CloudBeaver through `sgc-jdbc`, proven by the reusable
  CloudBeaver check of `use-dbeaver-and-cloudbeaver-with-sgc-jdbc` (C4, maintainer, 2026-12-11).
* (`Slow`) The end-to-end scenario of Tidal Market passes on Compose, and its steps are in
  `doc/end_to_end_testing_scenarios.md`.
* The price formula, the flash sale, and the alert are `dom~` items with their scenarios, proven on domain objects.
* A recommendation as of any time equals the recomputation from the events up to that time, before and after the
  correction (property test, ADR-99).
* Every handler of the four groups passes the idempotency review of `apply-every-event-once-per-handler` and the
  failure tests of ADR-162.
* The windows read from `demand_by_minute` equal the counts over the typed event views, also after a rebuild by replay.
* The user guide has a ten-minute path for Tidal Market.
* `market-app`'s and `shop-feed`'s models are generated from `doc/demo/tidal-market/` by `regenerate-the-domain-model`:
  annotated aggregates, commands, and versioned events with their channels, the domain schema in their jars, and their
  tables (maintainer, 2026-12-08).

## Tasks

- [ ] Write `doc/demo/tidal-market/` (story, event-storming timeline, context map, model, glossary, scenarios).
- [ ] Write `market-app`, `shop-feed`, the price formula, the flash sale with its deadline, and the alert, with their
      annotated models generated from the demo's domain model (`regenerate-the-domain-model`).
- [ ] Write the Compose file with SeaweedFS and the end-to-end test.
- [ ] Write the user guide's ten-minute path.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* req~recommend-prices-that-follow-demand~1 (new, with the demo's requirements)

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
