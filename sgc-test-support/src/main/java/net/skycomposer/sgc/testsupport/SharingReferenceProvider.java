package net.skycomposer.sgc.testsupport;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;

import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.MetadataQuery;
import net.skycomposer.sgc.database.spi.ProviderCapability;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.StatementResult;

/**
 * The compatibility kit's reference provider (ADR-98): it wraps another provider so that the sessions of one login
 * share one session of it between their transactions, the case the kit proves where a provider says so. A session
 * holds the shared one from its first statement until its transaction ends, its rows are closed, and its prepared
 * statements are closed; in autocommit, that is each statement.
 */
public final class SharingReferenceProvider implements DatabaseProvider {
    private final DatabaseProvider provider;
    private final Map<LoginCredentials, Shared> byLogin = new HashMap<>();

    /** @param provider the provider whose sessions are shared */
    public SharingReferenceProvider(final DatabaseProvider provider) {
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
    public boolean sharesConnectionsBetweenTransactions() {
        return true;
    }

    @Override
    public synchronized ProviderSession open(final ProviderEndpoint endpoint, final LoginCredentials login)
            throws ProviderException {
        final Shared shared = this.byLogin.get(login);
        final Shared session = shared != null ? shared : share(endpoint, login);
        session.users++;
        return new Sharing(session);
    }

    private Shared share(final ProviderEndpoint endpoint, final LoginCredentials login) throws ProviderException {
        final Shared session = new Shared(login, this.provider.open(endpoint, login));
        this.byLogin.put(login, session);
        return session;
    }

    private static final class Shared {
        private final LoginCredentials login;
        private final ProviderSession session;
        private final Semaphore holder = new Semaphore(1);
        private int users;

        Shared(final LoginCredentials login, final ProviderSession session) {
            this.login = login;
            this.session = session;
        }
    }

    private final class Sharing implements ProviderSession {
        private final Shared shared;
        private boolean autocommit = true;
        private volatile boolean holding;
        private boolean transactionEnded;
        private int openRows;
        private int openPrepared;

        Sharing(final Shared shared) {
            this.shared = shared;
        }

        @Override
        public StatementResult execute(final String sql) throws ProviderException {
            hold();
            try {
                final StatementResult result = this.shared.session.execute(sql);
                if (result instanceof StatementResult.Rows(final ResultRows rows)) {
                    return new StatementResult.Rows(track(rows));
                }
                return result;
            } finally {
                releaseWhenDone();
            }
        }

        @Override
        public long[] executeBatch(final List<String> statements) throws ProviderException {
            hold();
            try {
                return this.shared.session.executeBatch(statements);
            } finally {
                releaseWhenDone();
            }
        }

        @Override
        public String nativeMarkers(final String sql) {
            return this.shared.session.nativeMarkers(sql);
        }

        @Override
        public PreparedStatement prepare(final String sql) throws ProviderException {
            hold();
            final PreparedStatement prepared;
            try {
                prepared = this.shared.session.prepare(sql);
                this.openPrepared++;
            } finally {
                releaseWhenDone();
            }
            return new PreparedStatement() {
                @Override
                public StatementResult execute(final List<Object> parameters) throws ProviderException {
                    final StatementResult result = prepared.execute(parameters);
                    if (result instanceof StatementResult.Rows(final ResultRows rows)) {
                        return new StatementResult.Rows(track(rows));
                    }
                    return result;
                }

                @Override
                public long[] executeBatch(final List<List<Object>> parameterSets) throws ProviderException {
                    return prepared.executeBatch(parameterSets);
                }

                @Override
                public void close() throws ProviderException {
                    try {
                        prepared.close();
                    } finally {
                        Sharing.this.openPrepared--;
                        releaseWhenDone();
                    }
                }
            };
        }

        @Override
        public ResultRows metadata(final MetadataQuery query) throws ProviderException {
            hold();
            try {
                return track(this.shared.session.metadata(query));
            } finally {
                releaseWhenDone();
            }
        }

        @Override
        public void setAutocommit(final boolean autocommit) throws ProviderException {
            this.autocommit = autocommit;
            if (this.holding) {
                this.shared.session.setAutocommit(autocommit);
            }
            releaseWhenDone();
        }

        @Override
        public void commit() throws ProviderException {
            if (this.holding) {
                try {
                    this.shared.session.commit();
                } finally {
                    this.transactionEnded = true;
                    release();
                }
            }
        }

        @Override
        public void rollback() throws ProviderException {
            if (this.holding) {
                try {
                    this.shared.session.rollback();
                } finally {
                    this.transactionEnded = true;
                    release();
                }
            }
        }

        @Override
        public void cancel() {
            if (this.holding) {
                this.shared.session.cancel();
            }
        }

        @Override
        public void close() {
            if (this.holding) {
                try {
                    if (!this.autocommit) {
                        this.shared.session.rollback();
                    }
                } catch (final ProviderException _) {
                    // the shared session ends its transaction anyway when the next one starts
                } finally {
                    this.openRows = 0;
                    this.openPrepared = 0;
                    release();
                }
            }
            leave();
        }

        private void leave() {
            synchronized (SharingReferenceProvider.this) {
                this.shared.users--;
                if (this.shared.users == 0) {
                    SharingReferenceProvider.this.byLogin.remove(this.shared.login);
                    this.shared.session.close();
                }
            }
        }

        private void hold() throws ProviderException {
            if (!this.holding) {
                this.shared.holder.acquireUninterruptibly();
                this.holding = true;
                this.transactionEnded = false;
                this.shared.session.setAutocommit(this.autocommit);
            }
        }

        private void releaseWhenDone() {
            if (this.autocommit || this.transactionEnded) {
                release();
            }
        }

        private void release() {
            if (this.holding && this.openRows == 0 && this.openPrepared == 0) {
                this.holding = false;
                this.shared.holder.release();
            }
        }

        private ResultRows track(final ResultRows rows) {
            this.openRows++;
            return new ResultRows() {
                @Override
                public List<ResultColumn> columns() {
                    return rows.columns();
                }

                @Override
                public List<List<Object>> fetch(final int maximum) throws ProviderException {
                    return rows.fetch(maximum);
                }

                @Override
                public void close() throws ProviderException {
                    try {
                        rows.close();
                    } finally {
                        Sharing.this.openRows--;
                        releaseWhenDone();
                    }
                }
            };
        }
    }
}
