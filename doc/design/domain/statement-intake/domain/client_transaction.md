# Client Transaction

`dom~client-transaction~1`

The Client Transaction is what the gateway keeps of one client session's open transaction (ADR-149, ADR-150). The
transaction's first write chooses its write mode; a later write with the other mode is refused with SQLSTATE `25000`
and `E-SGC-94`, and any refusal fails the transaction, whose further statements are refused with `25P02` and
`E-SGC-109` until it ends, as PostgreSQL ignores the statements of a failed transaction. A write's mode is its marker's,
else the mode its transaction chose, else `SET LOCAL sgc.write_mode`, else `SET sgc.write_mode`, else synchronous; its
idempotency key is its marker's, else `SET LOCAL sgc.idempotency_key`'s. An asynchronous transaction holds its writes,
all into one schema (`E-SGC-110` for another), and has no savepoints (`E-SGC-111`); so does a synchronous transaction
into an exclusive replicable schema, whose writes go to the schema's transaction log at `COMMIT`. A transaction writes
either through a log or straight to its database, never both (`0A000`, `E-SGC-174`). `sgc.write_mode` takes only
`async` and `sync` (`22023`, `E-SGC-112`). When the transaction ends, only the session's own setting stays. Its rules
are the scenarios of [client_transaction.feature](client_transaction.feature), run by
`ClientTransactionDomainAcceptanceTest`.

Needs: scn
