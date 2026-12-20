# See a Direct Change of an Account

`req~rewind-bank.see-a-direct-change-of-an-account~1`

Dana, Rewind Bank's DBA, must see that the gateway notices an `UPDATE` she makes on `accounts` directly on PostgreSQL,
with its commit time, as a write without the gateway's origin, while the gateway's own write to the same table is told
apart.

`ChangeVisibilityProbeIT` proves today what PostgreSQL reveals (`doc/experiments/change-visibility.md`): every row
change with its commit time, not the committing role, and the gateway's own commits marked by a replication origin.
This scenario runs once `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema` reports direct writes.

Status: proposed

Covers:
- `feat~rewind-bank~1`

Needs: scn
