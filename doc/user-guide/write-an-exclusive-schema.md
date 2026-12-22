# Write an Exclusive Schema

An exclusive replicable virtual schema holds the same rows on every database it is declared on (ADR-154). So the
gateway decides, once and when it accepts a write, every value that would differ per database, and refuses a write it
cannot keep the same (ADR-214). A write marked `/* sgc: async */` goes into the schema's transaction log and is
answered once the log holds it; the gateway then applies the log to every database of the schema, each at its own
pace, so a database that was down catches up when it is back. Until the gateway answers a write from its outcome
(`commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`), a write without the marker, and a structure
change, are still refused with `E-SGC-20`, and an asynchronous write with a `deadline` with `E-SGC-168` (`0A000`),
since each database would decide the deadline at its own apply; a preview already shows how the gateway takes a
write.

## Who may write

A client writes the schema only through the gateway, as a member, without the role's privileges, of a role that holds
the write's privileges on the table, such as `bank_writer` with `INSERT` and `UPDATE` on `bank.transfers`
([Set up the database](set-up-the-database.md#an-exclusive-replicable-virtual-schema)). Any other write is refused with
`42501` and `E-SGC-166`, and with `08001` and `E-SGC-167` while the gateway cannot ask the database.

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