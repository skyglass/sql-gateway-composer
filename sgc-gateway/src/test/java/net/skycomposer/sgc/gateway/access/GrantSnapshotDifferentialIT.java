package net.skycomposer.sgc.gateway.access;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.SchemaGrants;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.StructureCatalog;
import net.skycomposer.sgc.gateway.access.domain.GrantRefusal;
import net.skycomposer.sgc.gateway.access.domain.GrantSnapshot;
import net.skycomposer.sgc.gateway.access.domain.GrantedWrite;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * Decides each write once from the grant snapshot that PostgreSQL's catalog gives, and once by PostgreSQL itself, as the
 * role, in a transaction that is rolled back; both must agree (ADR-146). The roles and grants are the user guide's
 * setup.
 */
class GrantSnapshotDifferentialIT {
    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final String schema = "grants_" + this.suffix;
    private final String password = UUID.randomUUID().toString();
    private final Map<String, String> roles = Map.of("writer", "writer_" + this.suffix, "inserter",
            "inserter_" + this.suffix, "member", "member_" + this.suffix, "stranger", "stranger_" + this.suffix);
    private final String group = "group_" + this.suffix;
    private final StructureCatalog catalog = ServiceLoader.load(DatabaseProvider.class).stream()
            .map(ServiceLoader.Provider::get).map(DatabaseProvider::structureCatalog).flatMap(Optional::stream)
            .findFirst().orElseThrow();

    @BeforeEach
    void theDbaGrantsAsTheUserGuideSays() throws SQLException {
        SharedTestDatabase.applySetup("client-schema", Map.of("SCHEMA", this.schema));
        asTheDba("CREATE TABLE " + this.schema + ".payment (id bigint PRIMARY KEY, amount numeric NOT NULL)",
                "CREATE TABLE " + this.schema + ".card (id bigserial PRIMARY KEY, amount numeric NOT NULL)");
        for (final String role : this.roles.values()) {
            SharedTestDatabase.applySetup("client-login-with-password", Map.of("ROLE", role, "PASSWORD",
                    this.password));
        }
        SharedTestDatabase.applySetup("client-writes", Map.of("SCHEMA", this.schema, "ROLE", role("writer")));
        SharedTestDatabase.applySetup("client-no-longer-inserts", Map.of("TABLE", this.schema + ".card", "ROLE",
                role("writer")));
        SharedTestDatabase.applySetup("client-uses-schema", Map.of("SCHEMA", this.schema, "ROLE", role("inserter")));
        for (final String table : List.of("payment", "card")) {
            SharedTestDatabase.applySetup("client-inserts-into-table", Map.of("TABLE", this.schema + "." + table,
                    "ROLE", role("inserter")));
        }
        SharedTestDatabase.applySetup("client-uses-schema", Map.of("SCHEMA", this.schema, "ROLE", role("member")));
        SharedTestDatabase.applySetup("client-writes-through-a-role", Map.of("GROUP", this.group, "ROLE",
                role("member"), "TABLE", this.schema + ".payment"));
    }

    @AfterEach
    void theDbaDropsThem() throws SQLException {
        SharedTestDatabase.dropSchemas(this.schema);
        for (final String role : this.roles.values()) {
            asTheDba("DROP OWNED BY " + role, "DROP ROLE " + role);
        }
        asTheDba("DROP ROLE " + this.group);
    }

    // [itest -> dsn~grant-snapshot-as-events~1]
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', textBlock = """
            writer   | INSERT | payment | id;amount |          | INSERT INTO %s.payment (id, amount) VALUES (1, 2)
            writer   | UPDATE | payment | amount    | id       | UPDATE %s.payment SET amount = 3 WHERE id = 1
            writer   | DELETE | payment |           | id       | DELETE FROM %s.payment WHERE id = 1
            writer   | INSERT | card    | amount    |          | INSERT INTO %s.card (amount) VALUES (2)
            inserter | INSERT | payment | id;amount |          | INSERT INTO %s.payment (id, amount) VALUES (1, 2)
            inserter | INSERT | card    | amount    |          | INSERT INTO %s.card (amount) VALUES (2)
            inserter | UPDATE | payment | amount    | id       | UPDATE %s.payment SET amount = 3 WHERE id = 1
            inserter | DELETE | payment |           |          | DELETE FROM %s.payment
            member   | INSERT | payment | id;amount |          | INSERT INTO %s.payment (id, amount) VALUES (1, 2)
            member   | INSERT | payment |           |          | INSERT INTO %s.payment VALUES (1, 2)
            stranger | INSERT | payment | id;amount |          | INSERT INTO %s.payment (id, amount) VALUES (1, 2)
            """)
    void theSnapshotDecidesEachWriteAsPostgresqlDoes(final String role, final GrantedWrite.Kind kind,
            final String table, final String written, final String read, final String sql) throws SQLException {
        final GrantedWrite write = new GrantedWrite(kind, this.schema, table, names(written), Set.copyOf(names(read)),
                false, false, Set.of());
        final Optional<String> snapshot = snapshot().refusal(SessionRole.of(role(role)), write, Instant.now(),
                Duration.ofMinutes(1)).map(GrantRefusal::sqlState);
        assertThat(snapshot).as("the snapshot's decision on %s", sql)
                .isEqualTo(postgresql(role(role), sql.formatted(this.schema)));
    }

    private GrantSnapshot snapshot() throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(); ProviderSession session = new JdbcProviderSession(dba)) {
            final SchemaGrants grants = this.catalog.grants(session, this.schema).orElseThrow();
            return new GrantSnapshot(grants, Instant.now());
        } catch (final net.skycomposer.sgc.database.spi.ProviderException exception) {
            throw new SQLException(exception);
        }
    }

    /** @return PostgreSQL's SQLSTATE for the write as the role, in a transaction it rolls back; empty when it ran */
    private Optional<String> postgresql(final String role, final String sql) throws SQLException {
        final Properties login = new Properties();
        login.setProperty("user", role);
        login.setProperty("password", this.password);
        try (Connection connection = DriverManager.getConnection(SharedTestDatabase.verifiedJdbcUrl(), login);
                Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                statement.execute(sql);
                return Optional.empty();
            } catch (final SQLException refused) {
                return Optional.of(refused.getSQLState());
            } finally {
                connection.rollback();
            }
        }
    }

    private String role(final String name) {
        return this.roles.get(name);
    }

    private static List<String> names(final String names) {
        return names == null ? List.of() : List.of(names.split(";"));
    }

    private static void asTheDba(final String... statements) throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }
}
