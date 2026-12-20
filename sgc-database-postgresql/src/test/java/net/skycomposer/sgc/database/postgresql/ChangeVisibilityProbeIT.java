package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * Which changes of a PostgreSQL table the gateway can see, also those made directly on the database and not through
 * the gateway (backlog 013.5, {@code doc/experiments/change-visibility.md}): logical decoding with {@code pgoutput} and a
 * publication of one schema, replication origins that mark the gateway's own commits, the commit times of rows, event
 * triggers for DDL, and the rights and cost of a replication slot. It runs on the shared test database, which starts
 * with {@code wal_level=logical}, {@code track_commit_timestamp=on}, and {@code max_slot_wal_keep_size=1GB}; each test
 * has its own schema, publication, and slot, and drops them. A lost slot needs a server of its own
 * ({@code SlotRetentionProbeIT}).
 */
class ChangeVisibilityProbeIT {
    private static final Instant POSTGRES_EPOCH = Instant.parse("2000-01-01T00:00:00Z");

    private final String name = "probe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            .toLowerCase(Locale.ROOT);
    private Connection superuser;
    private Connection dba;

    @BeforeEach
    void schemaPublicationAndSlotOfItsOwn() throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        this.superuser = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword());
        this.dba = SharedTestDatabase.asDba();
        execute(this.dba, "CREATE SCHEMA " + this.name, "CREATE TABLE " + this.name
                + ".account (id integer PRIMARY KEY, balance numeric NOT NULL)");
        execute(this.superuser, "CREATE PUBLICATION " + this.name + " FOR TABLES IN SCHEMA " + this.name);
        query(this.superuser, "SELECT pg_create_logical_replication_slot('" + this.name + "', 'pgoutput')");
    }

    @AfterEach
    void dropEverything() throws SQLException {
        query(this.superuser, "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name = '"
                + this.name + "'");
        execute(this.superuser, "DROP EVENT TRIGGER IF EXISTS " + this.name, "DROP PUBLICATION IF EXISTS " + this.name,
                "DROP SCHEMA " + this.name + " CASCADE");
        query(this.superuser, "SELECT pg_replication_origin_drop(roname) FROM pg_replication_origin WHERE roname = '"
                + this.name + "'");
        this.dba.close();
        this.superuser.close();
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void decodingReportsEveryKindOfRowChangeWithItsCommitTime() throws Exception {
        final Instant before = Instant.now().minusSeconds(5);
        execute(this.dba, "INSERT INTO " + this.name + ".account VALUES (1, 100), (2, 200)",
                "UPDATE " + this.name + ".account SET balance = 150 WHERE id = 1",
                "DELETE FROM " + this.name + ".account WHERE id = 2");
        this.dba.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY " + this.name + ".account FROM STDIN",
                new StringReader("3\t300\n4\t400\n"));
        execute(this.dba, "TRUNCATE " + this.name + ".account");

        final List<Message> messages = changes("any");
        assertThat(kinds(messages)).containsSubsequence("I", "I", "U", "D", "I", "I", "T");
        final List<Instant> commits = messages.stream().filter(m -> m.kind().equals("B")).map(Message::commitTime)
                .toList();
        assertThat(commits).hasSize(5).allSatisfy(time -> assertThat(time).isBetween(before, Instant.now()));
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void decodingNamesNoRoleAndMissesDdlSequencesAndLargeObjects() throws Exception {
        execute(this.dba, "INSERT INTO " + this.name + ".account VALUES (1, 100)");
        execute(this.superuser, "ALTER TABLE " + this.name + ".account ADD COLUMN note text", "CREATE SEQUENCE "
                + this.name + ".numbers", "SELECT nextval('" + this.name + ".numbers')");
        final String largeObject = single(this.superuser, "SELECT lo_create(0)::text");

        final List<Message> messages = changes("any");
        assertThat(kinds(messages)).containsExactly("B", "R", "I", "C");
        assertThat(messages).noneMatch(m -> new String(m.data(), StandardCharsets.UTF_8)
                .contains(SharedTestDatabase.DBA));
        query(this.superuser, "SELECT lo_unlink(" + largeObject + ")");
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aReplicationOriginMarksTheGatewaysOwnCommitsSoDecodingCanLeaveThemOut() throws Exception {
        assertThat(catchThrowableOfType(SQLException.class, () -> query(this.dba,
                "SELECT pg_replication_origin_create('" + this.name + "')")).getSQLState()).isEqualTo("42501");
        query(this.superuser, "SELECT pg_replication_origin_create('" + this.name + "')");
        query(this.superuser, "SELECT pg_replication_origin_session_setup('" + this.name + "')");
        execute(this.superuser, "INSERT INTO " + this.name + ".account VALUES (1, 100)");
        query(this.superuser, "SELECT pg_replication_origin_session_reset()");
        execute(this.dba, "INSERT INTO " + this.name + ".account VALUES (2, 200)");

        final List<Message> all = changes("any");
        assertThat(kinds(all)).containsExactly("B", "O", "R", "I", "C", "B", "I", "C");
        assertThat(all.get(1).originName()).isEqualTo(this.name);
        assertThat(kinds(changes("none"))).containsExactly("B", "R", "I", "C");
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void theCommitTimesOfRowsMissADeleteAndATruncateButTheTablesFileShowsATruncate() throws Exception {
        execute(this.dba, "INSERT INTO " + this.name + ".account VALUES (1, 100), (2, 200)");
        final String afterInsert = newestCommit();
        final String file = single(this.superuser, "SELECT relfilenode::text FROM pg_class WHERE oid = '" + this.name
                + ".account'::regclass");
        execute(this.dba, "DELETE FROM " + this.name + ".account WHERE id = 2");
        assertThat(newestCommit()).as("a DELETE leaves the newest commit time of the remaining rows").isEqualTo(
                afterInsert);
        execute(this.dba, "UPDATE " + this.name + ".account SET balance = 150 WHERE id = 1");
        assertThat(newestCommit()).isNotEqualTo(afterInsert);
        execute(this.dba, "TRUNCATE " + this.name + ".account");
        assertThat(newestCommit()).isNull();
        assertThat(single(this.superuser, "SELECT relfilenode::text FROM pg_class WHERE oid = '" + this.name
                + ".account'::regclass")).isNotEqualTo(file);
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void onlyASuperuserCreatesAnEventTriggerWhichSeesTheDdlOfTheSchema() throws Exception {
        execute(this.superuser, "CREATE TABLE " + this.name + ".ddl_log (tag text, identity text)",
                "CREATE FUNCTION " + this.name + ".log_ddl() RETURNS event_trigger LANGUAGE plpgsql SECURITY DEFINER "
                        + "SET search_path = pg_catalog AS $$ BEGIN IF EXISTS (SELECT FROM pg_event_trigger_ddl_commands() "
                        + "WHERE schema_name = '" + this.name + "') THEN INSERT INTO " + this.name + ".ddl_log SELECT "
                        + "command_tag, object_identity FROM pg_event_trigger_ddl_commands() WHERE schema_name = '"
                        + this.name + "'; END IF; END $$");
        assertThat(catchThrowableOfType(SQLException.class, () -> execute(this.dba, "CREATE EVENT TRIGGER "
                + this.name + " ON ddl_command_end EXECUTE FUNCTION " + this.name + ".log_ddl()")).getSQLState())
                .isEqualTo("42501");
        execute(this.superuser, "CREATE EVENT TRIGGER " + this.name + " ON ddl_command_end EXECUTE FUNCTION "
                + this.name + ".log_ddl()");
        execute(this.superuser, "ALTER TABLE " + this.name + ".account ADD COLUMN note text");
        assertThat(single(this.superuser, "SELECT tag || ' ' || identity FROM " + this.name + ".ddl_log"))
                .isEqualTo("ALTER TABLE " + this.name + ".account");
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aSlotNeedsTheReplicationAttributeWhichTheDbaDoesNotHave() {
        assertThat(catchThrowableOfType(SQLException.class, () -> query(this.dba,
                "SELECT pg_create_logical_replication_slot('" + this.name + "_dba', 'pgoutput')")).getSQLState())
                .isEqualTo("42501");
    }

    private String newestCommit() throws SQLException {
        return single(this.superuser, "SELECT max(pg_xact_commit_timestamp(xmin))::text FROM " + this.name + ".account");
    }

    private List<Message> changes(final String origin) throws SQLException {
        final List<Message> messages = new ArrayList<>();
        try (PreparedStatement peek = this.superuser.prepareStatement("SELECT data FROM "
                + "pg_logical_slot_peek_binary_changes(?, NULL, NULL, 'proto_version', '1', 'publication_names', ?, "
                + "'origin', ?)")) {
            peek.setString(1, this.name);
            peek.setString(2, this.name);
            peek.setString(3, origin);
            try (ResultSet rows = peek.executeQuery()) {
                while (rows.next()) {
                    messages.add(new Message(rows.getBytes(1)));
                }
            }
        }
        return messages;
    }

    private static List<String> kinds(final List<Message> messages) {
        return messages.stream().map(Message::kind).toList();
    }

    private static void execute(final Connection connection, final String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static void query(final Connection connection, final String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet ignored = statement.executeQuery(sql)) {
            ignored.next();
        }
    }

    private static String single(final Connection connection, final String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }

    /** One message of {@code pgoutput}, protocol version 1: its kind is its first byte. */
    private record Message(byte[] data) {
        String kind() {
            return String.valueOf((char) this.data[0]);
        }

        /** @return the commit time of a Begin message: microseconds since 2000-01-01 after the final position */
        Instant commitTime() {
            final long micros = ByteBuffer.wrap(this.data, 9, 8).getLong();
            return POSTGRES_EPOCH.plus(Duration.ofNanos(micros * 1_000));
        }

        /** @return the origin's name of an Origin message, after its commit position */
        String originName() {
            return new String(this.data, 9, this.data.length - 10, StandardCharsets.UTF_8);
        }
    }
}
