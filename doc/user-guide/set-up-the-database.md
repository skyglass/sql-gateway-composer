# Set Up the Database

The DBA provides every database identity: roles, logins, grants, the schemas of the clients, and the OpenID subject
mapping (ADR-59). The gateway creates no role and no grant, changes no server setting, and runs no migration on a
client's schema; it needs no superuser. It creates no schema either: a schema needs no declaration, and the gateway
passes every schema the DBA created through to its reference (see
[Schemas need no declaration](README.md#schemas-need-no-declaration)).

The blocks below are exactly what the project's own tests run: every integration test, Cucumber scenario, and
end-to-end scenario applies them through `FreshDatabaseSetup`, as a DBA without superuser, with names of its own. A
placeholder `${NAME}` is a name you choose.

## The DBA

A managed PostgreSQL gives you an administrator that is not a superuser, such as the master user of Amazon RDS. On a
self-hosted PostgreSQL, create one like it once, as the superuser:

<!-- fresh-database-setup:dba -->
```sql
CREATE ROLE ${DBA} LOGIN PASSWORD '${PASSWORD}' CREATEROLE;
ALTER ROLE ${DBA} SET createrole_self_grant = 'set, inherit';
GRANT CREATE, TEMPORARY ON DATABASE ${DATABASE} TO ${DBA} WITH GRANT OPTION;
GRANT USAGE, CREATE ON SCHEMA public TO ${DBA} WITH GRANT OPTION
```

`createrole_self_grant` lets the DBA act as the roles it creates, for example to drop what they own.

On each further database of the server that the DBA prepares, such as a subscriber of an exclusive replicable virtual
schema, as the superuser:

<!-- fresh-database-setup:dba-database -->
```sql
GRANT CREATE, TEMPORARY ON DATABASE ${DATABASE} TO ${DBA} WITH GRANT OPTION
```

## The gateway's own user

The gateway logs into its configuration database with a user of its own, which owns only the configuration schema:

<!-- fresh-database-setup:gateway-user -->
```sql
CREATE ROLE ${GATEWAY_USER} LOGIN PASSWORD '${PASSWORD}';
CREATE SCHEMA ${CONFIGURATION_SCHEMA} AUTHORIZATION ${GATEWAY_USER}
```

Rotate its password in the database first, then in the secret store; open connections keep working (see
[Secrets](README.md#secrets)):

<!-- fresh-database-setup:rotate-password -->
```sql
ALTER ROLE ${ROLE} PASSWORD '${PASSWORD}'
```

## The gateway's catalog login

The gateway checks a write of a buffered schema against the structures of its reference database before it buffers it
(see [Checks of buffered writes](README.md#checks-of-buffered-writes)). It reads them from PostgreSQL's catalog with a
login of each reference that may connect and holds no right on any row: PostgreSQL's catalog is readable by every role,
and a client's table is not.

<!-- fresh-database-setup:catalog-login -->
```sql
CREATE ROLE ${ROLE} LOGIN PASSWORD '${PASSWORD}';
GRANT CONNECT ON DATABASE ${DATABASE} TO ${ROLE}
```

Configure it as `sgc.gateway.references.<name>.catalog-user` and, as a secret reference,
`sgc.gateway.references.<name>.catalog-password`.

## The gateway's apply login

The gateway applies the asynchronous writes it buffered with a login of each reference of its own, which acts for no
one: it is no member of a client's role and uses no `SET ROLE`. The DBA lets it connect:

<!-- fresh-database-setup:apply-login -->
```sql
CREATE ROLE ${ROLE} LOGIN PASSWORD '${PASSWORD}';
GRANT CONNECT ON DATABASE ${DATABASE} TO ${ROLE}
```

and grants it the writes of each schema that takes asynchronous writes; without them, the gateway refuses an
asynchronous write to the schema, like a missing privilege:

<!-- fresh-database-setup:apply-login-grants -->
```sql
GRANT USAGE ON SCHEMA ${SCHEMA} TO ${ROLE};
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA ${SCHEMA} TO ${ROLE}
```

It keeps its applied position, the fence of the leader's term, and the dead letters in tables of a schema of its own,
`sgc_apply` by default (`sgc.gateway.buffer.apply.schema`), which it creates at its first apply; the DBA creates the
schema for it on each database it applies to, also on each subscriber of an exclusive replicable virtual schema:

<!-- fresh-database-setup:apply-schema -->
```sql
CREATE SCHEMA ${APPLY_SCHEMA} AUTHORIZATION ${ROLE}
```

Configure it as `sgc.gateway.references.<name>.apply-user` and, as a secret reference,
`sgc.gateway.references.<name>.apply-password`.

The results of long reads ([Run long reads](run-long-reads.md)) live in a schema the apply login owns,
`sgc_results` by default (`sgc.gateway.async-queries.results-schema`): each result is a table of the client's own
login, which only that login reads, and the apply login, as the schema's owner, drops it when it expires without
reading it:

<!-- fresh-database-setup:long-read-results -->
```sql
CREATE SCHEMA ${RESULTS_SCHEMA} AUTHORIZATION ${ROLE}
```

A client that submits long reads may create its results there:

<!-- fresh-database-setup:client-long-reads -->
```sql
GRANT USAGE, CREATE ON SCHEMA ${RESULTS_SCHEMA} TO ${ROLE}
```

## Each client's login

A client that logs in with a database password:

<!-- fresh-database-setup:client-login-with-password -->
```sql
CREATE ROLE ${ROLE} LOGIN PASSWORD '${PASSWORD}'
```

A client that logs in with its OpenID token gets a role without a password, and the lines of `pg_hba.conf` and
`pg_ident.conf` of [Log in with an OpenID token](log-in-with-an-openid-token.md#the-dbas-setup):

<!-- fresh-database-setup:client-login-with-token -->
```sql
CREATE ROLE ${ROLE} LOGIN
```

No gateway user is a member of a client's role. The DBA is: PostgreSQL makes the role that creates a role its member
with `ADMIN OPTION`.

## Each client's schema and grants

A schema the DBA owns:

<!-- fresh-database-setup:client-schema -->
```sql
CREATE SCHEMA ${SCHEMA}
```

A schema the client owns:

<!-- fresh-database-setup:client-owned-schema -->
```sql
CREATE SCHEMA ${SCHEMA} AUTHORIZATION ${ROLE}
```

A client that reads and writes the rows of a schema, also of the tables the DBA creates later:

<!-- fresh-database-setup:client-writes -->
```sql
GRANT USAGE ON SCHEMA ${SCHEMA} TO ${ROLE};
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA ${SCHEMA} TO ${ROLE};
GRANT USAGE ON ALL SEQUENCES IN SCHEMA ${SCHEMA} TO ${ROLE};
ALTER DEFAULT PRIVILEGES IN SCHEMA ${SCHEMA} GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ${ROLE};
ALTER DEFAULT PRIVILEGES IN SCHEMA ${SCHEMA} GRANT USAGE ON SEQUENCES TO ${ROLE}
```

A client that writes a table through a role it is a member of, such as a team's role; PostgreSQL and the gateway's
grant snapshot count the role's grants as the client's own:

<!-- fresh-database-setup:client-writes-through-a-role -->
```sql
CREATE ROLE ${GROUP} NOLOGIN;
GRANT ${GROUP} TO ${ROLE};
GRANT INSERT ON ${TABLE} TO ${GROUP}
```

A version guard: a trigger that refuses an update whose version does not follow the row's version, with SQLSTATE
`P0001`, under a transaction lock of the row's ID, so that an asynchronous update made from an outdated row becomes a dead letter instead of overwriting a newer
one; the client reads it with `SHOW GATEWAY OUTCOME` ([the user guide](README.md#the-outcome-of-an-asynchronous-transaction)):

<!-- fresh-database-setup:version-guard -->
```sql
CREATE OR REPLACE FUNCTION ${SCHEMA}.refuse_an_outdated_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  PERFORM pg_advisory_xact_lock(hashtextextended(TG_TABLE_SCHEMA || '.' || TG_TABLE_NAME || ':' || OLD.id, 0));
  IF NEW.version <> OLD.version + 1 THEN
    RAISE EXCEPTION 'the version % does not follow the version %', NEW.version, OLD.version;
  END IF;
  RETURN NEW;
END
$$;
CREATE OR REPLACE TRIGGER version_guard BEFORE UPDATE OF version ON ${TABLE}
  FOR EACH ROW EXECUTE FUNCTION ${SCHEMA}.refuse_an_outdated_version()
```

A client that inserts into one table only:

<!-- fresh-database-setup:client-inserts-into-table -->
```sql
GRANT INSERT ON ${TABLE} TO ${ROLE}
```

A client that may no longer insert into a table; its asynchronous inserts are refused with `E-SGC-122` once the
gateway's grant snapshot is refreshed (`sgc.gateway.authorization.snapshot-interval`):

<!-- fresh-database-setup:client-no-longer-inserts -->
```sql
REVOKE INSERT ON ${TABLE} FROM ${ROLE}
```

A client that only reads them:

<!-- fresh-database-setup:client-reads -->
```sql
GRANT USAGE ON SCHEMA ${SCHEMA} TO ${ROLE};
GRANT SELECT ON ALL TABLES IN SCHEMA ${SCHEMA} TO ${ROLE};
ALTER DEFAULT PRIVILEGES IN SCHEMA ${SCHEMA} GRANT SELECT ON TABLES TO ${ROLE}
```

A client that reads one table only:

<!-- fresh-database-setup:client-reads-table -->
```sql
GRANT SELECT ON ${TABLE} TO ${ROLE}
```

A client that may see a schema's objects, but reads nothing it was not granted:

<!-- fresh-database-setup:client-uses-schema -->
```sql
GRANT USAGE ON SCHEMA ${SCHEMA} TO ${ROLE}
```

A client that creates schemas of its own with `CREATE SCHEMA`:

<!-- fresh-database-setup:client-creates-schemas -->
```sql
GRANT CREATE ON DATABASE ${DATABASE} TO ${ROLE}
```

A client that creates tables in the schema `public`:

<!-- fresh-database-setup:client-creates-in-public -->
```sql
GRANT USAGE, CREATE ON SCHEMA public TO ${ROLE}
```

A client that uses temporary tables:

<!-- fresh-database-setup:client-temporary-tables -->
```sql
GRANT TEMPORARY ON DATABASE ${DATABASE} TO ${ROLE}
```

## An exclusive replicable virtual schema

An exclusive replicable virtual schema is written only by the gateway's apply login
([Declare an exclusive replicable virtual schema](README.md#declare-an-exclusive-replicable-virtual-schema)). On every
database it names, the DBA creates an owner role whose only member with its privileges is the apply login, and makes
the declarer a member without them. A DBA who creates roles is a member of them only to administer them, so it takes
the owner role's `SET` for the setup and gives it back afterwards (DB-18 of the database issues).

Once per server, the owner role, its apply login, and the DBA's own `SET` for the setup:

<!-- fresh-database-setup:exclusive-schema-owner -->
```sql
SET createrole_self_grant = '';
CREATE ROLE ${OWNER} NOLOGIN;
GRANT ${OWNER} TO ${APPLY_ROLE} WITH INHERIT TRUE, SET TRUE;
GRANT ${OWNER} TO ${DBA} WITH INHERIT FALSE, SET TRUE
```

On each database, the empty schema, owned by the role, which the DBA and the readers may use and read:

<!-- fresh-database-setup:exclusive-schema -->
```sql
CREATE SCHEMA ${SCHEMA} AUTHORIZATION ${OWNER};
SET ROLE ${OWNER};
GRANT USAGE ON SCHEMA ${SCHEMA} TO ${DBA}, ${READER};
ALTER DEFAULT PRIVILEGES IN SCHEMA ${SCHEMA} GRANT SELECT ON TABLES TO ${READER};
RESET ROLE
```

A further declarer, such as a second DBA, becomes a member the same way, without the role's privileges; a member that
may `SET` the role can write the schema, so the gateway refuses the declaration or turns the database `deviating`:

<!-- fresh-database-setup:exclusive-schema-member -->
```sql
GRANT ${OWNER} TO ${ROLE} WITH INHERIT FALSE, SET ${SET}
```

Then, once per server, the DBA gives the role's `SET` back. It stays a member that may declare the schema, and can no
longer write it:

<!-- fresh-database-setup:exclusive-schema-declarer -->
```sql
REVOKE SET OPTION FOR ${OWNER} FROM ${DBA}
```

A later grant on the schema or its tables, such as `SELECT` for a new reader, needs the role's `SET` again for the
grant. A write privilege granted this way, such as `CREATE` on the schema or `UPDATE` on its tables, lets another
login write the schema:

<!-- fresh-database-setup:exclusive-schema-grant -->
```sql
GRANT ${OWNER} TO ${DBA} WITH INHERIT FALSE, SET TRUE;
SET ROLE ${OWNER};
GRANT ${PRIVILEGES} ON ${OBJECTS} TO ${ROLE};
RESET ROLE;
REVOKE SET OPTION FOR ${OWNER} FROM ${DBA}
```

A client writes the schema only through the gateway (ADR-154): the DBA grants the writes of a table to a role without
login, and makes the client a member of it without the role's privileges, so the client cannot write the table
directly and the gateway is no member of the client's role. Once per server, as the DBA:

<!-- fresh-database-setup:exclusive-schema-writer -->
```sql
SET createrole_self_grant = '';
CREATE ROLE ${WRITER} NOLOGIN;
GRANT ${WRITER} TO ${ROLE} WITH INHERIT FALSE, SET FALSE
```

and on each database the role's privileges, with the block `exclusive-schema-grant` below, such as `INSERT, UPDATE` on
`TABLE bank.transfers` for `bank_writer`. The gateway asks the reference before each write whether the client is such
a member of a role that holds every privilege the write needs, and refuses any other write with `42501` and
`E-SGC-166`.

The DBA declares the schema through the gateway afterwards. The gateway refuses the declaration while any other login
may write the schema, also through a role it may `SET`, and turns a database `deviating` when one may later. A login
that may act as the apply login itself, such as a DBA who created it with `createrole_self_grant`, holds the gateway's
own power and is not counted: keep that right with the people who operate the gateway.

## Managed PostgreSQL

The gateway needs no superuser, no `ALTER SYSTEM`, no access to the server's files, and no server key
(`constr~managed-postgresql-supported~1`). The DBA sets the server's settings through the provider:

| Provider | Administrator | Server settings | Logical replication, for replicable schemas |
|---|---|---|---|
| Amazon RDS and Aurora | the master user (`rds_superuser`) | the DB parameter group | `rds.logical_replication = 1`, and the role `rds_replication` |
| Google Cloud SQL | the `postgres` user (`cloudsqlsuperuser`) | database flags | `cloudsql.logical_decoding = on`, and `ALTER ROLE ... WITH REPLICATION` |
| Azure Database for PostgreSQL | the administrator (`azure_pg_admin`) | server parameters | `wal_level = logical`, and `ALTER ROLE ... WITH REPLICATION` |
| Self-hosted | the DBA above | `postgresql.conf` | `wal_level = logical`, and `ALTER ROLE ... WITH REPLICATION` |

### Capture a schema's changes

A captured replicable schema reads its reference's changes from PostgreSQL's write-ahead log, and an exclusive
replicable virtual schema watches each of its databases for writes made past the gateway. Both need, once per
database (`doc/experiments/change-visibility.md`):

* logical decoding as in the table above, and `max_slot_wal_keep_size` set, for example to `10GB`, so that a stopped
  gateway cannot fill the disk; a capture lost past it needs a new baseline;
* a capture login of the gateway's own with `REPLICATION` and no other right;
* the schema's publication, which only an administrator may create:
  `CREATE PUBLICATION <capture> FOR TABLES IN SCHEMA <schema>`;
* a primary key or a replica identity on every table of the schema: PostgreSQL refuses updates and deletes of a
  published table without one.

The gateway checks all four before it starts a capture and names each missing one with its error code (`E-PG-13` to
`E-PG-17`) and what to do.

Token logins need PostgreSQL 18 with an OpenID validator module; a managed service offers them only where it lets you
load a validator (see [Log in with an OpenID token](log-in-with-an-openid-token.md)).
