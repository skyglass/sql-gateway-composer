# Long Read

`dom~long-read~1`

A Long Read is a read a client submitted to run later: its query ID, its idempotency key, the submitting login, its SQL,
its state, its start, end, row count, and the instance whose lease runs it. A read the database refuses fails with the database's SQLSTATE and message, like one that ran past
`statement-timeout` (`57014`). It admits a submission while the login runs
fewer than `max-running-per-client` reads (`53400` otherwise), its session has not changed its role (`0A000`), and the
gateway can keep a session of its login for the read: a token that outlives `statement-timeout`, or a password given
to the gateway, never a password login the gateway only relayed (`0A000`); a
resend under the same key by the same login is the same read, and under the same key with another SQL it is refused
(`22023`). Its state moves from `submitted` to `running` to `completed`, `failed`, or `cancelled`, and a completed
read becomes `expired` once its time to live passes; a read in an end state never changes again. A running read whose
instance's lease ended, whose result outgrew `max-result-size` (`54000`), or that ran past `statement-timeout`
(`57014`) is `failed` with a mitigation. Only the submitting login sees its state and rows; any other is refused with
`42501` and nothing of the read. Its rules are the scenarios of [long_read.feature](long_read.feature), run by
`LongReadDomainAcceptanceTest`.

Needs: scn
