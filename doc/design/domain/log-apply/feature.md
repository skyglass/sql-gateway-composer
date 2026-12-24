# Log Apply

`feat~log-apply~1`

Applies the transaction log to every registered PostgreSQL target in position order, exactly once, the reference database first, and replays it onto targets registered later from a baseline.

Status: proposed

Covers:
- `feat~sql-gateway-composer~1`

Needs: req

## Requirements

| Requirement | Scenarios (use case) |
|-------------|----------------------|
| [`req~apply-buffered-writes-in-batches~1`](requirements/apply-buffered-writes-in-batches/requirement.md) | [buffered-batch-applier](requirements/apply-buffered-writes-in-batches/buffered-batch-applier/scenarios.feature) |
| [`req~drop-asynchronous-writes-past-their-deadline~1`](requirements/drop-asynchronous-writes-past-their-deadline/requirement.md) | [deadline-keeper](requirements/drop-asynchronous-writes-past-their-deadline/deadline-keeper/scenarios.feature) |
| [`req~retry-a-dead-letter-of-the-transaction-log~1`](requirements/retry-a-dead-letter-of-the-transaction-log/requirement.md) | [dead-letter-retrier](requirements/retry-a-dead-letter-of-the-transaction-log/dead-letter-retrier/scenarios.feature) |
| [`req~delete-dead-letters-after-their-retention~1`](requirements/delete-dead-letters-after-their-retention/requirement.md) | [dead-letter-purger](requirements/delete-dead-letters-after-their-retention/dead-letter-purger/scenarios.feature) |
| [`req~apply-each-transaction-exactly-once~1`](requirements/apply-each-transaction-exactly-once/requirement.md) | [exactly-once-applier](requirements/apply-each-transaction-exactly-once/exactly-once-applier/scenarios.feature) |
| [`req~data-error-policy~2`](requirements/data-error-policy/requirement.md) | [data-error-policy-applier](requirements/data-error-policy/data-error-policy-applier/scenarios.feature), [partition-value-releaser](requirements/data-error-policy/partition-value-releaser/scenarios.feature), [refused-write-reporter](requirements/data-error-policy/refused-write-reporter/scenarios.feature), [target-resumer](requirements/data-error-policy/target-resumer/scenarios.feature) |
| [`req~journal-only-writer~1`](requirements/journal-only-writer/requirement.md) | [direct-change-recorder](requirements/journal-only-writer/direct-change-recorder/scenarios.feature), [journal-only-write-guard](requirements/journal-only-writer/journal-only-write-guard/scenarios.feature) |
| [`req~periodic-ordered-apply~1`](requirements/periodic-ordered-apply/requirement.md) | [periodic-log-applier](requirements/periodic-ordered-apply/periodic-log-applier/scenarios.feature) |
| [`req~replay-transaction-log~3`](requirements/replay-transaction-log/requirement.md) | [baseline-retention-holder](requirements/replay-transaction-log/baseline-retention-holder/scenarios.feature), [transaction-log-replayer](requirements/replay-transaction-log/transaction-log-replayer/scenarios.feature) |
