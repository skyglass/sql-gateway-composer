# Measure the Gateway's Throughput Against Direct Connections

**Milestone:** OS-1

## Goal

Measure throughput and latency of Rewind Bank's transactions and reads through the gateway against direct connections, per stage, and predict horizontal scaling.

## Design (proposed, to be confirmed with the maintainer)

* A `Benchmark`-tagged harness runs N parallel sessions of transfers and reads on 1, 2, and 4 `bank-app` nodes, direct and through the gateway with pooling and read routing; it reports throughput, latency percentiles, pool waits, and replication lag, and fits the Universal Scalability Law to 1, 2, 4, 8 sessions per core.
* Results go to `doc/experiments/` with the analysis script.

## Dependencies

* `record-the-domain-events-of-every-save-and-answer-as-of-any-time`
* `route-reads-to-subscribers-and-writes-to-the-reference`

## Demo Slice (Rewind Bank)

Transfers and balance reads of Rewind Bank are the benchmark's load.

## Acceptance Criteria

* A committed report shows where the gateway adds or saves time per stage.
* Transactions per second are measured with several connections in parallel against the direct baseline and reported;
  one connection's transactions per second follow from its latency and are not judged
  (`benchmark-sgc-jdbc-against-postgresqls-driver-with-rewind-bank-data`, maintainer, 2026-12-11). Locally the harness
  runs as a smoke run; ADR-193's 70% threshold is judged on the production-like profile of
  `define-and-prove-the-products-quality-goals-on-load-profiles` (maintainer, 2026-12-12).
* The demo slice's documents or generated artifacts exist and are traced.

* The acknowledgement latency of an asynchronous write (from the client's write to the gateway's answer, which waits for
  one object write to S3-compatible storage) is measured at the median, 99th, and 99.9th percentile, beside the
  throughput, and published in the user guide with the storage it was measured on. It is a deliberate trade: object
  storage instead of the brokers' own disks buys durability across zones without replicating between brokers, elastic
  and cheap storage, and stateless instances, at the price of tens of milliseconds per acknowledgement, as a broker that
  writes its log straight to object storage pays it too (maintainer, 2026-12-27: "confirm").

## Tasks

- [ ] Write the harness and the report.
- [ ] Run the product discovery review before committing a visible change.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* none yet; the issue specifies its requirement first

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
