# Statement Intake Glossary

The ubiquitous language of the statement intake bounded context (naming: ADR-23). Actors and shared terms are in the [global glossary](../glossary.md).

| Term | Definition |
|---|---|
| Session | One client connection through the gateway, opened with the client's own login and forwarded to the reference database. |
| Reference database | The database that decides every transaction; the others are its subscribers. |
| Pass-through | Forwarding a statement unchanged to the reference database and its answer unchanged to the client. |
| Long read | A read a client submits with `sgc.submit_query` and fetches later by its query ID; it runs on a session of the client's own login, kept for it, while the client's connection may close. |
| Query ID | The identifier the gateway answers a long read's submission with; only the submitting login may follow or fetch it. |
| Own asynchronous writes | A session's asynchronous transactions whose apply it has not seen yet; a read or a synchronous statement on their schemas waits for them, so the session reads its own writes. |
| Wire protocol | The network protocol of a database, served by the gateway through the database plugin. |
| Neutral protocol | The gateway's own protocol: JSON messages over a WebSocket, the same for every database provider (ADR-152). |
| JDBC driver | The product's driver `sgc-jdbc` for `jdbc:sgc://` URLs: it speaks the neutral protocol, so the database's own driver is not needed on the client; an application that wants only the database's own behaviour keeps the database's own driver instead (ADR-153). |
| Conformance corpus | The statements and calls that run through the database's own driver on the database and through the JDBC driver on the gateway, whose answers must be the same. |
| Reconnect | The JDBC driver's new connection after its connection dropped or the gateway ended its session: only between statements and outside a transaction, to the next host of its URL or to the same address in front of the instances; a statement already sent is never sent again (ADR-195). |
| Token supplier | What an application gives the JDBC driver instead of a fixed access token: the driver asks it for a fresh token at every login, so it can reconnect after a token expired. |
| Protocol version | The version of the neutral protocol a client names at its login; the gateway serves the versions it lists. |
| Browser origin | The `Origin` header a browser sends with a web page's handshake; database drivers send none (ADR-185). |
| Result-set handle | The number by which a client of the neutral protocol fetches the rest of a result in chunks and closes it. |
| Connection pool | The bounded set of database connections of one login identity, reused between transactions. |
| Read-your-writes | The guarantee that a session's read sees its own earlier writes, kept by routing it only to a database that has applied them. |
| Event-sourcing message | A JSON document with an aggregate, its identity, the expected version, an idempotency key, and events, which the gateway translates into the dialect's SQL. |
| Published domain schema | A domain schema the gateway accepts messages for; its publication is an event of the gateway's configuration. |
| Schema configuration | How the gateway treats one schema: its mode and its reference database, a row of the configuration database until phase 3 (ADR-173). |
| Schema mode | `BUFFERED`, `REPLICABLE`, or `EXCLUSIVE_REPLICABLE`; a schema without a configuration is pass-through on the session's reference. `PASS_THROUGH` rows of an older release are ignored and removed at start (ADR-173). |
| Default reference | The reference database of every schema without a configuration (`sgc.gateway.default-reference`), and of a login whose `database` names no reference. In a client session, a schema without a configuration belongs to the session's reference. |
| Session schema | The schema a session's unqualified names belong to: the first schema of its `search_path`. |
| Statement analysis | What the database plugin's grammar finds in a statement: its kind (`READ`, `WRITE`, `DDL`, `SESSION`, or `UNRECOGNIZED`) and the relations it names (ADR-178). |
| Write mode marker | The block comment `/* sgc: async */` or `/* sgc: sync */` before the first word of a statement, in any letter case and spacing, which chooses its transaction's write mode; an asynchronous one may carry the idempotency key, `/* sgc: async key='pay-4711' */`. Any other comment is no marker, and a leading `sgc:` comment with another value is refused (`dom~write-mode-marker~1`). |
| Route | Where a statement goes: `PASS_THROUGH` to a reference, or `BUFFER` or `REPLICATE`, which are refused until their issues add the path (ADR-177). |
| Statement router | The domain service that decides one statement's route from its analysis and the configurations of the schemas it names. |
| Reference database | A database the gateway passes statements through to, configured as `sgc.gateway.references.<name>.url`; a login's `database` names it. |
| Database provider | Everything database-specific of the gateway for one database, in a jar beside the gateway: its sessions with the client's own login, and optionally its wire protocol, grammar, and dialect (ADR-151). A reference's address names it by its scheme, such as `postgresql://db:5432/bank`. |
| Provider discovery | What the gateway found where providers are installed: a provider, with its name and its jar, or one that cannot be loaded, with the reason. |
| Database provider catalog | The providers an instance found, which its readiness lists; an instance starts only when every provider loads, no two share a name, and every reference names an installed one. |
| Provider session | A client's session on a provider's database, opened with its own login; its errors are the database's, unchanged. |
| Client session | One client connection through the gateway, logged in with the client's own login on its reference database; the gateway keeps nothing of it beyond the connection. |
| Protocol connector | The gateway's port for the database's wire protocol (`sgc.gateway.protocol.port`), a connector of the instance's Jetty server whose sessions the database's plugin serves (ADR-57). |
| Connection opening | What a connection's first bytes on the protocol connector ask for, as the database's plugin reads them: an answer, the start of TLS, or the session itself (ADR-57). |
| Gateway statement | A statement of the gateway's own, recognized by its grammar and answered by the gateway in the database's protocol, never sent to the database: `SHOW GATEWAY SCHEMAS`, and the removed `CREATE GATEWAY SCHEMA` and `DROP GATEWAY SCHEMA`, which are refused (ADR-66, ADR-173). |
| Schema declaration | How the gateway treats one schema that needs it, a replicable declaration or a buffered registration, with who declared it and when; a row of `sgc_gateway_schema` until phase 3 (ADR-173). |
| Exclusive replicable virtual schema | A schema whose reference and subscribers follow its own transaction log, which only the gateway writes; declared with `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA` on an empty schema owned by a role whose only writer is each database's apply login (ADR-154, ADR-173; see the [global glossary](../glossary.md)). |
| Transaction log | The ordered, checksummed entries of a replicable schema in object storage (ADR-156); a declared exclusive replicable virtual schema refuses writes until its log is written. |
| Owner role | The role that owns an exclusive replicable virtual schema on a database; its only member with its privileges is the database's apply login, and the DBA who declares the schema is a member without them. |
| Database state | The state of a declared schema on one of its databases: `ready`, `unreachable`, or `deviating` (another login than the apply login may write the schema); shown by `SHOW GATEWAY SCHEMAS`, and anything but `ready` turns readiness down. |
| Listed schema | A schema declaration as `SHOW GATEWAY SCHEMAS` shows it to one client: only on the session's reference, only when the client's role may use the schema, and with its declarer only when that is the client. |
| Session facts | What the client's own session tells the gateway before it lists the declarations: its role, whether it is inside a transaction, and which of the listed schemas the role may use. |
| Session limit | The most protocol sessions one gateway instance takes (`sgc.gateway.protocol.max-sessions`); one more is refused with the database's answer to too many connections. |
| Drain | An instance's stop of protocol sessions before it shuts down: it takes no new session, ends idle sessions at once so that their clients reconnect to another instance, and lets a session in a transaction finish. |
| Drain timeout | How long a session in a transaction may still run after its instance starts to drain (`sgc.gateway.protocol.drain-timeout`). |
| Pinned value | A value of a write that would differ per database, decided once at intake and kept in a typed slot: the transaction's acceptance time for every clock function, a drawn number or UUID, a sequence value, or a session value (ADR-214). |
| Slot | The place of a pinned value in a rewritten write, `$n`; the transaction log fills it, so every database applies the same value. |
| Exclusive write | A write or structure change of an exclusive replicable virtual schema that the gateway commits to the schema's transaction log before any database sees it, answered from its outcome or, with `/* sgc: async */`, once the log holds it. |
| Preview | The answer to a write sent with `/* sgc: preview */`: its route, its refusal, its rewritten text, its pinned values, and the session's settings; nothing is run or kept. |
| Read boundary | The applied position of the database that answered a read, read in the read's own snapshot; the answer of the gateway's protocol names it as `readBoundary`, so a client sees which writes it includes. |
| Read floor | The lowest position a session's next read may come from: the greater of its last write's position and its last read boundary, so a session never sees time go backwards; a new session's floor starts at the reference's applied position, so it holds across a reconnect to another instance. |
| Accepted lag | The most lag, in transactions, a session accepts for its reads (`maxReadLagTransactions`); a read that no database serves within it waits for its position up to `sgc.gateway.intake.read-position-wait`, and is refused after it. |
