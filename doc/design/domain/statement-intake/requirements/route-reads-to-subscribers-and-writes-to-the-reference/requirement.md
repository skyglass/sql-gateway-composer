# Route Reads to Subscribers and Writes to the Reference

`req~route-reads-to-subscribers-and-writes-to-the-reference~1`

The gateway must send every write and every statement of an explicit transaction to the reference, and may send a read-only statement outside a transaction to a subscriber that has applied at least the session's read floor, so that reads scale out while every client still reads its own writes and never sees time go backwards, also after its driver reconnects to another gateway instance; when no subscriber is caught up, or a statement cannot be proven read-only, it goes to the reference. Every answer of a read names its read boundary, and a session may limit the lag it accepts.

Status: proposed

Covers:
- `feat~statement-intake~1`

Needs: scn
