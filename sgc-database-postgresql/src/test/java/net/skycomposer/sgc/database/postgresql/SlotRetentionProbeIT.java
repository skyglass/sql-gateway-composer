package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * What a logical replication slot nobody reads costs (DB-15, {@code doc/experiments/change-visibility.md}): it keeps
 * PostgreSQL's write-ahead log until {@code max_slot_wal_keep_size}, and past it the slot is lost. The bound is the
 * server's, so passing it would lose every slot of the shared test database: the probe starts a server of its own.
 */
@Tag("Slow")
class SlotRetentionProbeIT {

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aSlotNobodyReadsKeepsTheLogUntilMaxSlotWalKeepSizeThenItIsLost() throws SQLException {
        try (PostgreSQLContainer server = new PostgreSQLContainer(SharedTestDatabase.IMAGE).withCommand("postgres",
                "-c", "fsync=off", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=32MB")) {
            server.start();
            try (Connection connection = server.createConnection("")) {
                execute(connection, "CREATE TABLE account (id integer PRIMARY KEY, balance numeric NOT NULL)",
                        "CREATE PUBLICATION retention FOR TABLE account");
                assertThat(single(connection, "SELECT slot_name::text FROM pg_create_logical_replication_slot("
                        + "'retention', 'pgoutput')")).isEqualTo("retention");
                assertThat(single(connection, "SELECT wal_status || ' ' || (safe_wal_size IS NOT NULL) FROM "
                        + "pg_replication_slots")).isEqualTo("reserved true");
                for (int segment = 0; segment < 4; segment++) {
                    execute(connection, "INSERT INTO account VALUES (" + segment + ", 1)");
                    single(connection, "SELECT pg_switch_wal()::text");
                }
                execute(connection, "CHECKPOINT");

                assertThat(single(connection, "SELECT wal_status FROM pg_replication_slots")).isEqualTo("lost");
                assertThat(catchThrowableOfType(SQLException.class, () -> single(connection, "SELECT count(*)::text "
                        + "FROM pg_logical_slot_peek_binary_changes('retention', NULL, NULL, 'proto_version', '1', "
                        + "'publication_names', 'retention')")).getSQLState()).isEqualTo("55000");
            }
        }
    }

    private static void execute(final Connection connection, final String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String single(final Connection connection, final String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}
