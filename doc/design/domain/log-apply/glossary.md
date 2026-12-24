# Log Apply Glossary

The ubiquitous language of the log apply bounded context ([model](model.md)). Terms of this context; the shared kernel is in the global [Glossary](../glossary.md).

| Term | Meaning |
|------|---------|
| Apply login | The gateway's own PostgreSQL login that applies buffered transactions; the DBA grants it the writes of the buffered schemas only, and it acts for no one: no `SET ROLE`, no membership in a client's role (ADR-145, ADR-149). |
| Buffered apply batch | Consecutive asynchronous transactions of one buffered schema's write log, applied in one PostgreSQL transaction with the applied position, each in a savepoint of its own and with its session's `search_path` of intake. |
| Buffered dead letter | An asynchronous transaction PostgreSQL refused at apply, rolled back to its savepoint and kept in the apply schema's table `dead_letter` with its SQLSTATE, PostgreSQL's message, and its writes with their values, which a retry needs after the write log's retention removed them; logs and the notice name only its transaction ID. The rest of its batch is applied. |
| Reference exclusion | The position of a transaction of an exclusive schema's log that the reference dead-lettered, kept in the instance group's state and its snapshot until the dead letter's retention, so every database that follows the reference skips it, however far behind it is. |
| Follower halt | The stop of a database that follows its reference before a transaction it fails that the reference applied; it keeps no dead letter of its own, tries the transaction again in every apply period, and applies on by itself once the copy is repaired. |
| Dead-letter retry | `RETRY GATEWAY DEAD LETTER '<transaction ID>'`: the dead letter's writes appended as a new log transaction under a key derived from its ID, applied once on every database; a second retry answers the first one's ID. |
| Dead-letter retention | How long a dead letter and its exclusion are kept (`sgc.gateway.apply.dead-letter-retention`, 7 days); `sgc.apply.dead-letters.overdue` counts those older than `sgc.gateway.apply.dead-letter-alert-age` (3 days). |
| Dead-letter notice | The warning `W-SGC-97` that the session which wrote a buffered dead letter gets with the answer of its next statement, on whichever instance it is connected to. |
| Batch statistics | One row per committed buffered apply batch in the apply schema's table `apply_batch`, written in the batch's commit: its positions, applied transactions, dead letters, changed rows, and what stopped it. |
| Wake by commit | The in-memory, lossy signal of a committed position in a buffered schema's write log that starts the leader's apply at once; the apply period stays the fallback (ADR-211). |
| Write-log retention | How long an applied batch of the write log, or an upload no commit refers to, stays in object storage before the leader removes it (`sgc.gateway.buffer.retention`). |
| Registration end | The leader's end of a buffered schema's registration once the apply login can no longer use the schema, dropped or without `USAGE`, and its log is applied, with an audit row by `gateway apply` and the warning `W-SGC-119`; a later asynchronous write registers it again and continues its log. |
| Buffered apply position | The last applied position of a buffered schema's write log, kept in the reference database in the batch's transaction, so each transaction is applied once. |
| Apply Target | A database the log is applied to: only the apply master applies it, a subscriber stays behind the reference, and a halted target applies nothing until its transaction is skipped (`APPLY_TARGET`, [`dom~apply-target~1`](domain/apply_target.md)). |
| Target | An PostgreSQL database registered to receive journal apply. A target is the reference database, a subscriber, or a replay target. |
| Reference database | The designated authoritative PostgreSQL target. It applies each eligible position before subscribers, supplies reference-first gating and comparison, and may be replaced only through the recorded promotion procedure. |
| Subscriber | A non-reference target that receives the transaction log after the reference database has applied the same position. It never becomes authoritative merely by applying entries. |
| Log applier | The dialect port (`LogApplier`) with one method, `apply`: it runs one log transaction and moves the applied position in one target transaction. |
| Apply outcome | The result of the log applier for one transaction: `APPLIED`, or `ALREADY_APPLIED` when the position was already reached. |
| Apply failure reason | Why the log applier failed: `CONCURRENT_PROGRESS` (another worker moved the position), `SESSION_MISMATCH`, `MISSING_PRIVILEGE`, `MISSING_SCHEMA`, or `STATEMENT_FAILED`. |
| Apply | Executing log transactions on a target in position order. |
| Apply period | The configured interval at which every instance runs the apply scheduler. |
| Apply master | The service instance that leads the global-log group and applies every target. |
| Apply worker | The apply master's worker for one target. |
| Apply run | One execution of the apply for one target: a range of log positions and an outcome: `APPLIED`, `FAILED`, `HALTED`, or `RECOVERED` when a run is recorded after a crash for work the target had already committed. |
| Session settings mismatch | `SESSION_SETTINGS_MISMATCH`: a target's system-only value differs from the session parameters declaration, so the target pauses with the parameter and both values. |
| Batch | Consecutive batchable log transactions applied in one PostgreSQL transaction, up to the maximum batch size. |
| Applied position | The position of the last log entry applied to a target, stored in the target's `APPLY_POSITION` table in the same transaction as the work. |
| Lag | Log head minus a target's applied position. |
| Halted | State of a target whose next log transaction failed with a non-transient error; nothing more is applied until the transaction is skipped. |
| Failure category | `TRANSIENT` (retried in the next period), `AUTHORIZATION` or `REJECTED` (target halted). |
| Redacted failure reason | Failure text with SQL text, parameters, and credentials removed; PostgreSQL error codes are kept. |
| Replay target | A target registered later with a baseline position, for example a restored backup or a disaster-recovery database. |
| Baseline position | The applied position at which a replay target's data starts; the replay applies the log after it. |
| Rebaseline | The recorded recovery procedure that establishes a target from a new baseline at position P and resumes apply from P + 1. It is required when retained history is insufficient or a target's identity or state is inconsistent; it never silently fills a gap. |
| NEEDS_REBASELINE | Target state in which apply cannot resume until an administrator completes a rebaseline, for example after its retention hold exceeded the permitted age. |
| Replay equivalence | Two targets that applied the same log from the same baseline have the same table contents. |
| Error class | The category of an apply error (`DATA`, `SCHEMA`, `TRANSIENT`, `TIMEOUT`, `AUTHORIZATION`, `FENCED`, `UNKNOWN`), which decides whether a transaction is retried, dead-lettered, or halts its target. |
| Data error policy | Per table: `DEAD_LETTER` (default, the failing transaction goes to the dead-letter queue and the target continues) or `HALT` (the target stops until the transaction is skipped). |
| Dead letter | A transaction that failed with a data error, kept in the dead-letter queue with its reason until it is retried or discarded. |
| Parked transaction | `PARKED`: a later transaction on the same partition value as a dead letter, waiting behind it so the per-key order holds. |
| Scope | Whether a skip or dead letter applies to every target and replay (`GLOBAL`, a failure on the reference). A failure only on a subscriber is no dead letter: it rolls back and blocks the subscriber's tables. |
| Diverged | `DIVERGED`: the state of a subscriber's tables whose contents are known to differ from the reference, after a failure only there, a row count or checksum that differs, or a check at a moment of a design decision. A diverged table is blocked until it is repaired. |
| Blocked table | A table of a subscriber that takes no further transaction until it is repaired from a snapshot of the reference and checksums prove it equal; a later transaction that writes or reads it waits as a whole, and the tables it writes join the blocked set. Its state is kept in the applied position. |
| Version conflict | `VERSION_CONFLICT`: a versioned write whose stated versions differ from the reference's; it is refused for every target and replay, never dead-lettered, and its producer learns the refusal. |
| Result fingerprint | The count and order-independent hash of what a transaction changes, which each database computes in the same PostgreSQL transaction and a subscriber compares with the reference's before it commits; chained per table, it shows that a table has the same history up to a position. |
| Migration failed | `MIGRATION_FAILED`: a subscription paused at a marker, because a Flyway script failed there or its history differs from the marker's release. |
| Schema error | `SCHEMA_ERROR`: a subscriber paused at a transaction, because an object or column was not found or a type did not fit, so an administrator has to look at it. |
| Reference first | The rule that subscribers never apply beyond the reference database's applied position. |
| Write deadline | The acceptance time of an asynchronous write plus the duration of its marker's `deadline`, both read from the write log; a write whose deadline passed before its apply is kept as a dead letter with `W-SGC-139` ([`dom~write-deadline~1`](domain/write_deadline.md)). |
| Deadline keeper | The use case of the apply that keeps a write past its deadline as a dead letter (`uc~log-apply.deadline-keeper~1`). |
