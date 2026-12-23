package net.skycomposer.sgc.gateway.bdd.statementintake;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The DBA fixture of Rewind Bank's teller on the shared PostgreSQL container: its role with a password of the
 * scenario, and its schemas {@code accounts} and {@code transfers} with their grants; it drops them afterwards. Its
 * connections log in through the gateway or directly, as the teller.
 */
public final class TellerDatabase {
    /** The teller's role. */
    public static final String ROLE = "teller";
    /** The schemas the teller's scenarios create, which {@link #dropAll()} drops. */
    public static final java.util.Set<String> SCHEMAS = java.util.Set.of("accounts", "transfers", "reporting", "ledger",
            "vault");

    private final String password = UUID.randomUUID().toString();

    /** @return the teller's password of this scenario */
    public String password() {
        return this.password;
    }

    /** Creates the teller's role with its password, by the user guide's database setup. */
    public void createRole() {
        dropAll();
        setUp("client-login-with-password", Map.of("ROLE", ROLE, "PASSWORD", this.password));
    }

    /** Creates the schemas {@code accounts} and {@code transfers} with one table each, and the teller's grants. */
    public void createSchemas() {
        for (final String schema : List.of("accounts", "transfers")) {
            setUp("client-schema", Map.of("SCHEMA", schema));
        }
        asTheDba("CREATE TABLE accounts.account (id integer PRIMARY KEY, balance numeric NOT NULL DEFAULT 0)",
                "CREATE TABLE transfers.transfer (id integer PRIMARY KEY, amount numeric NOT NULL)");
        for (final String schema : List.of("accounts", "transfers")) {
            setUp("client-writes", Map.of("SCHEMA", schema, "ROLE", ROLE));
        }
    }

    /** Creates the schema {@code transfers} again, with its table and the teller's grants. */
    public void createTransfers() {
        setUp("client-schema", Map.of("SCHEMA", "transfers"));
        asTheDba("CREATE TABLE transfers.transfer (id integer PRIMARY KEY, amount numeric NOT NULL)");
        setUp("client-writes", Map.of("SCHEMA", "transfers", "ROLE", ROLE));
    }

    /**
     * Creates a schema the DBA owns, without tables.
     *
     * @param schema the schema
     * @param usable whether the teller gets USAGE on it
     */
    public void createSchema(final String schema, final boolean usable) {
        setUp("client-schema", Map.of("SCHEMA", schema));
        if (usable) {
            setUp("client-uses-schema", Map.of("SCHEMA", schema, "ROLE", ROLE));
        }
    }

    /** Creates the schema {@code accounts}, owned by the teller, without tables. */
    public void createOwnedSchema() {
        setUp("client-owned-schema", Map.of("SCHEMA", "accounts", "ROLE", ROLE));
    }

    /**
     * Creates a role that may use the teller's schema {@code accounts}, but neither owns nor administers it.
     *
     * @param role the role's name
     */
    public void createUser(final String role) {
        asTheDba("DROP ROLE IF EXISTS " + role);
        setUp("client-login-with-password", Map.of("ROLE", role, "PASSWORD", this.password));
        setUp("client-uses-schema", Map.of("SCHEMA", "accounts", "ROLE", role));
    }

    /** Lets the teller create schemas in the shared container's database. */
    public void grantCreate() {
        setUp("client-creates-schemas", Map.of("ROLE", ROLE));
    }

    /**
     * @param schema a schema
     * @return the schema's owner, or empty when it does not exist
     */
    public Optional<String> owner(final String schema) {
        try (Connection connection = SharedTestDatabase.asDba(); PreparedStatement query = connection.prepareStatement(
                "SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = ?")) {
            query.setString(1, schema);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * @param table a table of the teller's schemas
     * @param rows  how many rows it holds afterwards, numbered from 1
     */
    public void fill(final String table, final int rows) {
        asTheDba("DELETE FROM " + table, "INSERT INTO " + table + " (id) SELECT generate_series(1, " + rows + ")");
    }

    /**
     * @param database the database the login names, a reference's name
     * @param options  further URL options
     * @return the teller's connection through the gateway
     * @throws SQLException if the gateway or the database refuses the login
     */
    public Connection throughTheGateway(final String database, final String options) throws SQLException {
        return throughTheGateway(ROLE, database, options);
    }

    /**
     * @param role     the role that logs in, with the scenario's password
     * @param database the database the login names, a reference's name
     * @param options  further URL options
     * @return the role's connection through the gateway
     * @throws SQLException if the gateway or the database refuses the login
     */
    public Connection throughTheGateway(final String role, final String database, final String options)
            throws SQLException {
        return DriverManager.getConnection(TestProtocolConnector.jdbcUrl(database, options), login(role,
                this.password));
    }

    /**
     * @param port      the port of a protocol instance of the scenario's own
     * @param database  the database the login names, a reference's name
     * @param roots     the PEM file of the roots the client trusts
     * @param options   further URL options, such as {@code &channelBinding=disable}
     * @return the teller's connection through that instance
     * @throws SQLException if the instance or the database refuses the login
     */
    public Connection throughPort(final int port, final String database, final java.nio.file.Path roots,
            final String options) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://localhost:" + port + "/" + database
                + "?sslmode=verify-full&sslrootcert=" + roots + options, login(ROLE, this.password));
    }

    /**
     * @param port     the port of a protocol instance of the scenario's own
     * @param database the database the login names, a reference's name
     * @return the teller's connection through that instance
     * @throws SQLException if the instance or the database refuses the login
     */
    public Connection throughPort(final int port, final String database) throws SQLException {
        return DriverManager.getConnection(TestProtocolConnector.jdbcUrl(port, database, ""), login(ROLE,
                this.password));
    }

    /**
     * Runs a statement through the gateway as the DBA, the shared container's superuser, such as a gateway statement
     * that declares a schema the DBA owns.
     *
     * @param database the database the login names, a reference's name
     * @param sql      the statement
     */
    public void throughTheGatewayAsDba(final String database, final String sql) {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        try (Connection connection = DriverManager.getConnection(TestProtocolConnector.jdbcUrl(database, ""),
                container.getUsername(), container.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * @return the teller's connection directly to the shared container
     * @throws SQLException if the database refuses the login
     */
    public Connection directly() throws SQLException {
        return DriverManager.getConnection(SharedTestDatabase.verifiedJdbcUrl(), login(ROLE, this.password));
    }

    /**
     * Creates a role that logs in with the scenario's password and holds no grants.
     *
     * @param role the role's name
     */
    public void createLoginRole(final String role) {
        asTheDba("DROP ROLE IF EXISTS " + role);
        setUp("client-login-with-password", Map.of("ROLE", role, "PASSWORD", this.password));
    }

    /** @param role a role that holds nothing, which is dropped */
    public void dropRole(final String role) {
        asTheDba("DROP ROLE IF EXISTS " + role);
    }

    /** Drops the teller's schemas and role. */
    public void dropAll() {
        try {
            SharedTestDatabase.dropSchemas(SCHEMAS.toArray(String[]::new));
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
        asTheDba("DROP ROLE IF EXISTS auditor",
                "DO $$ BEGIN IF EXISTS (SELECT FROM pg_roles WHERE rolname = '" + ROLE + "') THEN "
                        + "DROP OWNED BY " + ROLE + "; DROP ROLE " + ROLE + "; END IF; END $$");
    }

    /**
     * @param role     the role that logs in, with the scenario's password
     * @param port     the port of the gateway instance
     * @param database the database the login names, a reference's name
     * @return the role's connection through that instance
     * @throws SQLException if the gateway or the database refuses the login
     */
    public Connection throughTheGateway(final String role, final int port, final String database)
            throws SQLException {
        return DriverManager.getConnection(TestProtocolConnector.jdbcUrl(port, database, ""), login(role,
                this.password));
    }

    private static Properties login(final String role, final String password) {
        final Properties login = new Properties();
        login.setProperty("user", role);
        login.setProperty("password", password);
        return login;
    }

    // [itest -> dsn~dba-provides-identities~1]
    private static void setUp(final String part, final Map<String, String> values) {
        try {
            SharedTestDatabase.applySetup(part, values);
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** Runs statements as the DBA, who drops what it created: a privilege it granted is revoked only by it. */
    private static void asTheDba(final String... statements) {
        try (Connection connection = SharedTestDatabase.asDba(); Statement statement = connection.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

}
