# Write an Exclusive Replicable Virtual Schema Through Its Transaction Log

`req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1`

A client's write or structure change into an exclusive replicable virtual schema must first be committed, with its pinned
values (`keep-replicated-writes-the-same-on-every-database`) and its idempotency key, to the schema's transaction log in
object storage, and only then reach its databases. A plain write is answered from its outcome, once the reference
applied it: the row count of each statement, or its failure with PostgreSQL's own SQLSTATE and a message that names no
value, while no database keeps any of its rows and the log marks it discarded. A write marked `/* sgc: async */` is
answered once the log holds it, with its transaction ID. Without an outcome by its deadline plus one apply attempt, the
client is refused with a retryable error code that names the transaction ID. A resend under the same idempotency key is
applied once. A structure change runs on every database under the schema's owner role, so the owner role owns every
table it creates. An unreachable object storage refuses the write with a retryable error code and its mitigation, and
nothing is kept. `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA` keeps the log for its retention, and a new declaration of
the same name starts a new log with its own identity.

Status: proposed

Covers:
- `feat~statement-intake~1`

Needs: scn
