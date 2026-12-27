# GH-115 Compact the Transaction Log into Day Objects

**Milestone:** OS-1

## Goal

Keep the transaction log of an exclusive replicable virtual schema for good, and cheap to read: a leader-only job
rewrites the committed entries of each log out of the mixed intake batches into per-log objects under
`logs/<log-id>/<first-position>` (ADR-156), closed by size or age, with a checksum chained per entry. An intake batch is
removed only once every database applied it and every log in it is compacted, so a database added later replays the
log from its first position; the instance group's index keeps one entry per per-log object instead of one per
transaction; and the index can be rebuilt from the per-log objects when it is lost. Added on 2026-12-10 after the
reference project, which closes its log segments by size or age.

## Design (confirmed in the gap review, (gap review, maintainer, 2026-12-25: "confirm all"))

* **The log is kept (finding 1):** today an exclusive schema's index entries are dropped once every database applied
  them, and its intake batches are released and removed after `sgc.gateway.buffer.retention`, so a database added
  after the retention finds no log, against ADR-156 ("in OS-1 the proprietary log keeps every batch"). An intake batch
  is released only once every database applied it *and* every exclusive log in it is compacted.
* **Per-log objects, closed by size or age (finding 2):** the job appends each exclusive log's committed entries, in
  position order, to an open per-log object under `logs/<log-id>/<first-position>`, and closes it at
  `sgc.gateway.log.compaction.max-object-size` (128 MB) or `sgc.gateway.log.compaction.max-age` (1 h), whichever comes
  first; a closed object is never changed.
* **One index entry per object (finding 3):** once an object is written, the instance group replaces the per-transaction
  entries of its range with one entry (first and last position, object key, the chained checksum of its last entry);
  the snapshot moves to format 12 and still reads format 11.
* **A checksum chained per entry (finding 4):** each entry of a per-log object carries the checksum of its content and
  of the previous entry's checksum (ADR-80), starting from the last entry of the log's previous object.
* **Rebuild the index (finding 4):** a lost index is rebuilt from the per-log objects in position order, checking the
  chain; it restores the log up to its last compacted position and names that position, since the intake tail's
  positions live only in the instance group; a gap or a broken chain refuses the rebuild with an error code and its
  mitigation.
* **Several instances (finding 5, ADR-52):** only the leader runs the job (`run-scheduled-jobs-on-the-leader-only`);
  each object is written with a conditional create, and a second compactor of the same range checks that the existing
  object holds the same entries and chain; the switch of the index is an instance-group entry with the leader's term,
  so a former leader's switch is refused.
* **Readers before the switch (finding 6):** a reader that started on the intake objects keeps reading them until the
  existing retention removes them after the switch; no new setting.
* **Scope (finding 7):** OS-1 compacts only the logs of exclusive replicable virtual schemas; a buffered write log keeps
  its removal after apply, and captured replicable schemas have no log yet.
* **Security:** `thrt~others-than-the-gateway-use-its-bucket~1`: the chain is checked before the index switches to an
  object and by every rebuild, so a changed or removed entry is named; no new threat.

## Dependencies

* `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`

## Demo Slice (Rewind Bank)

A day of Rewind Bank's transfers is compacted into one object, and a new subscriber replays it unchanged.

## Acceptance Criteria

* `TransactionLogCompactionIT`: the committed entries of an exclusive log become per-log objects under `logs/`, closed
  at the size or the age, with the same entries in position order and a checksum chained per entry; a reader that
  started before the switch reads every entry.
* A database of Rewind Bank's `bank` restored from a backup older than `sgc.gateway.buffer.retention` replays the log
  from its restored position and holds the same rows as the reference (a scenario of `subscriber-applier`; adding a
  database to a declared schema stays with `create-an-exclusive-replicable-virtual-schema-based-on-a-postgresql-schema`,
  maintainer, 2026-12-25: "confirm all").
* An intake batch is removed only once every database applied it and every exclusive log in it is compacted; a
  buffered write log's batches are removed after apply as before.
* The instance group keeps one index entry per per-log object, also across a snapshot restore, and reads a format-11
  snapshot.
* A lost index is rebuilt from the per-log objects up to the last compacted position, which it names; a gap or a broken
  chain refuses the rebuild with an error code and its mitigation.
* Two instances at once: only the leader compacts, a second compactor of the same range finds the same object, and a
  former leader's switch is refused (an integration test running both).
* The user guide documents the compaction settings and how a database restored from an old backup catches up.

## Tasks

- [x] Write the scenario of a database restored from a backup older than the retention, `@pending`, and the design notes
      of ADR-156.
- [x] Keep an exclusive log's intake batches until it is compacted, and write the per-log objects with their chain.
- [x] Replace the per-transaction index entries by one per object, with snapshot format 12.
- [x] Rebuild a lost index from the per-log objects.
- [x] Write `TransactionLogCompactionIT` with two instances.
- [x] Run the product discovery review before committing a visible change.
- [x] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| The committed entries of an exclusive log become per-log objects under `logs/`, closed at the size or the age, in position order with a chained checksum; a reader that started before the switch reads every entry | `TransactionLogCompactionIT.twoCompactorsAndAFormerLeaderLeaveOneChainedLogThatEveryPeerReadsTheSame` (three Raft peers, 8.5 s); `TransactionLogCompactionTest.readsTheSameTransactionsWithTheSameAcceptanceTimesBeforeAndAfterTheCompaction`, `readsOnFromTheBatchesAfterTheLastCompactedPosition`, `stopsTheReadAtAChangedPerLogObject` | Verified |
| A database of Rewind Bank's `bank` restored from a backup older than the retention replays the log from its restored position and holds the same rows as the reference | `scn~replication.subscriber-applier-catches-up-a-database-restored-from-an-old-backup~1` in `GatewayCucumberIT` (268 of 268 in the targeted recheck); `BufferedBatchApplierUseCaseTest.readsThePositionAgainAtEachRegistrationCheckSoARestoredDatabaseReplaysFromItsRestoredPosition` | Verified |
| An intake batch is removed only once every database applied it and every exclusive log in it is compacted; a buffered write log's batches are removed after apply as before | `TransactionLogCompactionTest.keepsAnExclusiveLogInPerLogObjectsAfterTheRetentionRemovedItsBatches`; `BufferedWriteLogPositionsTest.releasesABatchOnceEveryOneOfItsTransactionsIsAppliedAndKeepsTheReleasedInItsSnapshot` | Verified |
| The instance group keeps one index entry per per-log object, also across a snapshot restore, and reads a format-11 snapshot | `TransactionLogCompactionTest.keepsAnExclusiveLogInPerLogObjectsAfterTheRetentionRemovedItsBatches` (snapshot round trip); `BufferedWriteLogPositionsTest.readsASnapshotOfFormatElevenWithoutExclusiveLogsOrCompactedRanges` | Verified |
| A lost index is rebuilt from the per-log objects up to the last compacted position, which it names; a gap or a broken chain refuses the rebuild with an error code and its mitigation | `TransactionLogCompactionTest.rebuildsALostIndexFromThePerLogObjectsUpToTheLastCompactedPosition` (`W-SGC-185`), `refusesTheRebuildOfALogWithAGapAChangedObjectOrNewTransactionsFirst` (`E-SGC-184`), `neverRebuildsTheLogOfADroppedSchema`; `ErrorCatalogTest` | Verified |
| Two instances at once: only the leader compacts, a second compactor of the same range finds the same object, and a former leader's switch is refused | `TransactionLogCompactionIT.twoCompactorsAndAFormerLeaderLeaveOneChainedLogThatEveryPeerReadsTheSame` | Verified |
| The user guide documents the compaction settings and how a database restored from an old backup catches up | `doc/user-guide/README.md`: the three `sgc.gateway.log.compaction.*` rows and the paragraph on a restored database and the rebuild codes; the doc and trace check passed | Verified |

Checks: the scoped check `scripts/local-ci.sh --affected` failed once on a port race and a race in the restore glue (both fixed); the
targeted recheck then passed (1,036 unit tests, 268 of 268 Cucumber scenarios), with unit coverage of the 6 changed classes
at 91.7% (gate 90%), Grype without findings, and Sonar with 0 issues and 0 hotspots after one round of fixes. An
intermittent `E-SGC-122` refusal under load, seen also on GH-113's code, went to `decide-a-write-right-after-its-grant-from-the-new-grant` (ADR-215).

## Trace Targets

* dsn~transaction-log-in-object-storage~1 (ADR-156, `draft`: its `itest` is `TransactionLogCompactionIT`)
* req~replicate-replicable-schemas-to-subscribers~1 (the scenario of a database added after the retention)

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, `PLAN.md`, `doc/design/open_issues.md`, `doc/design/resolved_issues.md`, this changeset,
ADR-156, ADR-80, ADR-189, `BufferedWriteLogPositions`, `WriteLogRetention`, `IntakeBatch`,
`ObjectStorageBufferedWriteLog`, the user guide's write-log settings, `thrt~others-than-the-gateway-use-its-bucket~1`,
and the reference project's durable log store (segments closed by size or age).

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | the criteria map to ADR-156's `itest` and to a scenario of `req~replicate-replicable-schemas-to-subscribers~1` | |
| trace-targets-exist | REQUIRED | PASS | both exist; the new scenario starts `@pending` | |
| dependencies-done | REQUIRED | PASS | `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` is GH-108, merged | |
| open-questions-resolved | REQUIRED | PASS | `open_issues.md` is empty; the seven findings of the gap review are confirmed (2026-12-25) | |
| scope-stays-in-bounds | FLAG | PASS | only exclusive logs; the Iceberg tier and per-partition chains (ADR-189) stay with their issues | |
| failure-paths-tested | FLAG | PASS | a lost index, a gap, a broken chain, a second compactor, a former leader, a reader before the switch | |
| scales-without-architecture-change | FLAG | PASS | the index shrinks to one entry per object in the replicated state; only the leader compacts (ADR-52) | |
| events-stay-the-source-of-truth | FLAG | PASS | the per-log objects keep every entry unchanged, in order, with its chain | |
| built-as-the-gateways-own-client | FLAG | PASS | no configuration state; the log is the gateway's own (ADR-77) | |
| contract-derived-before-code | FLAG | PASS | the design states the release rule, the switch, the chain, and the interruption points of a compaction | |
| quality-goals-reachable | FLAG | N/A | OS-1 issue | |
