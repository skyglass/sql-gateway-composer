package net.skycomposer.sgc.database.postgresql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.Capture;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Checks that PostgreSQL can capture a schema by logical decoding (ADR-212, ADR-213): {@code wal_level=logical}, a
 * capture login with {@code REPLICATION}, a bound on the log a slot keeps, the schema's publication or the right to
 * create it, and a key for every table, without which PostgreSQL refuses its updates and deletes once it is published
 * (DB-15, DB-17).
 */
final class PostgresqlCaptureReadiness implements CaptureReadiness {
    private final PostgresqlLogApplier.Connector connector;

    PostgresqlCaptureReadiness(final PostgresqlLogApplier.Connector connector) {
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
    }

    /**
     * What PostgreSQL answers about the capture.
     *
     * @param walLevel           the setting {@code wal_level}
     * @param maxSlotWalKeepSize the setting {@code max_slot_wal_keep_size}, {@code -1} for no bound
     * @param mayCapture         whether the capture login has {@code REPLICATION} or is a superuser
     * @param superuser          whether the capture login is a superuser, who may create the publication
     * @param publication        whether the capture's publication exists
     * @param tablesWithoutKey   the schema's tables without a primary key or a replica identity
     */
    record Facts(String walLevel, String maxSlotWalKeepSize, boolean mayCapture, boolean superuser,
            boolean publication, List<String> tablesWithoutKey) {
        /** Copies the tables. */
        Facts {
            tablesWithoutKey = List.copyOf(tablesWithoutKey);
        }
    }

    // [impl -> dsn~change-capture-through-provider-parts~1]
    @Override
    public List<CaptureProblem> check(final ProviderEndpoint endpoint, final LoginCredentials captureLogin,
            final Capture capture) throws ProviderException {
        final PostgresqlLogApplier.Connected connected = this.connector.connect(endpoint, captureLogin);
        try {
            return problems(facts(connected.connection(), capture), capture, captureLogin.user());
        } catch (final SQLException exception) {
            throw JdbcProviderSession.refused(exception);
        } finally {
            try {
                connected.connection().close();
            } catch (final SQLException _) {
                // the database closed it already
            }
            connected.release().run();
        }
    }

    private static Facts facts(final Connection connection, final Capture capture) throws SQLException {
        final List<String> tablesWithoutKey = new ArrayList<>();
        try (PreparedStatement tables = connection.prepareStatement("SELECT c.relname FROM pg_class c JOIN pg_namespace n "
                + "ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND (c.relreplident = 'n' "
                + "OR (c.relreplident = 'd' AND NOT EXISTS (SELECT FROM pg_index i WHERE i.indrelid = c.oid AND "
                + "i.indisprimary))) ORDER BY c.relname")) {
            tables.setString(1, capture.schema());
            try (ResultSet rows = tables.executeQuery()) {
                while (rows.next()) {
                    tablesWithoutKey.add(rows.getString(1));
                }
            }
        }
        try (PreparedStatement settings = connection.prepareStatement("SELECT current_setting('wal_level'), "
                + "current_setting('max_slot_wal_keep_size'), r.rolreplication OR r.rolsuper, r.rolsuper, EXISTS "
                + "(SELECT FROM pg_publication WHERE pubname = ?) FROM pg_roles r WHERE r.rolname = current_user")) {
            settings.setString(1, capture.name());
            try (ResultSet row = settings.executeQuery()) {
                row.next();
                return new Facts(row.getString(1), row.getString(2), row.getBoolean(3), row.getBoolean(4),
                        row.getBoolean(5), tablesWithoutKey);
            }
        }
    }

    /**
     * @param facts   what PostgreSQL answered
     * @param capture the schema and its capture
     * @param login   the capture login's name
     * @return every problem, in the order the DBA fixes them
     */
    // [impl -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    static List<CaptureProblem> problems(final Facts facts, final Capture capture, final String login) {
        final List<CaptureProblem> problems = new ArrayList<>();
        if (!"logical".equals(facts.walLevel())) {
            problems.add(new CaptureProblem(CaptureProblemKind.LOGICAL_DECODING_OFF, "wal_level", ErrorMessage
                    .error("E-PG-13").message("PostgreSQL writes no log a capture can read: wal_level is {{level}}.",
                            facts.walLevel())
                    .mitigation("Set wal_level to logical and restart PostgreSQL; a managed PostgreSQL has a setting "
                            + "of its own for logical decoding (user guide, 'Set up the database').")
                    .toString()));
        }
        if (!facts.mayCapture()) {
            problems.add(new CaptureProblem(CaptureProblemKind.NO_RIGHT_TO_CAPTURE, login, ErrorMessage
                    .error("E-PG-14").message("The capture login {{login}} may not read PostgreSQL's log.", login)
                    .mitigation("Ask the DBA to give the capture login, and no other login of the gateway, the "
                            + "REPLICATION attribute or the managed provider's replication role.")
                    .toString()));
        }
        if ("-1".equals(facts.maxSlotWalKeepSize())) {
            problems.add(new CaptureProblem(CaptureProblemKind.UNBOUNDED_LOG_RETENTION, "max_slot_wal_keep_size",
                    ErrorMessage.error("E-PG-15").message("A capture nobody reads would keep PostgreSQL's log without "
                            + "a bound: max_slot_wal_keep_size is -1.")
                            .mitigation("Set max_slot_wal_keep_size, for example to 10GB, so that a stopped gateway "
                                    + "cannot fill the database's disk; a capture lost past it needs a new baseline.")
                            .toString()));
        }
        if (!facts.publication() && !facts.superuser()) {
            problems.add(new CaptureProblem(CaptureProblemKind.PUBLICATION_MISSING, capture.name(), ErrorMessage
                    .error("E-PG-16").message("The publication {{publication}} of schema {{schema}} is missing, and "
                            + "the capture login may not create it.", capture.name(), capture.schema())
                    .mitigation("Create it as the database's administrator: CREATE PUBLICATION " + capture.name()
                            + " FOR TABLES IN SCHEMA " + capture.schema() + ".")
                    .toString()));
        }
        for (final String table : facts.tablesWithoutKey()) {
            final String subject = capture.schema() + "." + table;
            problems.add(new CaptureProblem(CaptureProblemKind.TABLE_WITHOUT_KEY, subject, ErrorMessage
                    .error("E-PG-17").message("Table {{table}} has no primary key or replica identity, so PostgreSQL "
                            + "refuses its updates and deletes once it is captured.", subject)
                    .mitigation("Add a primary key to the table, or set its replica identity with ALTER TABLE ... "
                            + "REPLICA IDENTITY USING INDEX or FULL.")
                    .toString()));
        }
        return List.copyOf(problems);
    }
}
