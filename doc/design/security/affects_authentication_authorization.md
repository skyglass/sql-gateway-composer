# Affects Authentication / Authorization

Yes. The gateway forwards each client's own login to PostgreSQL (ADR-58): a SCRAM password login is relayed, and an OpenID token is forwarded as OAUTHBEARER and checked by PostgreSQL's validator module; PostgreSQL's grants decide, and Keycloak only admits (ADR-145).

## Main Threats

### The Gateway Acts With Rights of Its Own
`thrt~gateway-acts-with-rights-of-its-own~1`

A gateway that logs in with a role of its own, or switches to a client's role, would let a compromised instance read or write any client's data. Threat model: row T1. A read the gateway routes to a subscriber (ADR-84) runs there with the client's own login, the token or the password it holds for the `sgc-jdbc` session, in a read-only session, so the subscriber's grants decide it; a subscriber that refuses only sends the read to the next database, with `W-SGC-186`. The apply login only reads the applied positions.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: dsn

### A Token Issued for Another Purpose Logs In
`thrt~a-token-issued-for-another-purpose-logs-in~1`

The chosen validator module does not check a token's audience, so a valid token the realm issued to another client could open a database session. Threat model: row T2.

Status: proposed

Covers:
- `req~log-in-with-an-openid-token~1`

Needs: dsn

### A Token Session Outlives Its Token
`thrt~a-token-session-outlives-its-token~1`

PostgreSQL checks a token only at login (`probe-postgresqls-openid-login`), so a session keeps its role's rights after
its token expires, or after Keycloak disables the client or the person, until the session ends. Threat model: row T9.
The gateway ends a forwarded token's session at its expiry and a client-secret session when its renewal is refused
(ADR-169); a session of a client or person disabled before its token expires waits for the admission check
(`authorize-clients-with-keycloak-roles-and-postgresql-grants`).

Status: proposed

Covers:
- `req~log-in-with-an-openid-token~1`

Needs: dsn

### A Login Refusal Reveals Which Accounts Exist
`thrt~a-login-refusal-reveals-accounts~1`

An answer that says a login was refused because the account is unknown, disabled, or lacks `sgc-gateway-client` would
let a caller find out which accounts exist and which may log in, and guess passwords only for those. Threat model: row T17. The gateway answers
every refused login like a wrong password and writes the reason only to its own log: a password login (`E-SGC-74`), and a
client-secret login whose secret is wrong, whose client is unknown or disabled, or whose account lacks the role
(`E-SGC-81`, the same `28P01` answer for all), and a refresh-token login whose refresh token is expired, revoked, or
unknown, or whose account is disabled or lacks the role (`E-SGC-82`). A client refused again and again is reported once a minute (`W-SGC-78`).

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: dsn

### A Capture Login Reads Every Change Past the Grants
`thrt~a-capture-login-reads-every-change-past-the-grants~1`

A login with `REPLICATION` reads every committed row change of the tables its publication names, whatever their
grants allow, and a slot nobody reads keeps the database's write-ahead log until the disk is full
(`doc/experiments/change-visibility.md`, DB-15). The capture login is the gateway's own, holds no other right, reads only
the schema's publication, and its slot is bounded by `max_slot_wal_keep_size` (ADR-212).

Status: proposed

Covers:
- `req~journal-only-writer~1`

Needs: dsn

## Required Controls

* forward the client's own login; never hold a role that can act as a client
* let PostgreSQL decide every right; Keycloak can only refuse
* accept only tokens that carry the database-only scope
* end a token session when its token can no longer be renewed
* list to a client only the schemas of its reference that its own role may use, as PostgreSQL decides in its session,
  and name who declared one only to that role, so `SHOW GATEWAY SCHEMAS` reveals no other schema or user (ADR-173)
* answer `SHOW GATEWAY OUTCOME` only for the schemas the client's own role may use, as PostgreSQL decides in its
  session, and outside a transaction, without a grant on the gateway's apply schema and without the database's message
  of a dead letter (ADR-149)

## Mitigations

| Threat | Decisions |
|---|---|
| `thrt~gateway-acts-with-rights-of-its-own~1` | ADR-58 `dsn~forwarded-client-login~1`, ADR-145 `dsn~postgresql-authorizes-keycloak-admits~1`, ADR-146 `dsn~grant-snapshot-as-events~1`, ADR-84 `dsn~read-write-routing~1` |
| `thrt~a-token-issued-for-another-purpose-logs-in~1` | ADR-164 `dsn~database-only-scope-for-token-logins~1` |
| `thrt~a-token-session-outlives-its-token~1` | ADR-169 `dsn~gateway-ends-token-sessions~1` |
| `thrt~a-login-refusal-reveals-accounts~1` | ADR-145 `dsn~postgresql-authorizes-keycloak-admits~1` |
| `thrt~a-capture-login-reads-every-change-past-the-grants~1` | ADR-212 `dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1` |

## Residual Risk and Open Threats

* `thrt~gateway-acts-with-rights-of-its-own~1`: an asynchronous write is applied with the gateway's apply login, so
  intake decides it from the grant snapshot of its schema (ADR-146): a grant revoked in PostgreSQL still admits writes
  until the next refresh, at most `snapshot-interval` later (10 s by default); a missing or old snapshot is read at once,
  and asynchronous writes are refused with `E-SGC-125` only while the catalog cannot be read. A refusal by the snapshot
  is decided again by a fresh read, at most once per schema and instance per `snapshot-min-interval` (1 s by default),
  so a client that keeps sending refused writes cannot load the catalog. Row-level security and a changed session role
  are refused, not decided. A session of the WebSocket protocol is decided alike (ADR-150): it counts a `SET ROLE` or
  `SET SESSION AUTHORIZATION` it ran as a changed role until a `RESET`, `DISCARD ALL`, or, for `SET LOCAL`, the end
  of its transaction, so a role it switched to never writes asynchronously with its login's grants.
* `thrt~a-token-session-outlives-its-token~1`: a client disabled in Keycloak keeps an access-token session until its
  token expires, at most the token's lifetime (5 minutes in the test realm); a client-secret session ends at its next
  renewal, and a password session at the next admission check of its instance (`admission-interval`, 5 minutes by
  default). While Keycloak cannot be asked, open password sessions stay open, and new password logins are refused.
  A token issued before its account was disabled is admitted until it expires, until
  `refuse-a-disabled-accounts-token-before-it-expires` (OS-2) closes it without a Keycloak round trip per login.
* The gateway holds one more secret, the admission client's, whose service account may only view users
  (`view-users`); it reads accounts and changes none.
* Token logins rest on a validator module that is still marked experimental (`probe-postgresqls-openid-login`).
