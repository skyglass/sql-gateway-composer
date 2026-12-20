package net.skycomposer.sgc.database.postgresql;

import java.util.regex.Pattern;

import net.skycomposer.sgc.database.spi.OwnCommitMarker;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.StatementResult;

/**
 * Marks the commits of a gateway session with a replication origin of the gateway's mark (ADR-212): logical decoding
 * reports the origin with every transaction the session commits, and PostgreSQL lets one session at a time use it
 * (DB-16).
 */
final class PostgresqlOwnCommitMarker implements OwnCommitMarker {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    /** The SQLSTATE of a unique violation, as when two sessions create the origin at once. */
    private static final String UNIQUE_VIOLATION = "23505";

    // [impl -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Override
    public void mark(final ProviderSession session, final String mark) throws ProviderException {
        if (!IDENTIFIER.matcher(mark).matches()) {
            throw new IllegalArgumentException("The gateway's mark '" + mark
                    + "' is not a lower-case identifier of at most 63 letters, digits, and underscores.");
        }
        try {
            run(session, "SELECT pg_replication_origin_create('" + mark + "') WHERE NOT EXISTS (SELECT FROM "
                    + "pg_replication_origin WHERE roname = '" + mark + "')");
        } catch (final ProviderException exception) {
            if (!UNIQUE_VIOLATION.equals(exception.sqlState())) {
                throw exception;
            }
        }
        run(session, "SELECT pg_replication_origin_session_setup('" + mark + "')");
    }

    @Override
    public void unmark(final ProviderSession session) throws ProviderException {
        run(session, "SELECT pg_replication_origin_session_reset()");
    }

    private static void run(final ProviderSession session, final String query) throws ProviderException {
        if (session.execute(query) instanceof StatementResult.Rows(final var rows)) {
            rows.fetch(1);
            rows.close();
        }
    }
}
