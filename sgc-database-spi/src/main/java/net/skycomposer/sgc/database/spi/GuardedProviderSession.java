package net.skycomposer.sgc.database.spi;

import java.util.List;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * A provider session whose provider fails only itself (ADR-151): an unchecked exception of the provider ends this
 * session and becomes a refusal with an error code, while the other sessions and the gateway go on. The gateway opens
 * every provider session through it.
 */
public final class GuardedProviderSession implements ProviderSession {
    /** The SQLSTATE of a session that the gateway ended: {@code 08006}, connection failure. */
    public static final String SESSION_ENDED = "08006";
    private final String provider;
    private final ProviderSession session;
    private volatile boolean ended;

    /**
     * @param provider the provider's name, for the error message
     * @param session  the provider's session
     */
    public GuardedProviderSession(final String provider, final ProviderSession session) {
        this.provider = provider;
        this.session = session;
    }

    @Override
    public StatementResult execute(final String sql) throws ProviderException {
        return guard(() -> this.session.execute(sql));
    }

    @Override
    public long[] executeBatch(final List<String> statements) throws ProviderException {
        return guard(() -> this.session.executeBatch(statements));
    }

    @Override
    public PreparedStatement prepare(final String sql) throws ProviderException {
        final PreparedStatement prepared = guard(() -> this.session.prepare(sql));
        return new PreparedStatement() {
            @Override
            public StatementResult execute(final List<Object> parameters) throws ProviderException {
                return guard(() -> prepared.execute(parameters));
            }

            @Override
            public long[] executeBatch(final List<List<Object>> parameterSets) throws ProviderException {
                return guard(() -> prepared.executeBatch(parameterSets));
            }

            @Override
            public void close() throws ProviderException {
                guard(() -> {
                    prepared.close();
                    return null;
                });
            }
        };
    }

    @Override
    public ResultRows metadata(final MetadataQuery query) throws ProviderException {
        return guard(() -> this.session.metadata(query));
    }

    @Override
    public void setAutocommit(final boolean autocommit) throws ProviderException {
        guard(() -> {
            this.session.setAutocommit(autocommit);
            return null;
        });
    }

    @Override
    public String currentSchema() throws ProviderException {
        return guard(this.session::currentSchema);
    }

    @Override
    public String nativeMarkers(final String sql) {
        return this.session.nativeMarkers(sql);
    }

    @Override
    public SessionSettings settings() throws ProviderException {
        return guard(this.session::settings);
    }

    @Override
    public void setCurrentSchema(final String schema) throws ProviderException {
        guard(() -> {
            this.session.setCurrentSchema(schema);
            return null;
        });
    }

    @Override
    public void setReadOnly(final boolean readOnly) throws ProviderException {
        guard(() -> {
            this.session.setReadOnly(readOnly);
            return null;
        });
    }

    @Override
    public void setApplicationName(final String name) throws ProviderException {
        guard(() -> {
            this.session.setApplicationName(name);
            return null;
        });
    }

    @Override
    public IdleRelease releaseIdleResult(final long maxBytes) throws ProviderException {
        return guard(() -> this.session.releaseIdleResult(maxBytes));
    }

    @Override
    public void commit() throws ProviderException {
        guard(() -> {
            this.session.commit();
            return null;
        });
    }

    @Override
    public void rollback() throws ProviderException {
        guard(() -> {
            this.session.rollback();
            return null;
        });
    }

    @Override
    public void cancel() {
        if (!this.ended) {
            try {
                this.session.cancel();
            } catch (final RuntimeException _) {
                // a failed cancel leaves the statement running; the session stays as it is
            }
        }
    }

    @Override
    public void close() {
        this.ended = true;
        try {
            this.session.close();
        } catch (final RuntimeException _) {
            // the provider failed while closing: the session is gone either way
        }
    }

    /** @return whether the session ended because its provider failed or it was closed */
    public boolean ended() {
        return this.ended;
    }

    private <T> T guard(final Call<T> call) throws ProviderException {
        if (this.ended) {
            throw new ProviderException(SESSION_ENDED, ended("the session has ended"), null);
        }
        try {
            return call.call();
        } catch (final RuntimeException exception) {
            close();
            throw new ProviderException(SESSION_ENDED, ended(exception.toString()), exception);
        }
    }

    private String ended(final String reason) {
        return ErrorMessage.error("E-SPI-2")
                .message("The database provider {{provider}} failed, and its session ended: {{reason}}.", this.provider,
                        reason)
                .mitigation("Open a new session; when it keeps failing, report it to the provider's author with the "
                        + "gateway's log.")
                .toString();
    }

    @FunctionalInterface
    private interface Call<T> {
        T call() throws ProviderException;
    }
}
