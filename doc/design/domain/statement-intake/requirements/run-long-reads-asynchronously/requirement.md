# Run Long Reads Asynchronously

`req~run-long-reads-asynchronously~1`

A client must be able to submit a long read with `SELECT sgc.submit_query('<sql>', '<key>')`, get its query ID at
once, close its connection, and later read the query's state with `sgc.query_status`, fetch its rows with
`sgc.query_result` in pages, or cancel it with `sgc.cancel_query`, from any gateway instance, through PostgreSQL's
protocol and through `sgc-jdbc` alike. The read runs with the client's own login and sees only what that login may
read; only the submitting login may see its state or fetch its rows. A submission resent with the same key gets the
same query ID. A result expires after its time to live; a read whose instance stops is reported `failed` with a
mitigation, never `running` forever; a submission over a limit is refused with a mitigation that names the setting.
A session that changed its role (`SET ROLE`, `SET SESSION AUTHORIZATION`) cannot submit a long read; its synchronous
statements pass through, and the database decides them. The read runs on a second session of the client's own login,
which the gateway opens from a token or from a password given through `sgc-jdbc`; a password login that PostgreSQL's
protocol relays, and a token that expires before the statement timeout, cannot submit a long read and are told how to
log in instead.

Status: proposed

Covers:
- `feat~statement-intake~1`

Needs: scn
