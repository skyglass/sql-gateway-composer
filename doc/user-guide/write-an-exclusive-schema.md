# Write an Exclusive Schema

An exclusive replicable virtual schema holds the same rows on every database it is declared on (ADR-154). So the
gateway decides, once and when it accepts a write, every value that would differ per database, and refuses a write it
cannot keep the same (ADR-214). Every write goes into the schema's transaction log first. The gateway applies the log
to the reference database, and then to every other database of the schema, each at its own pace; the other databases
repeat what the reference decided, so a database that was down catches up when it is back and keeps the same rows.

## How a write is answered

| You send | You get |
|---|---|
| a write, as you would to PostgreSQL | the answer once the reference applied it: `INSERT 0 1`, or PostgreSQL's SQLSTATE with `E-SGC-170`, which names the transaction and no value, and no database keeps its rows |
| a write marked `/* sgc: async */` | the answer once the log holds it, with the transaction's ID; ask for its outcome by that ID |
| a write whose outcome is not there by its deadline and one more apply run | `40003` with `E-SGC-169`, which names the transaction: it may still be applied, so ask for its outcome before you send it again, or send it with an idempotency key |
| a write sent for a declaration that was dropped since | `55000` with `E-SGC-175`; send it again, and it goes into the log of the schema's current declaration |
| a write while the object storage does not answer | `08001` with the storage's error code and its mitigation; nothing is kept, so send it again once the storage answers |
| writes inside `BEGIN ... COMMIT` | each write is taken at once; at `COMMIT` they go into the log as one transaction, and `COMMIT` is answered from its outcome, or `ROLLBACK` with PostgreSQL's SQLSTATE and `E-SGC-170` |
| a structure change, such as `CREATE TABLE`, `ALTER TABLE`, or `DROP INDEX` | its command tag once the reference applied it; every database runs it as the schema's owner role, so the owner role owns what it creates |

A write may be applied until `sgc.gateway.journal.synchronous-timeout` (30 s, at most 10 min) after the gateway took it,
or until the `deadline` of an asynchronous write; past it, it is discarded on every database. A read inside
`BEGIN ... COMMIT` does not see the transaction's own writes yet, since they reach the database at `COMMIT`. A
transaction writes the schema through its log or other schemas straight to their database, not both (`0A000`,
`E-SGC-174`). A preview shows how the gateway takes a write.

## Who may write

A client writes the schema only through the gateway, as a member, without the role's privileges, of a role that holds
the write's privileges on the table, such as `bank_writer` with `INSERT` and `UPDATE` on `bank.transfers`
([Set up the database](set-up-the-database.md#an-exclusive-replicable-virtual-schema)). Any other write is refused with
`42501` and `E-SGC-166`, and with `08001` and `E-SGC-167` while the gateway cannot ask the database. A structure
change needs a login that is a member of the schema's owner role, as the DBA is; any other is refused with `42501`
and `E-SGC-172`, and with `08001` and `E-SGC-173` while the gateway cannot ask the database.

## Preview a write

Send the write with the leading marker `/* sgc: preview */`. The gateway neither runs nor keeps it, and answers one row:

```sql
/* sgc: preview */ INSERT INTO bank.transfers (id, booked_at, booked_by) VALUES (gen_random_uuid(), now(), current_user)
```

| route | refusal | rewritten_statement | pinned_values | session_settings |
|---|---|---|---|---|
| REPLICATE | | `INSERT INTO bank.transfers (id, booked_at, booked_by) VALUES ($1, $2, $3)` | `$1 gen_random_uuid(), $2 now(), $3 current_user = teller` | `DateStyle=ISO, MDY; IntervalStyle=postgres; TimeZone=UTC` |

A preview of a write the gateway would refuse is refused the same way. A preview of any other statement shows its route
and its refusal, if any, and its text unchanged.

## What the gateway pins

| You write | The gateway keeps |
|---|---|
| `now()`, `current_timestamp`, `transaction_timestamp()`, `statement_timestamp()` | one slot for all of them: the time it accepted the transaction |
| `random()`, `gen_random_uuid()`, `uuidv4()` in `INSERT ... VALUES` | a slot each, drawn once |
| `current_user`, `session_user`, `current_role` | your own login |
| `current_schema` | your session's schema |
| `TimeZone`, `DateStyle`, `IntervalStyle` | your session's values, with the write |

Functions whose result depends only on their arguments, such as `upper`, `round`, `coalesce`, or `to_char`, pass
unchanged.

## What the gateway refuses

Each refusal says what to write instead, is logged with its rule and the gateway's version, and is counted as
`sgc.intake.refused{check=<rule>}`.

| Code | SQLSTATE | You wrote | Write instead |
|---|---|---|---|
| `E-PG-18` | `0A000` | a drawn value in a write of selected rows, such as `INSERT ... SELECT gen_random_uuid()` or `UPDATE ... SET x = random()` | draw the values in the client, or write each row with `INSERT ... VALUES` |
| `E-PG-19` | `0A000` | `clock_timestamp()` or `timeofday()` | `now()` or `current_timestamp` |
| `E-PG-21` | `0A000` | `nextval('...')` | `gen_random_uuid()` for a generated key, or the value from the client |
| `E-PG-20` | `0A000` | any other function, such as `txid_current()`, `current_date`, or a function of your own schema | compute the value in the client |
| `E-SGC-164` | `0A000` | a read of a relation outside the schema | read it in the client and send the values |
| `E-SGC-165` | `0A000` | more than one write in one statement, or a write in a common table expression | one `INSERT`, `UPDATE`, `DELETE`, or `MERGE` per statement |