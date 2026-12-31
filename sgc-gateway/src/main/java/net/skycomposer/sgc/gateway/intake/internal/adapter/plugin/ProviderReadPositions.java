package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.intake.application.port.ReadPositions;

/**
 * Reads a database's applied position with its apply login, on one apply session per database that the instance keeps
 * open, and the log head from what the instance group knows (ADR-84).
 */
@SecondaryAdapter
@Component
class ProviderReadPositions implements ReadPositions, AutoCloseable {
    /** PostgreSQL's {@code sqlclient_unable_to_establish_sqlconnection}: the database has no apply login. */
    private static final String NO_APPLY_LOGIN = "08001";

    private final ReferenceLogAppliers appliers;
    private final LoggedAsynchronousWrites log;
    private final Map<String, LogApplier.ApplySession> sessions = new HashMap<>();

    ProviderReadPositions(final ReferenceLogAppliers appliers, final LoggedAsynchronousWrites log) {
        this.appliers = appliers;
        this.log = log;
    }

    // [impl -> dsn~read-write-routing~1]
    @Override
    public synchronized long applied(final String database, final String schema) throws ProviderException {
        LogApplier.ApplySession session = this.sessions.get(database);
        if (session != null) {
            try {
                return session.appliedPosition(schema);
            } catch (final ProviderException lost) {
                this.sessions.remove(database);
                session.close();
            }
        }
        final Optional<LogApplier.ApplySession> opened = this.appliers.open(database);
        if (opened.isEmpty()) {
            throw new ProviderException(NO_APPLY_LOGIN, "The database " + database + " has no apply login.", null);
        }
        session = opened.get();
        this.sessions.put(database, session);
        return session.appliedPosition(schema);
    }

    @Override
    public long head(final String reference, final String schema) {
        return this.log.logs().stream()
                .filter(schemaLog -> schemaLog.reference().equals(reference) && schemaLog.schema().equals(schema))
                .mapToLong(LoggedAsynchronousWrites.SchemaLog::lastPosition).max().orElse(0);
    }

    /** Closes the apply sessions the instance keeps open, when the instance stops. */
    @Override
    public synchronized void close() {
        this.sessions.values().forEach(LogApplier.ApplySession::close);
        this.sessions.clear();
    }
}
