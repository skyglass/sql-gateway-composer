# Impacts External Interfaces / APIs

Yes. Clients reach the gateway through the PostgreSQL wire protocol, its database-neutral protocol over WebSocket, and the REST administration API.

The WebSocket protocol's answers carry the gateway's `warnings` as PostgreSQL's protocol carries notices: only the
session's own, such as the transaction ID of its asynchronous write or the dead letter of a transaction it wrote, so a
session learns nothing of another's writes (ADR-150, `thrt~a-reused-idempotency-key-reveals-another-transaction~1`).

## Main Threats

### Channel Binding Is Downgraded
`thrt~channel-binding-is-downgraded~1`

A gateway that ended TLS with a certificate of its own would force clients to turn SCRAM channel binding off, so a man in the middle could relay their password logins unnoticed (DB-1). Threat model: row T5.

Status: proposed

Covers:
- `req~open-sessions-with-the-clients-own-login~1`

Needs: dsn

`thrt~a-web-page-opens-the-gateways-websocket~1`

A web page that a user of the internal network visits opens the gateway's WebSocket protocol from the user's browser
(cross-site WebSocket hijacking) and tries logins or floods sessions from inside the network. Threat model: row T12.

Status: proposed

Covers:
- `req~open-sessions-with-the-clients-own-login~1`

Needs: dsn

`thrt~a-client-names-a-host-outside-the-gateways-certificate~1`

A client opens the gateway's WebSocket protocol under a host name its certificate does not name (an IP address, an
alias, or a name a proxy forwards), so a server that checked the name would refuse it, and a client that skipped its
own check could be sent to another server unnoticed. Threat model: row T13.

Status: proposed

Covers:
- `req~open-sessions-with-the-clients-own-login~1`

Needs: dsn

`thrt~a-reused-idempotency-key-reveals-another-transaction~1`

A client that sends an asynchronous transaction under an idempotency key another client used, by chance or by guessing,
would be answered as a resend with the other transaction's ID, and its own change would be lost silently. Found by a
client library's handoff (2026-12-17).

Status: proposed

Covers:
- `req~write-asynchronously-into-a-buffered-schema~1`

Needs: dsn

`thrt~another-client-fences-a-producer~1`

A client that names another client's producer, with a higher epoch or the next sequence numbers, could fence that
producer or make it skip writes. Found in the planning of GH-96 (2026-12-18).

Status: proposed

Covers:
- `req~order-asynchronous-writes-of-a-producer~1`

Needs: dsn

`thrt~a-preview-shows-more-than-the-write-would~1`

A client sends writes into an exclusive replicable virtual schema with the marker `/* sgc: preview */` to learn what
the write itself would not tell it: whether another login may write a table, or another session's values and
settings. Found in the planning of GH-106 (2026-12-22).

Status: proposed

Covers:
- `req~keep-replicated-writes-the-same-on-every-database~1`

Needs: dsn

## Required Controls

* a password client changes only the host, the trusted CA, and `channel_binding=disable`, because the gateway presents a
  certificate of its own by default; the drivers' defaults, `channel_binding=require` included, stay only where an
  installation presents the database's own certificate, and the gateway warns that it then holds the database's key
  (ADR-161, ADR-182)
* answer every refusal with an error code and a mitigation, never with data the caller may not see

## Mitigations

| Threat | Decisions |
|---|---|
| `thrt~channel-binding-is-downgraded~1` | ADR-161 `dsn~database-certificate-at-the-gateway~1` |
| `thrt~a-web-page-opens-the-gateways-websocket~1` | ADR-185 `dsn~websocket-handshake-refuses-browser-origins~1` |
| `thrt~a-client-names-a-host-outside-the-gateways-certificate~1` | ADR-192 `dsn~websocket-connector-serves-any-host-name~1` |
| `thrt~a-preview-shows-more-than-the-write-would~1` | ADR-214 `dsn~provider-rewrites-writes-into-typed-slots~1`: a preview passes every check the write passes and is refused the same way, and it shows only the client's own login, schema, and settings; ADR-154 `dsn~exclusive-replicable-virtual-schemas~1`: the gateway answers only whether the client's own login may write the table |
| `thrt~another-client-fences-a-producer~1` | ADR-149 `dsn~buffered-asynchronous-writes~1`: a producer session belongs to the role that writes, so another role names another producer; the refusals name only the producer and the expected number; the group keeps at most 100,000 sessions |
| `thrt~a-reused-idempotency-key-reveals-another-transaction~1` | ADR-149 `dsn~buffered-asynchronous-writes~1`: the digest covers the role, the refusal (`E-SGC-131`) names the key only, and `SHOW GATEWAY OUTCOME` answers a key only to the role that wrote it, and a transaction ID only to a role that may use its schema |

## Residual Risk and Open Threats

* Open: the REST API's input validation and scanning (`build-the-rest-api-foundation-with-problem-details`, OWASP ZAP baseline).
