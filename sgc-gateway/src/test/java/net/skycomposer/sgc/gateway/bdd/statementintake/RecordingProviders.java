package net.skycomposer.sgc.gateway.bdd.statementintake;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderCapability;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.domain.ProviderDiscovery;

/**
 * The installed providers as a scenario sees them: each login and each closed session recorded. For the scenarios of
 * token logins, a stand-in of the provider opens a session without a database, since the shared PostgreSQL takes no
 * tokens; the real provider's token login is proven by {@code PostgresqlProviderCompatibilityIT}.
 */
public final class RecordingProviders implements DatabaseProviderLoader {
    private final DatabaseProviderLoader installed;
    private final List<LoginCredentials> logins = new CopyOnWriteArrayList<>();
    private final AtomicInteger closed = new AtomicInteger();
    private volatile boolean standIn;
    /** The passwords the stand-in of the database's token validation logs a token's role in with, by role. */
    private final java.util.Map<String, String> tokenPasswords = new java.util.concurrent.ConcurrentHashMap<>();
    /** The databases whose next statement fails before its first row. */
    private final Set<String> failing = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** @param installed the gateway's installed providers */
    public RecordingProviders(final DatabaseProviderLoader installed) {
        this.installed = installed;
    }

    /** Opens the next sessions on the stand-in, without a database. */
    public void standIn() {
        this.standIn = true;
    }

    /**
     * Stands in for the database's validation of a token login (OAUTHBEARER): a token's session of the role opens with
     * the role's password, as the shared PostgreSQL takes no tokens, so its statements run on the real database.
     *
     * @param role     the role
     * @param password its password
     */
    public void openTokensWithPassword(final String role, final String password) {
        this.tokenPasswords.put(role, password);
    }

    /** @param database the database whose next statement fails before its first row, as when the database ends it */
    public void failNextStatementOn(final String database) {
        this.failing.add(database);
    }

    /** @return every login a provider was asked to open, in order */
    public List<LoginCredentials> logins() {
        return List.copyOf(this.logins);
    }

    /** @return how many of the opened sessions were closed */
    public int closed() {
        return this.closed.get();
    }

    @Override
    public List<ProviderDiscovery> discover() {
        return this.installed.discover();
    }

    @Override
    public Optional<DatabaseProvider> provider(final String name) {
        return this.installed.provider(name).map(Recording::new);
    }

    /** @return a session of the stand-in, which answers every statement with no rows changed */
    private static ProviderSession standInSession() throws ProviderException {
        final ProviderSession session = mock(ProviderSession.class);
        when(session.execute(anyString())).thenReturn(new StatementResult.UpdateCount(0));
        return session;
    }

    /** A provider that records its logins and closed sessions, and opens them on the stand-in when told to. */
    private final class Recording implements DatabaseProvider {
        private final DatabaseProvider provider;

        Recording(final DatabaseProvider provider) {
            this.provider = provider;
        }

        @Override
        public String name() {
            return this.provider.name();
        }

        @Override
        public Set<ProviderCapability> capabilities() {
            return this.provider.capabilities();
        }

        @Override
        public ProviderSession open(final ProviderEndpoint endpoint, final LoginCredentials login)
                throws ProviderException {
            RecordingProviders.this.logins.add(login);
            final String password = login instanceof LoginCredentials.Token
                    ? RecordingProviders.this.tokenPasswords.get(login.user()) : null;
            final ProviderSession session;
            if (password != null) {
                session = this.provider.open(endpoint, new LoginCredentials.Password(login.user(),
                        password.toCharArray()));
            } else {
                session = RecordingProviders.this.standIn ? standInSession() : this.provider.open(endpoint, login);
            }
            return new ClosingRecorded(session, endpoint.reference().name());
        }
    }

    /** A session that counts its close. */
    private final class ClosingRecorded implements ProviderSession {
        private final ProviderSession session;
        private final String database;

        ClosingRecorded(final ProviderSession session, final String database) {
            this.session = session;
            this.database = database;
        }

        @Override
        public net.skycomposer.sgc.database.spi.StatementResult execute(final String sql)
                throws ProviderException {
            if (RecordingProviders.this.failing.remove(this.database)) {
                throw new ProviderException("57P01", "terminating connection due to administrator command", null);
            }
            return this.session.execute(sql);
        }

        @Override
        public long[] executeBatch(final List<String> statements) throws ProviderException {
            return this.session.executeBatch(statements);
        }

        @Override
        public PreparedStatement prepare(final String sql) throws ProviderException {
            return this.session.prepare(sql);
        }

        @Override
        public String nativeMarkers(final String sql) {
            return this.session.nativeMarkers(sql);
        }

        @Override
        public net.skycomposer.sgc.database.spi.ResultRows metadata(
                final net.skycomposer.sgc.database.spi.MetadataQuery query) throws ProviderException {
            return this.session.metadata(query);
        }

        @Override
        public void setAutocommit(final boolean autocommit) throws ProviderException {
            this.session.setAutocommit(autocommit);
        }

        @Override
        public void setReadOnly(final boolean readOnly) throws ProviderException {
            this.session.setReadOnly(readOnly);
        }

        @Override
        public void setApplicationName(final String name) throws ProviderException {
            this.session.setApplicationName(name);
        }

        @Override
        public IdleRelease releaseIdleResult(final long maxBytes) throws ProviderException {
            return this.session.releaseIdleResult(maxBytes);
        }

        @Override
        public String currentSchema() throws ProviderException {
            return this.session.currentSchema();
        }

        @Override
        public void setCurrentSchema(final String schema) throws ProviderException {
            this.session.setCurrentSchema(schema);
        }

        @Override
        public void commit() throws ProviderException {
            this.session.commit();
        }

        @Override
        public void rollback() throws ProviderException {
            this.session.rollback();
        }

        @Override
        public void cancel() {
            this.session.cancel();
        }

        @Override
        public void close() {
            this.session.close();
            RecordingProviders.this.closed.incrementAndGet();
        }
    }
}
