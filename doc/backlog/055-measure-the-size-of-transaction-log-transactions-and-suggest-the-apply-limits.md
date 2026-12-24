# Measure the Size of Transaction Log Transactions and Suggest the Apply Limits

**Milestone:** OS-2

## Goal

The apply's limits start large on purpose: `sgc.gateway.buffer.apply.max-changed-rows` is `1000000000` and
`sgc.gateway.buffer.apply.unapplied-age-limit` is `1h`, so they only catch a runaway statement or a stuck apply until
measurements say better (maintainer, 2026-12-24). This research issue measures how large the transactions of a
transaction log get on the load profiles of `define-and-prove-the-products-quality-goals-on-load-profiles`, and what
each size costs the apply, the log, and PostgreSQL, and suggests measured maximum values and defaults for every limit.

## Design (proposed, to be confirmed with the maintainer)

* Measure per transaction: the statements, the bytes in the log, the changed rows, the apply time and the commit time,
  the WAL bytes PostgreSQL writes, and the memory of the gateway while it reads and applies the batch; record the
  machine, the load average, and the PostgreSQL settings with every run (`no-machine-lock`).
* Sweep each size from small to the point where a measured cost breaks a quality goal: an apply batch longer than
  its lock timeout or the leader's term renewal, a log object larger than the object store's single write, a batch
  that holds the apply of the other schemas back, or a gateway heap that grows past its cap.
* Suggest, from the measurements, a maximum and a default for `max-changed-rows`, `max-transactions`,
  `max-statements`, `max-bytes`, and `unapplied-age-limit`, and whether a transaction's size needs a limit of its
  own at intake (refused before it is logged) as well as at apply.

## Scope

* A benchmark of transaction sizes against PostgreSQL and the object storage of the tests, tagged `Benchmark`.
* A report with the measurements and the suggested values in `doc/design/`, and the user guide's table of the apply
  settings updated to the values the maintainer confirms.

## Out of Scope

* Changing a default before the maintainer confirms the report's suggestion.
* Iceberg's log format (OS-2's own issues).

## Dependencies

* `define-and-prove-the-products-quality-goals-on-load-profiles`
* GH-111 (`batch-the-apply-of-the-transaction-log-and-isolate-a-failing-transaction`)

## Acceptance Criteria

* A repeatable benchmark measures, for each transaction size of the sweep, the costs named in the design, and its
  report states the machine, the load average, and the settings of every run.
* The report suggests a maximum and a default for each apply limit with the measurement it follows from, and names
  the first quality goal each larger value would break.
* The confirmed values are the defaults in the code and in the user guide, with the reason in one line each.

## Tasks

- [ ] Write the benchmark of transaction sizes, tagged `Benchmark`.
- [ ] Run the sweep and write the report with the suggested values.
- [ ] Set the confirmed defaults in the code and the user guide.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* `dsn~batched-apply-isolates-a-failing-transaction~1` (ADR-210)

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
| contract-derived-before-code | FLAG | PENDING | | |
| quality-goals-reachable | FLAG | PENDING | | |
