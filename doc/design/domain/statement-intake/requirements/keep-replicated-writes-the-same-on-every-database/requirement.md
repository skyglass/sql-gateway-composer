# Keep Replicated Writes the Same on Every Database

`req~keep-replicated-writes-the-same-on-every-database~1`

A client's write into an exclusive replicable virtual schema must give the same rows on the reference and on every
subscriber, also when the schema's transaction log is replayed from its start. The gateway decides once, at intake,
every value that would differ per database: it rewrites the write with a typed slot in place of each clock function
(`now()`, `current_timestamp`, `transaction_timestamp()`, `statement_timestamp()`, which share one slot of the
transaction's acceptance time), each drawn value (`random()`, `gen_random_uuid()`), and each value
the statement reads from its session (`current_user` and `session_user` as the client's own login, `current_schema`),
and keeps the session's `TimeZone`, `DateStyle`, and `IntervalStyle` with it. A write it cannot keep the same, a
per-row value in a set-based write, a per-call clock (`clock_timestamp()`, `timeofday()`), a sequence's next value (`nextval()`, until a provider pins it), a function off the list it
can pin, a read of a relation outside the schema, or a statement outside the grammar, is refused at intake with its
error code and mitigation, and nothing is kept; every refusal is logged with its rule and the gateway's version and
counted by rule. A client may write the schema through the gateway when its login is a member, without the role's privileges, of a
role that holds the write's privilege on the table; any other write is refused with SQLSTATE `42501` before it is
pinned. A client previews a write with the marker `/* sgc: preview */`: the gateway answers one row with the
write's route, its refusal, its rewritten text, its pinned values, and the session's settings, and runs and keeps
nothing; a preview is refused when the write itself would be.

Status: proposed

Covers:
- `feat~statement-intake~1`

Needs: scn, dsn, thrt
