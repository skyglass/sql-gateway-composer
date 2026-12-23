# Apply Each Transaction Exactly Once

`req~apply-each-transaction-exactly-once~1`

Every log transaction must be applied to a target exactly once, including
after a crash, a lost acknowledgement, or a takeover by another instance.


Status: draft

Covers:
- `feat~log-apply~1`

Needs: scn, dsn
