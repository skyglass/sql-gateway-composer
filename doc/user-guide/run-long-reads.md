# Run Long Reads

A report that reads for twenty minutes should not hold a connection open for twenty minutes. Submit it as a **long
read**: the gateway answers at once with a query ID, runs the read on the database with your own login, and keeps its
rows until you fetch them, from any gateway instance and on any later connection.

## Submit, follow, fetch

All four statements work on PostgreSQL's protocol and through `sgc-jdbc`; their values come back as text.

```sql
SELECT sgc.submit_query('SELECT account, sum(amount) FROM transfers.transfer GROUP BY account', 'year-end-2026');
--  query_id
-- --------------------------------------
--  6e736467-2d89-489f-a57b-b72094248126

SELECT * FROM sgc.query_status('6e736467-2d89-489f-a57b-b72094248126');
--  query_id | state     | submitted_at | started_at | ended_at | row_count | sqlstate | message
-- ----------+-----------+--------------+------------+----------+-----------+----------+---------
--  6e73...  | completed | 2026-12-19…  | 2026-12-19…| 2026-12-…| 1000      |          |

SELECT * FROM sgc.query_result('6e736467-2d89-489f-a57b-b72094248126') LIMIT 400 OFFSET 800;

SELECT sgc.cancel_query('6e736467-2d89-489f-a57b-b72094248126');
```

* **The key** (`'year-end-2026'`) makes a submission safe to resend: the same read with the same key answers the first
  submission's query ID and runs once. The same key with another read is refused (`E-SGC-143`).
* **The states:** `submitted`, `running`, `completed`, `failed`, `cancelled`, `expired`. A failed read
  carries the database's SQLSTATE and message, or the gateway's error code with what to do next.
* **Pages:** `LIMIT` and `OFFSET` page through the rows in the read's own order. A fetch drops nothing, so a page
  that got lost can be fetched again until the result expires.
* **Only you see your reads.** Another login gets the same refusal (`E-SGC-147`, SQLSTATE `42501`) whether the
  query ID exists or not.

## Your own login runs it

The read runs on a second session that the gateway opens with your login, so the database checks your grants exactly
as for a synchronous read, and a read of a table you may not read fails with the database's own refusal. The gateway
can keep your login for that session when you logged in

* with a token, through PostgreSQL's protocol or `sgc-jdbc`, and the token outlives the statement timeout, or
* with a password through `sgc-jdbc`.

A password login relayed over PostgreSQL's protocol is checked by the database itself, so the gateway never holds it:
such a submission is refused (`E-SGC-149`) with the advice to log in with a token or through `sgc-jdbc`. A token
that expires before the statement timeout would end the read is refused too (`E-SGC-150`). After `SET ROLE` in your
session, a submission is refused (`E-SGC-142`); run `RESET ROLE` first. Synchronous statements are not affected: the
database decides them as always.

## Settings

| Setting | Default | What it limits |
|---|---|---|
| `sgc.gateway.async-queries.max-running-per-client` | `4` | reads of one login that are submitted or running |
| `sgc.gateway.async-queries.max-result-size` | `1GB` | the size of one result; a larger read fails with `E-SGC-145` |
| `sgc.gateway.async-queries.statement-timeout` | `1h` | the run time of one read; a longer one fails with SQLSTATE `57014` |
| `sgc.gateway.async-queries.result-ttl` | `1h` | how long a result stays after its read ended, fetched or not |
| `sgc.gateway.async-queries.lease` | `10s` | how soon another instance reports the read of a stopped instance as failed (`E-SGC-144`) |
| `sgc.gateway.async-queries.expiry-interval` | `10s` | how often the leader drops expired results |
| `sgc.gateway.async-queries.results-schema` | `sgc_results` | the schema that holds the results |

A refusal over a limit names its setting.

## Watch them

Each instance measures the reads it ran:

* `sgc.gateway.long-read.ended`, tagged with `state` (`completed`, `failed`, `cancelled`): how reads end;
* `sgc.gateway.long-read.run-time`, tagged with `state`: how long they ran on the database;
* `sgc.gateway.long-read.result-size`: how large their results are, in bytes;
* `sgc.gateway.long-read.expired`: how many results expired.

```shell
curl http://gateway:8080/actuator/metrics/sgc.gateway.long-read.ended?tag=state:failed
```

## Where the results live

Each result is an unlogged table in the results schema, created by your login and dropped by the gateway's apply login
when it expires or you cancel the read. The DBA creates the schema once, owned by the apply login, and lets each client
that runs long reads create its tables there; see
[the long-read results](set-up-the-database.md) in the database setup. The apply login reads none of the results.
