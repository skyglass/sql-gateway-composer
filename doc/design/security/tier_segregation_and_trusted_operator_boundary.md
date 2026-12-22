# Tier Segregation and Trusted-Operator Boundary

Yes. Clients, Traefik, the gateway's instances, PostgreSQL, Keycloak, Vault, and object storage sit on different trust levels, and operators administer the gateway.

## Main Threats

### A Compromised Gateway Takes the Secrets It Holds
`thrt~a-compromised-gateway-takes-the-secrets-it-holds~1`

An attacker who controls a gateway instance copies what it holds: the reference database's TLS key, which ADR-161 puts
there, impersonates the database to every client, also those that connect directly, until the key is rotated; client
secrets in the `client-secret` mode log in as those clients from anywhere; tokens in flight log in until they expire;
and the gateway's own credentials reach its configuration database and Vault. Threat model: row T10.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: dsn

### A Compromised Gateway Misuses Live Sessions
`thrt~a-compromised-gateway-misuses-live-sessions~1`

The gateway relays every authenticated session in plain text, so a compromised instance reads every statement and row
that passes, sends statements of its own into a client's session with that client's rights, and keeps the session open
after the client disconnected, for as long as the database lets it. Threat model: row T11.

Status: proposed

Covers:
- `constr~gateway-acts-for-no-one~1`

Needs: dsn

### A Foreign Process Joins the Instance Group
`thrt~a-login-that-may-act-as-the-apply-login-writes-an-exclusive-schema~1`

A login that may take the role of a database's apply login, such as the DBA who created it with
`createrole_self_grant`, can write an exclusive replicable virtual schema past the gateway's transaction log, and a DBA
with `CREATEROLE` can give itself that right again at any time; no check of the gateway can keep it out (DB-18).

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

Needs: dsn

`thrt~a-foreign-process-joins-the-instance-group~1`

The instances' Raft group orders the transaction logs and elects the leader that runs leader-only jobs; a process that
reaches the peers' port and joins as a peer could read every entry, vote, or propose entries of its own, and so reorder
or forge a log. Threat model: row T15.

Status: proposed

Covers:
- `constr~event-sourcing-integrity~1`

Needs: dsn

## Required Controls

* each boundary authenticates its peer; the gateway holds no rights on client data (`constr~gateway-acts-for-no-one~1`)
* the gateway holds no long-lived secret a stolen copy could reuse, and the database, not the gateway, bounds what a
  session can do and how long it lives

## Mitigations

| Threat | Decisions |
|---|---|
| `thrt~a-compromised-gateway-takes-the-secrets-it-holds~1` | ADR-206 `dsn~catalog-login-without-data-rights~1` (the catalog login reads structures, never a row), ADR-182 `dsn~gateway-holds-no-reusable-secret~1`, ADR-184 `dsn~hardened-isolated-gateway-instances~1` |
| `thrt~a-compromised-gateway-misuses-live-sessions~1` | ADR-183 `dsn~database-bounds-client-sessions~1`, ADR-184 `dsn~hardened-isolated-gateway-instances~1` |
| `thrt~a-login-that-may-act-as-the-apply-login-writes-an-exclusive-schema~1` | ADR-154 `dsn~exclusive-replicable-virtual-schemas~1`: the declaration refuses, and the readiness reports, every other login that may write the schema; a login that may act as the apply login is the operator's own trust, which the user guide names |
| `thrt~a-foreign-process-joins-the-instance-group~1` | ADR-196 `dsn~raft-groups-coordinate-the-gateway~1`: mutual TLS between the peers with the installation's certificate, the peers listed in the configuration, the peers' port reachable only from the installation's instances |

## Residual Risk and Open Threats

* Open: STRIDE per trust boundary (`write-the-threat-model`).
* Open: ADR-182 to ADR-184 are proposed; `hold-no-reusable-secret-at-the-gateway`,
  `let-the-database-bound-what-a-compromised-gateway-can-do`, and `harden-and-isolate-gateway-instances` own them
  (maintainer, 2026-12-10).
* Residual: a login that may act as an apply login writes an exclusive replicable virtual schema unnoticed until the
  change capture of `refuse-direct-writes-to-an-exclusive-replicable-virtual-schema` (ADR-212) sees the write.
* Residual: while a session is open, a compromised instance reads its data and acts with its client's rights; only
  encryption by the client application itself, of values the gateway need not read, would hide them.
