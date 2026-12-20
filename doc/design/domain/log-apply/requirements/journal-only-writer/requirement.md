# Preserve the Journal-Only Writer Boundary

`req~journal-only-writer~1`

Replay equivalence applies only when the transaction log is the sole writer of every
logged table that a logged statement reads or writes. The product must
define the logged scope, reject or explicitly flag an external read, and
make a detected direct target write a visible divergence requiring explicit
recovery. The later intake, subscription, administration, and access-model
capabilities implement this boundary.

Status: proposed

Covers:
- `feat~log-apply~1`

Needs: scn, dsn, thrt
