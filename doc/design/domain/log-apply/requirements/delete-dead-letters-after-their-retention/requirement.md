# Delete Dead Letters After Their Retention

`req~delete-dead-letters-after-their-retention~1`

The gateway deletes a dead letter of the apply, of a buffered schema or of a transaction log, with the exclusion it
keeps, once it is older than `sgc.gateway.apply.dead-letter-retention` (default 7 days), so the dead letters do not
grow without limit. A gauge counts the dead letters older than `sgc.gateway.apply.dead-letter-alert-age` (default 3
days), so an operator alerts on a value above 0 before a dead letter nobody looked at is deleted; a start with an alert
age not shorter than the retention is refused with an error code and its mitigation.

Status: proposed

Covers:
- `feat~log-apply~1`

Needs: scn
