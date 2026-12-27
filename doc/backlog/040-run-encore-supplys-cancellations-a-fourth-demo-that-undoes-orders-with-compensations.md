# Run Encore Supply's Cancellations, a Fourth Demo That Undoes Orders with Compensations

**Milestone:** OS-2 (moved from OS-1: OS-1 is proven by Rewind Bank alone; maintainer, 2026-12-27: "confirm your suggestions")

## Goal

Show the business process's failure handling, what other tools call saga transactions, in the terms of our business
process domain, on the same order-processing domain as Encore Supply: a fulfilment process with several compensatable
steps meets a cancelling error, cancels the order, and undoes every completed compensatable step with its compensation,
in reverse order, once, as events that a replay never sends again and a travel back in time shows (ADR-175, maintainer,
2026-12-09). Rewind Bank keeps its simple undo of a failed transfer as a rule of `Transfer`; this demo is where failure
handling belongs to the business process.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **Terms** (the composition glossary): business process, not saga; compensatable step, not compensatable transaction;
  compensation, not compensating transaction; pivot step, retryable step, cancelling error, process cancellation.
* **The same domain as Encore Supply** (`doc/demo/encore-supply/`, maintainer, 2026-12-09): the contexts `ordering`,
  `inventory`, `payments`, `invoicing`, and `shipping` with their aggregates, plus `loyalty` (`PointsAccount`) and
  `promotions` (`Coupon`), so that one order has six compensatable steps; the story lives in
  `doc/demo/encore-supply/cancellations/` and runs in `encore-app`.
* **The story**, for the customer Chris and the operator Ada:
  1. `FulfilmentProcess`, six compensatable steps, each with its compensation: reserve stock (release it), redeem the
     coupon (restore it), authorize the payment (void the authorization), issue the invoice (a credit note), book loyalty
     points (take them back), reserve a courier slot (free it); then check fraud, capture the payment (the pivot step),
     ship (retryable), end.
  2. The happy path: an order runs to its end.
  3. Cancelling errors at different depths: the coupon turns out expired after one step (one compensation); the payment is
     declined after two (two compensations); the fraud check rejects an order after all six, and the process records
     `ProcessCancelling(fraud rejected)`, frees the slot, takes back the points, issues the credit note, voids the
     authorization, restores the coupon, and releases the stock, in that order, and ends with `ProcessCancelled`; each
     order records `OrderCancelled`.
  4. A technical error is not a cancelling error: the carrier times out during shipping; the step is retried by its
     policy and succeeds.
  5. After the pivot there is no way back: the carrier refuses an address after the capture; the order is not cancelled,
     the step becomes a dead letter, and Ada decides (ship again to a corrected address).
  6. A compensation fails: the payment provider is down while the authorization is voided; the compensation is retried,
     then becomes a dead letter; the order shows `cancelling`, with the compensations before it done and the ones after
     it waiting, until Ada retries it, and the void takes effect once.
  7. Chris cancels an order before the capture; the same cancellation runs for the steps completed so far.
  8. A declined event delivered twice cancels once; a replay sends no compensation; back in time, the order is shown
     before, during, and after its cancellation, with one SQL query or `replay(id, upTo)`.
* **Model elements** (`derive-the-domain-model-from-acceptance-criteria`, listed, not written; Encore Supply's are
  reused):
  * commands `CancelOrder`, `ReleaseStock`, `RedeemCoupon`/`RestoreCoupon`, `AuthorizePayment`/`VoidAuthorization`,
    `IssueCreditNote`, `BookPoints`/`TakeBackPoints`, `ReserveCourierSlot`/`FreeCourierSlot`, `CapturePayment`;
  * events with their channels: `OrderCancelled`, `StockReleased`, `CouponRedeemed`, `CouponRestored`,
    `CouponRejected`, `PaymentAuthorized`, `PaymentDeclined`, `AuthorizationVoided`, `CreditNoteIssued`, `PointsBooked`,
    `PointsTakenBack`, `CourierSlotReserved`, `CourierSlotFreed`, `FraudRejected`, `ShipmentRefused`, on Encore
    Supply's channels and `loyalty`, `promotions`;
  * the process events of ADR-170 and ADR-175: `ProcessStarted`, `StepStarted`/`StepCompleted`, `ProcessCancelling`,
    `StepCompensated`, `ProcessCancelled`, `ProcessEnded`;
  * the process definition declares each step's kind, each compensatable step's compensation, the pivot, and the
    cancelling errors; the composer checks them at build time (ADR-175).
* **Where the data lives:** as in Encore Supply's third demo, the whole event history, the compensations included,
  in PostgreSQL's time-partitioned event tables in OS-1; a compensation is an appended event, never a removed one.
* **Clients:** `encore-app` with its model generated by `regenerate-the-domain-model`; the payment provider and carrier
  stand-ins of Encore Supply, which can also decline, void, time out, and refuse.
* **Security:** touches `accountability_compliance_and_auditability.md` (every cancellation, compensation, and decision
  on a dead letter is audited with who caused it) and `data_at_rest_pii_and_local_persistence.md` (customer names and
  addresses; no card data, only the payment provider's reference); no new threat.
* An operator aborts an order that can no longer be compensated with `AbortProcess(reason)`, recorded and audited,
  without compensations (ADR-175, T11).

## Dependencies

* `use-dbeaver-and-cloudbeaver-with-sgc-jdbc`
* `run-encore-supply-a-third-demo-that-replays-its-order-process-on-a-new-version`
* `retry-failed-events-and-route-them-to-dead-letter-channels`

## Demo Slice (Encore Supply)

E2E: `docker compose up`; steps 1 to 8 of the story: one order ends; three are cancelled after one, two, and six
compensatable steps, each undone in reverse order; one survives a carrier timeout; one meets a refusal after the pivot
and waits for Ada; one waits in `cancelling` for a failed compensation; one is cancelled by Chris.

## Acceptance Criteria

* The demo's closing queries show their results in CloudBeaver through `sgc-jdbc`, proven by the reusable
  CloudBeaver check of `use-dbeaver-and-cloudbeaver-with-sgc-jdbc` (C4, maintainer, 2026-12-11).
* (`Slow`) The end-to-end scenario of the cancellations passes on Compose, and its steps are in
  `doc/end_to_end_testing_scenarios.md`.
* A cancelling error before the pivot runs every completed compensatable step's compensation once, in reverse order, and
  ends the process cancelled; a technical error never cancels; after the pivot nothing is compensated.
* Every compensation takes effect once, also when an event, the cancellation, or a retry is delivered twice, and a
  failed compensation becomes a dead letter that a retry completes once, after which the remaining compensations run.
* A replay sends no compensation, and a travel back in time shows each order before, during, and after its cancellation.
* The composer refuses a definition with a compensatable step without its compensation, two pivots, or a compensatable
  step after the pivot.
* The demo's model, its annotated Java, its domain schema, and its tables are generated by `regenerate-the-domain-model`.
* The user guide's Encore Supply path shows a cancellation.

## Tasks

- [ ] Write `doc/demo/encore-supply/cancellations/` (story, event-storming timeline, the new contexts' model and
      glossary, scenarios, and the process diagram with its cancellation path).
- [ ] Write the step kinds, the cancellation, and the build check of ADR-175, and promote ADR-175 to `draft`.
- [ ] Generate the model, write the rules and compensations, and extend the two stand-ins.
- [ ] Write the end-to-end test and the user guide's cancellation.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* dsn~process-failures-cancel-with-compensations~1
* the requirement of cancelling a business process with compensations, written at the start of this issue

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
