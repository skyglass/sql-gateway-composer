package net.skycomposer.sgc.database.spi;

import java.util.List;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * A client's session on a provider's database, opened with its own login (ADR-151). Errors are the database's, with its
 * SQLSTATE and message. A session is used by one client at a time; {@link #cancel()} may come from another thread.
 */
public interface ProviderSession extends AutoCloseable {
    /**
     * @param sql the statement, passed on unchanged
     * @return its rows or its update count
     * @throws ProviderException when the database refuses it
     */
    StatementResult execute(String sql) throws ProviderException;

    /**
     * @param statements statements without results, run at once
     * @return each statement's update count
     * @throws ProviderException when the database refuses one
     */
    long[] executeBatch(List<String> statements) throws ProviderException;

    /**
     * @param sql the statement with {@code ?} for its parameters
     * @return the prepared statement, to run and to close
     * @throws ProviderException when the database refuses it
     */
    PreparedStatement prepare(String sql) throws ProviderException;

    /**
     * @param query the question about the database's structure
     * @return the answer, as rows in the layout of {@code java.sql.DatabaseMetaData}
     * @throws ProviderException when the database fails
     */
    ResultRows metadata(MetadataQuery query) throws ProviderException;

    /**
     * @param autocommit whether each statement commits on its own
     * @throws ProviderException when the database refuses it
     */
    void setAutocommit(boolean autocommit) throws ProviderException;

    /**
     * @param sql a statement of the gateway protocol, its parameters marked {@code ?}
     * @return the statement with its parameter markers as the database writes them, which the gateway decides on and
     *         logs; the statement itself when the database marks them with {@code ?} too
     */
    default String nativeMarkers(final String sql) {
        return sql;
    }

    /**
     * @return the schema that unqualified names of the session's statements resolve in
     * @throws ProviderException when the database refuses, or when the provider has no current schema
     */
    default String currentSchema() throws ProviderException {
        throw noCurrentSchema();
    }

    /**
     * @param schema the schema that unqualified names of the session's next statements resolve in
     * @throws ProviderException when the database refuses, or when the provider has no current schema
     */
    default void setCurrentSchema(final String schema) throws ProviderException {
        throw noCurrentSchema();
    }

    /**
     * Makes the session's explicit transactions read-only, as the database's own driver does: a statement in autocommit
     * stays as it is.
     *
     * @param readOnly whether the session's transactions are read-only
     * @throws ProviderException when the database refuses, or when the provider has no read-only sessions
     */
    default void setReadOnly(final boolean readOnly) throws ProviderException {
        if (readOnly) {
            throw new ProviderException("0A000", ErrorMessage.error("E-SPI-5")
                    .message("This database provider has no read-only sessions.")
                    .mitigation("Connect without readOnly, and grant the role only what it may write.").toString(),
                    null);
        }
    }

    /**
     * Names the client's application in the database session, where the database shows it, such as PostgreSQL's
     * {@code pg_stat_activity.application_name}; a provider without such a name ignores it.
     *
     * @param name the application's name
     * @throws ProviderException when the database refuses it
     */
    default void setApplicationName(final String name) throws ProviderException {
        // A database without an application name of its sessions has nothing to show.
    }

    /**
     * Releases what an open result holds in the database after its client stopped reading it (ADR-187): a provider
     * that reads an autocommit result in a transaction of its own keeps the rest of the rows in memory, up to the
     * limit, and ends that transaction; above the limit it closes the result, whose next fetch is refused. A provider
     * whose open results hold nothing in the database does nothing.
     *
     * @param maxBytes the most bytes of rows the gateway keeps in memory for the result
     * @return what the release did
     * @throws ProviderException when the database fails while the rows are read or the transaction ends
     */
    default IdleRelease releaseIdleResult(final long maxBytes) throws ProviderException {
        return IdleRelease.NOTHING_HELD;
    }

    /** What releasing an idle result did. */
    enum IdleRelease {
        /** No open result held anything in the database. */
        NOTHING_HELD,
        /** The rest of the result is kept in memory, and its transaction ended. */
        RELEASED,
        /** The rest was above the limit: the result is closed, and its transaction ended. */
        CLOSED
    }

    private static ProviderException noCurrentSchema() {
        return new ProviderException("0A000", ErrorMessage.error("E-SPI-4")
                .message("This database provider has no current schema of a session.")
                .mitigation("Qualify the names in the statements with their schema.")
                .toString(), null);
    }

    /**
     * @return the session's settings that change how the database turns values into text, which a pinned write keeps
     *         (ADR-214); none when the provider does not track them
     * @throws ProviderException when the database cannot answer
     */
    default SessionSettings settings() throws ProviderException {
        return SessionSettings.none();
    }

    /** @throws ProviderException when the database refuses the commit */
    void commit() throws ProviderException;

    /** @throws ProviderException when the database fails */
    void rollback() throws ProviderException;

    /** Asks the database to stop the statement that runs now, from any thread. */
    void cancel();

    /** Ends the session. */
    @Override
    void close();

    /** A statement prepared once and run with parameters. */
    interface PreparedStatement extends AutoCloseable {
        /**
         * @param parameters the values of its {@code ?}, in order
         * @return its rows or its update count
         * @throws ProviderException when the database refuses it
         */
        StatementResult execute(List<Object> parameters) throws ProviderException;

        /**
         * @param parameterSets several sets of values, run at once
         * @return each set's update count
         * @throws ProviderException when the database refuses one
         */
        long[] executeBatch(List<List<Object>> parameterSets) throws ProviderException;

        /** Releases the statement. */
        @Override
        void close() throws ProviderException;
    }
}
