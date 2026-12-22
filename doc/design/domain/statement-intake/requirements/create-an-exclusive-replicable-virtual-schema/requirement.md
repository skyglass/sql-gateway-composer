# Create an Exclusive Replicable Virtual Schema

`req~create-an-exclusive-replicable-virtual-schema~1`

The DBA must be able to declare an empty schema as an exclusive replicable virtual schema with one statement through
the gateway, `CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema> USING POSTGRESQL AT <reference> [, <subscriber> ...]`,
on the session's reference and its subscribers, and end the declaration with `DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA
<schema>`. The gateway never creates the schema (ADR-173): on every database it names, the schema exists, is empty, is
owned by a role whose only writer is that database's apply login, and the declarer is a member of that owner role; a
schema that is missing or that the declarer may not declare is refused with SQLSTATE `42501`, and a schema that holds
tables, a schema another login may write, an unknown or unreachable database, a schema already declared, and an option
of a later issue are refused with their own error code and mitigation, with nothing registered. Until the schema's
transaction log is written, every write and structure change of a client into the schema is refused, and reads pass.
`SHOW GATEWAY SCHEMAS` shows the schema's state on each database; a write grant that appears later sets that database
to `deviating` and turns readiness down, and a problem of the database's change capture is answered as a warning.

Status: proposed

Covers:
- `feat~statement-intake~1`

Needs: scn
