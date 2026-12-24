# Retry a Dead Letter of the Transaction Log

`req~retry-a-dead-letter-of-the-transaction-log~1`

An administrator who repaired the cause of a dead letter of an exclusive replicable virtual schema retries it with
`RETRY GATEWAY DEAD LETTER '<transaction ID>'`: the gateway appends the dead letter's writes as a new transaction at
the end of the schema's transaction log, so every database applies it once, in log order, like any other transaction.
A second retry of the same dead letter adds nothing and answers the first retry's transaction ID; a retry that fails
again becomes a dead letter of its own, and the first one stays as it was. Only a login that may write the schema
retries, as for a write of its own; any other is refused like that write, and nothing is appended.

Status: draft

Covers:
- `feat~log-apply~1`

Needs: scn
