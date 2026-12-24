package net.skycomposer.sgc.database.postgresql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;

/**
 * Reads a schema's committed transactions from PostgreSQL's write-ahead log by logical decoding (ADR-160, ADR-213): a
 * publication of the schema's tables and a logical replication slot of {@code pgoutput}, both named after the capture.
 * A read peeks at the slot, so that nothing is consumed before the gateway acknowledges it, and an acknowledgement
 * advances the slot ({@code doc/experiments/change-visibility.md}).
 */
final class PostgresqlNativeTransactionLogReader implements NativeTransactionLogReader {
    /** The SQLSTATE of an object that exists already, as when two instances start a capture at once. */
    private static final String DUPLICATE_OBJECT = "42710";
    private static final String SLOT_EXISTS = "SELECT 1 FROM pg_replication_slots WHERE slot_name = ?";
    private final PostgresqlLogApplier.Connector connector;

    PostgresqlNativeTransactionLogReader(final PostgresqlLogApplier.Connector connector) {
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
    }

    @Override
    public CaptureSession open(final ProviderEndpoint endpoint, final LoginCredentials captureLogin,
            final Capture capture) throws ProviderException {
        final PostgresqlLogApplier.Connected connected = this.connector.connect(endpoint, captureLogin);
        try {
            connected.connection().setAutoCommit(true);
            return new Session(connected, capture);
        } catch (final SQLException exception) {
            close(connected);
            throw JdbcProviderSession.refused(exception);
        }
    }

    private static void close(final PostgresqlLogApplier.Connected connected) {
        try {
            connected.connection().close();
        } catch (final SQLException _) {
            // the database closed it already
        } finally {
            connected.release().run();
        }
    }

    private static final class Session implements CaptureSession {
        private final PostgresqlLogApplier.Connected connected;
        private final Connection connection;
        private final Capture capture;

        Session(final PostgresqlLogApplier.Connected connected, final Capture capture) {
            this.connected = connected;
            this.connection = connected.connection();
            this.capture = capture;
        }

        // [impl -> dsn~change-capture-through-provider-parts~1]
        @Override
        public void start() throws ProviderException {
            try {
                if (!exists("SELECT 1 FROM pg_publication WHERE pubname = ?")) {
                    ignoringDuplicate("CREATE PUBLICATION " + quoted(this.capture.name()) + " FOR TABLES IN SCHEMA "
                            + quoted(this.capture.schema()));
                }
                if (!exists(SLOT_EXISTS)) {
                    ignoringDuplicate("SELECT pg_create_logical_replication_slot('" + this.capture.name()
                            + "', 'pgoutput')");
                }
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        // [impl -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
        @Override
        public List<CapturedTransaction> read(final int maxChanges) throws ProviderException {
            final PgoutputDecoder decoder = new PgoutputDecoder();
            try (PreparedStatement peek = this.connection.prepareStatement("SELECT data FROM "
                    + "pg_logical_slot_peek_binary_changes(?, NULL, ?, 'proto_version', '1', 'publication_names', ?)")) {
                peek.setString(1, this.capture.name());
                peek.setInt(2, Math.max(1, maxChanges));
                peek.setString(3, this.capture.name());
                try (ResultSet rows = peek.executeQuery()) {
                    while (rows.next()) {
                        decoder.accept(rows.getBytes(1));
                    }
                }
                return decoder.transactions();
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        @Override
        public void acknowledge(final String position) throws ProviderException {
            try (PreparedStatement advance = this.connection.prepareStatement(
                    "SELECT pg_replication_slot_advance(?, ?::pg_lsn)")) {
                advance.setString(1, this.capture.name());
                advance.setString(2, position);
                advance.executeQuery().close();
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        @Override
        public CaptureHealth health() throws ProviderException {
            try (PreparedStatement health = this.connection.prepareStatement("SELECT wal_status, "
                    + "COALESCE(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn), 0)::bigint FROM "
                    + "pg_replication_slots WHERE slot_name = ?")) {
                health.setString(1, this.capture.name());
                try (ResultSet row = health.executeQuery()) {
                    if (!row.next()) {
                        return new CaptureHealth(CaptureState.MISSING, 0);
                    }
                    return "lost".equals(row.getString(1)) ? new CaptureHealth(CaptureState.LOST, 0)
                            : new CaptureHealth(CaptureState.ACTIVE, row.getLong(2));
                }
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        // [impl -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
        @Override
        public String structure() throws ProviderException {
            try (PreparedStatement structure = this.connection.prepareStatement("SELECT md5(COALESCE(string_agg("
                    + "c.relname || '.' || a.attname || ':' || format_type(a.atttypid, a.atttypmod) || ':' || "
                    + "a.attnotnull || ':' || c.relreplident::text, ',' ORDER BY c.relname, a.attnum), '')) FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_attribute a ON a.attrelid = c.oid "
                    + "WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped")) {
                structure.setString(1, this.capture.schema());
                try (ResultSet row = structure.executeQuery()) {
                    row.next();
                    return row.getString(1);
                }
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        @Override
        public void stop() throws ProviderException {
            try (PreparedStatement drop = this.connection.prepareStatement("SELECT pg_drop_replication_slot(slot_name) "
                    + "FROM pg_replication_slots WHERE slot_name = ?"); Statement statement =
                            this.connection.createStatement()) {
                drop.setString(1, this.capture.name());
                drop.executeQuery().close();
                statement.execute(dropPublication(this.capture.name()));
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        }

        @Override
        public void close() {
            PostgresqlNativeTransactionLogReader.close(this.connected);
        }

        private boolean exists(final String query) throws SQLException {
            try (PreparedStatement exists = this.connection.prepareStatement(query)) {
                exists.setString(1, this.capture.name());
                try (ResultSet row = exists.executeQuery()) {
                    return row.next();
                }
            }
        }

        private void ignoringDuplicate(final String sql) throws SQLException {
            try (Statement statement = this.connection.createStatement()) {
                statement.execute(sql);
            } catch (final SQLException exception) {
                if (!DUPLICATE_OBJECT.equals(exception.getSQLState())) {
                    throw exception;
                }
            }
        }

        private static String dropPublication(final String name) {
            return "DROP PUBLICATION IF EXISTS " + quoted(name);
        }

        private static String quoted(final String identifier) {
            return '"' + identifier.replace("\"", "\"\"") + '"';
        }
    }
}
