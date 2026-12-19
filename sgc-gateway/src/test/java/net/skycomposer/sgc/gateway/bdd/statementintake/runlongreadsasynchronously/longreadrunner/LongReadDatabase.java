package net.skycomposer.sgc.gateway.bdd.statementintake.runlongreadsasynchronously.longreadrunner;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.testsupport.DatabaseCollisions;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The DBA fixture of the long reads on the shared PostgreSQL, by the user guide's database setup: Rewind Bank's
 * transfers in a schema of the scenarios' own, the analyst who may read them and create results, the teller who may
 * create results but reads none of the analyst's, a role {@code reporting} the analyst may switch to, and a vault the
 * analyst may not read. The names are the scenarios' own, so no other test JVM meets them.
 */
final class LongReadDatabase {
    static final String SCHEMA = "long_reads_bank";
    static final String VAULT = "long_reads_vault";
    static final String ANALYST = "long_read_analyst";
    static final String TELLER = "long_read_teller";
    static final String REPORTING = "long_read_reporting";
    private final String password = UUID.randomUUID().toString();

    String password() {
        return this.password;
    }

    /** Creates the roles, the schemas, an empty table of transfers, and the grants. */
    void create() {
        drop();
        try {
            for (final String role : List.of(ANALYST, TELLER, REPORTING)) {
                SharedTestDatabase.applySetup("client-login-with-password", Map.of("ROLE", role, "PASSWORD",
                        this.password));
            }
            SharedTestDatabase.applySetup("client-schema", Map.of("SCHEMA", SCHEMA));
            SharedTestDatabase.applySetup("client-schema", Map.of("SCHEMA", VAULT));
            asTheDba("CREATE TABLE " + SCHEMA + ".transfer (id integer PRIMARY KEY, amount numeric NOT NULL)",
                    "CREATE TABLE " + VAULT + ".account (id integer PRIMARY KEY, secret text)",
                    "GRANT " + REPORTING + " TO " + ANALYST);
            SharedTestDatabase.applySetup("client-reads", Map.of("SCHEMA", SCHEMA, "ROLE", ANALYST));
            for (final String role : List.of(ANALYST, TELLER)) {
                SharedTestDatabase.applySetup("client-long-reads", Map.of("RESULTS_SCHEMA",
                        TestProtocolConnector.RESULTS_SCHEMA, "ROLE", role));
            }
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** @param rows how many transfers the table holds afterwards, numbered from 1, each of ten times its number */
    void fill(final int rows) {
        asTheDba("DELETE FROM " + SCHEMA + ".transfer", "INSERT INTO " + SCHEMA + ".transfer SELECT i, i * 10 FROM "
                + "generate_series(1, " + rows + ") i");
    }

    /** Drops the schemas, the roles with what they own, such as their results, and their long reads. */
    void drop() {
        try {
            SharedTestDatabase.dropSchemas(SCHEMA, VAULT);
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
        asTheDba("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename IN ('" + ANALYST + "', '"
                + TELLER + "')", dropRole(ANALYST), dropRole(TELLER), dropRole(REPORTING));
    }

    private static String dropRole(final String role) {
        return "DO $$ BEGIN IF EXISTS (SELECT FROM pg_roles WHERE rolname = '" + role + "') THEN DROP OWNED BY " + role
                + "; DROP ROLE " + role + "; END IF; END $$";
    }

    /**
     * @param role a role of the fixture
     * @return its connection directly to the shared PostgreSQL
     * @throws SQLException if the database refuses the login
     */
    Connection directly(final String role) throws SQLException {
        return DriverManager.getConnection(SharedTestDatabase.verifiedJdbcUrl(), login(role));
    }

    /**
     * @param role a role of the fixture
     * @return its user and password
     */
    Properties login(final String role) {
        final Properties login = new Properties();
        login.setProperty("user", role);
        login.setProperty("password", this.password);
        return login;
    }

    /**
     * @param sql a query
     * @return its rows as the DBA reads them, each value as text
     */
    static List<List<String>> asDba(final String sql) {
        try (Connection connection = SharedTestDatabase.asDba(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            return rows(rows);
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * @param rows a result
     * @return its rows, each value as text
     * @throws SQLException if reading fails
     */
    static List<List<String>> rows(final ResultSet rows) throws SQLException {
        final List<List<String>> read = new ArrayList<>();
        final int columns = rows.getMetaData().getColumnCount();
        while (rows.next()) {
            final List<String> row = new ArrayList<>();
            for (int column = 1; column <= columns; column++) {
                row.add(rows.getString(column));
            }
            read.add(row);
        }
        return read;
    }

    private static void asTheDba(final String... statements) {
        try (Connection connection = SharedTestDatabase.asDba()) {
            DatabaseCollisions.execute(connection, statements);
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
