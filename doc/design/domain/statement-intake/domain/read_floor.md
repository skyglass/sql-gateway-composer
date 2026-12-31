# Read Floor

`dom~read-floor~1`

The read floor of one session of the gateway's protocol: the lowest position its next read of an exclusive replicable
virtual schema may come from. It starts at 0, a write's position and each read's boundary raise it, and nothing lowers
it, so a session reads its own writes and never sees time go backwards. A database admits a read when its applied
position is at or past the floor and its lag, the log head minus its applied position, is within the session's
accepted lag; a session without an accepted lag accepts any lag. The applied position is read with the apply login just
before the read's snapshot starts, so it is a lower bound of what the answer includes, and a database restored from an
old backup admits a read only by the position it holds. Its rules are the scenarios of
[read_floor.feature](read_floor.feature), run by `ReadFloorDomainAcceptanceTest`.

Needs: scn
