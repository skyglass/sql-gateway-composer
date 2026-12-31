package net.skycomposer.sgc.database.spi;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * A provider session on a database's own JDBC driver: statements, results, metadata, and errors as the driver gives
 * them, mapped onto the provider-neutral types of the SPI and nothing else (ADR-151). A provider that has a JDBC driver
 * opens its connection and wraps it here.
 */
public final class JdbcProviderSession implements ProviderSession {
    private static final int FETCH_SIZE = 5_000;
    /** The SQLSTATE of a statement that cannot run inside a transaction block, such as {@code CREATE DATABASE}. */
    private static final String ONLY_OUTSIDE_A_TRANSACTION = "25001";
    private static final RowsEnd NOTHING_TO_END = rows -> {
        // rows outside an implicit transaction end with their statement
    };
    private final Connection connection;
    private final Runnable afterClose;
    private final java.util.Set<String> zonedTypeNames;
    private final SettingsReader settings;
    private final java.util.function.UnaryOperator<String> markers;
    private final AtomicReference<Statement> running = new AtomicReference<>();
    private boolean implicit;
    private boolean readOnly;
    private Rows streaming;

    /** @param connection the session's connection, opened with the client's own login */
    public JdbcProviderSession(final Connection connection) {
        this(connection, () -> {
            // nothing else to release
        });
    }

    /**
     * @param connection the session's connection, opened with the client's own login
     * @param afterClose what the provider releases once the session closed
     */
    public JdbcProviderSession(final Connection connection, final Runnable afterClose) {
        this(connection, afterClose, java.util.Set.of());
    }

    /**
     * @param connection     the session's connection, opened with the client's own login
     * @param afterClose     what the provider releases once the session closed
     * @param zonedTypeNames the database's type names of a time or timestamp with a time zone that its driver reports
     *                       as {@code TIME} or {@code TIMESTAMP}, read with their offset
     */
    public JdbcProviderSession(final Connection connection, final Runnable afterClose,
            final java.util.Set<String> zonedTypeNames) {
        this(connection, afterClose, zonedTypeNames, opened -> SessionSettings.none());
    }

    /**
     * @param connection     the session's connection, opened with the client's own login
     * @param afterClose     what the provider releases once the session closed
     * @param zonedTypeNames the database's type names of a time or timestamp with a time zone that its driver reports
     *                       as {@code TIME} or {@code TIMESTAMP}, read with their offset
     * @param settings       reads the session's settings from its connection (ADR-214)
     */
    public JdbcProviderSession(final Connection connection, final Runnable afterClose,
            final java.util.Set<String> zonedTypeNames, final SettingsReader settings) {
        this(connection, afterClose, zonedTypeNames, settings, java.util.function.UnaryOperator.identity());
    }

    /**
     * @param connection     the session's connection, opened with the client's own login
     * @param afterClose     what the provider releases once the session closed
     * @param zonedTypeNames the database's type names of a time or timestamp with a time zone that its driver reports
     *                       as {@code TIME} or {@code TIMESTAMP}, read with their offset
     * @param settings       reads the session's settings from its connection (ADR-214)
     * @param markers        writes the parameter markers {@code ?} of a statement as the database marks them
     */
    public JdbcProviderSession(final Connection connection, final Runnable afterClose,
            final java.util.Set<String> zonedTypeNames, final SettingsReader settings,
            final java.util.function.UnaryOperator<String> markers) {
        this.markers = markers;
        this.connection = connection;
        this.afterClose = afterClose;
        this.zonedTypeNames = java.util.Set.copyOf(zonedTypeNames);
        this.settings = settings;
    }

    /** Reads a session's settings from its connection, as the provider's driver keeps them. */
    @FunctionalInterface
    public interface SettingsReader {
        /**
         * @param connection the session's connection
         * @return its settings
         * @throws SQLException when the driver cannot tell
         */
        SessionSettings read(Connection connection) throws SQLException;
    }

    @Override
    public String nativeMarkers(final String sql) {
        return this.markers.apply(sql);
    }

    @Override
    public SessionSettings settings() throws ProviderException {
        try {
            return this.settings.read(this.connection);
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public StatementResult execute(final String sql) throws ProviderException {
        try {
            return implicitly(inTransaction -> run(sql, inTransaction));
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    private StatementResult run(final String sql, final boolean inTransaction) throws SQLException {
        final Statement statement = this.connection.createStatement();
        try {
            statement.setFetchSize(FETCH_SIZE);
            this.running.set(statement);
            final boolean rows = statement.execute(sql);
            return result(statement, rows, inTransaction);
        } catch (final SQLException exception) {
            closeQuietly(statement);
            throw exception;
        } finally {
            this.running.compareAndSet(statement, null);
        }
    }

    /**
     * Runs a statement of an autocommit session in an implicit transaction, so that the driver reads its rows with a
     * cursor, chunk by chunk, instead of keeping the whole result in memory. The transaction commits once the rows end
     * or are closed, or at once for an update count; a statement that only runs outside a transaction block runs again
     * in autocommit.
     */
    // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
    private StatementResult implicitly(final Run run) throws SQLException {
        final boolean inTransaction = beginImplicit();
        try {
            return run.run(inTransaction);
        } catch (final SQLException exception) {
            if (!inTransaction) {
                throw exception;
            }
            finishImplicit(false);
            if (!ONLY_OUTSIDE_A_TRANSACTION.equals(exception.getSQLState())) {
                throw exception;
            }
            return run.run(false);
        }
    }

    private boolean beginImplicit() throws SQLException {
        endImplicit();
        if (!this.connection.getAutoCommit()) {
            return false;
        }
        this.connection.setAutoCommit(false);
        this.implicit = true;
        return true;
    }

    /** Keeps the rest of open rows in memory, as autocommit would have, and commits the implicit transaction. */
    private void endImplicit() throws SQLException {
        if (!this.implicit) {
            return;
        }
        final Rows open = this.streaming;
        this.streaming = null;
        if (open != null) {
            open.keepTheRest();
        }
        finishImplicit(true);
    }

    private void finishImplicit(final boolean commit) throws SQLException {
        this.implicit = false;
        this.streaming = null;
        try {
            if (commit) {
                this.connection.commit();
            } else {
                this.connection.rollback();
            }
        } finally {
            this.connection.setAutoCommit(true);
        }
    }

    private void rowsEnded(final Rows rows) throws SQLException {
        if (this.implicit && this.streaming == rows) {
            finishImplicit(true);
        }
    }

    private StatementResult rows(final Statement owner, final ResultSet results, final boolean inTransaction)
            throws SQLException {
        final Rows rows = new Rows(owner, results, inTransaction ? this::rowsEnded : NOTHING_TO_END, this.zonedTypeNames);
        if (inTransaction) {
            this.streaming = rows;
        }
        return new StatementResult.Rows(rows);
    }

    private StatementResult updated(final long count, final boolean inTransaction) throws SQLException {
        if (inTransaction) {
            finishImplicit(true);
        }
        return new StatementResult.UpdateCount(Math.max(count, 0));
    }

    @Override
    public long[] executeBatch(final List<String> statements) throws ProviderException {
        attemptRun(this::endImplicit);
        try (Statement statement = this.connection.createStatement()) {
            this.running.set(statement);
            for (final String sql : statements) {
                statement.addBatch(sql);
            }
            return statement.executeLargeBatch();
        } catch (final SQLException exception) {
            throw refused(exception);
        } finally {
            this.running.set(null);
        }
    }

    @Override
    public PreparedStatement prepare(final String sql) throws ProviderException {
        final java.sql.PreparedStatement prepared = attempt(() -> this.connection.prepareStatement(sql));
        attemptRun(() -> prepared.setFetchSize(FETCH_SIZE));
        return new Prepared(prepared);
    }

    @Override
    public ResultRows metadata(final MetadataQuery query) throws ProviderException {
        try {
            final DatabaseMetaData metadata = this.connection.getMetaData();
            final ResultSet rows = switch (query) {
                case MetadataQuery.Schemas(final String catalog, final String schemas) ->
                    metadata.getSchemas(catalog, schemas);
                case MetadataQuery.Tables(final String catalog, final String schemas, final String tables,
                        final List<String> types) ->
                    metadata.getTables(catalog, schemas, tables, types.isEmpty() ? null : types.toArray(String[]::new));
                case MetadataQuery.Columns(final String catalog, final String schemas, final String tables,
                        final String columns) ->
                    metadata.getColumns(catalog, schemas, tables, columns);
                case MetadataQuery.PrimaryKeys(final String catalog, final String schema, final String table) ->
                    metadata.getPrimaryKeys(catalog, schema, table);
                case MetadataQuery.Types() -> metadata.getTypeInfo();
            };
            return new Rows(rows.getStatement(), rows, NOTHING_TO_END, this.zonedTypeNames);
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public void setAutocommit(final boolean autocommit) throws ProviderException {
        try {
            endImplicit();
            this.connection.setAutoCommit(autocommit);
            final boolean wanted = !autocommit && this.readOnly;
            if (this.connection.isReadOnly() != wanted) {
                this.connection.setReadOnly(wanted);
            }
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    /**
     * Read-only reaches the connection only while the client's own autocommit is off, so that the implicit transaction
     * of an autocommit statement stays writable, as the statement would be on the database's own driver (ADR-187).
     */
    // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Override
    public void setReadOnly(final boolean readOnly) throws ProviderException {
        try {
            endImplicit();
            if (!this.connection.getAutoCommit()) {
                this.connection.setReadOnly(readOnly);
            }
            this.readOnly = readOnly;
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    /** A database whose driver has no application name of its sessions shows nothing, as the default does. */
    @Override
    public void setApplicationName(final String name) throws ProviderException {
        try {
            if (!this.connection.isClosed()) {
                this.connection.setClientInfo("ApplicationName", name);
            }
        } catch (final java.sql.SQLClientInfoException _) {
            // the database's driver has no application name: nothing to show
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    /**
     * Keeps the rest of the rows of an autocommit result that the client stopped reading in memory and commits its
     * implicit transaction; when they pass the limit, closes the result instead, and its next fetch is refused.
     */
    @Override
    // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
    public IdleRelease releaseIdleResult(final long maxBytes) throws ProviderException {
        return attempt(() -> {
            if (!this.implicit) {
                return IdleRelease.NOTHING_HELD;
            }
            final Rows open = this.streaming;
            this.streaming = null;
            final IdleRelease release = open == null || open.keepTheRest(maxBytes) ? IdleRelease.RELEASED
                    : IdleRelease.CLOSED;
            if (release == IdleRelease.CLOSED) {
                open.refuse(new ProviderException("54000", ErrorMessage.error("E-SPI-6")
                        .message("The client stopped reading a result whose rest is larger than {{limit}} bytes, so "
                                + "the gateway closed it to end the transaction that held it.", maxBytes)
                        .mitigation("Read a result to its end without long pauses, or read it with autocommit off; "
                                + "the operator can raise sgc.gateway.ws.idle-cursor-max-bytes.").toString(), null));
            }
            finishImplicit(true);
            return release;
        });
    }

    @Override
    public String currentSchema() throws ProviderException {
        try {
            return this.connection.getSchema();
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public void setCurrentSchema(final String schema) throws ProviderException {
        try {
            endImplicit();
            this.connection.setSchema(schema);
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public void commit() throws ProviderException {
        try {
            endImplicit();
            this.connection.commit();
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public void rollback() throws ProviderException {
        try {
            endImplicit();
            this.connection.rollback();
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    @Override
    public void cancel() {
        final Statement statement = this.running.get();
        if (statement != null) {
            try {
                statement.cancel();
            } catch (final SQLException _) {
                // the statement ended already
            }
        }
    }

    @Override
    public void close() {
        try {
            if (this.implicit) {
                finishImplicit(true);
            }
        } catch (final SQLException _) {
            // the connection closes anyway
        }
        try {
            this.connection.close();
        } catch (final SQLException _) {
            // the database closed it already
        } finally {
            this.afterClose.run();
        }
    }

    /**
     * @param exception what the driver threw
     * @return the database's refusal, its SQLSTATE and message unchanged
     */
    public static ProviderException refused(final SQLException exception) {
        return new ProviderException(exception.getSQLState(), exception.getMessage(), exception);
    }

    private StatementResult result(final Statement statement, final boolean rows, final boolean inTransaction)
            throws SQLException {
        if (rows) {
            return rows(statement, statement.getResultSet(), inTransaction);
        }
        final long count = statement.getLargeUpdateCount();
        statement.close();
        return updated(count, inTransaction);
    }

    private static <T> T attempt(final SqlCall<T> call) throws ProviderException {
        try {
            return call.call();
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    private static void attemptRun(final SqlRun call) throws ProviderException {
        try {
            call.run();
        } catch (final SQLException exception) {
            throw refused(exception);
        }
    }

    private static void closeQuietly(final Statement statement) {
        try {
            statement.close();
        } catch (final SQLException _) {
            // closed already
        }
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    @FunctionalInterface
    private interface SqlRun {
        void run() throws SQLException;
    }

    @FunctionalInterface
    private interface Run {
        StatementResult run(boolean inTransaction) throws SQLException;
    }

    @FunctionalInterface
    private interface RowsEnd {
        void ended(Rows rows) throws SQLException;
    }

    private final class Prepared implements PreparedStatement {
        private final java.sql.PreparedStatement statement;

        Prepared(final java.sql.PreparedStatement statement) {
            this.statement = statement;
        }

        @Override
        public StatementResult execute(final List<Object> parameters) throws ProviderException {
            try {
                return implicitly(inTransaction -> run(parameters, inTransaction));
            } catch (final SQLException exception) {
                throw refused(exception);
            }
        }

        private StatementResult run(final List<Object> parameters, final boolean inTransaction) throws SQLException {
            try {
                bind(parameters);
                JdbcProviderSession.this.running.set(this.statement);
                if (this.statement.execute()) {
                    return rows(null, this.statement.getResultSet(), inTransaction);
                }
                return updated(this.statement.getLargeUpdateCount(), inTransaction);
            } finally {
                JdbcProviderSession.this.running.compareAndSet(this.statement, null);
            }
        }

        @Override
        public long[] executeBatch(final List<List<Object>> parameterSets) throws ProviderException {
            try {
                endImplicit();
                for (final List<Object> parameters : parameterSets) {
                    bind(parameters);
                    this.statement.addBatch();
                }
                JdbcProviderSession.this.running.set(this.statement);
                return this.statement.executeLargeBatch();
            } catch (final SQLException exception) {
                throw refused(exception);
            } finally {
                JdbcProviderSession.this.running.compareAndSet(this.statement, null);
            }
        }

        @Override
        public void close() throws ProviderException {
            try {
                this.statement.close();
            } catch (final SQLException exception) {
                throw refused(exception);
            }
        }

        private void bind(final List<Object> parameters) throws SQLException {
            for (int index = 0; index < parameters.size(); index++) {
                this.statement.setObject(index + 1, parameters.get(index));
            }
        }
    }

    /** Rows of a JDBC result; closing them closes their statement, unless it is a prepared statement kept for reuse. */
    private static final class Rows implements ResultRows {
        private final Statement owner;
        private final ResultSet results;
        private final List<ResultColumn> columns;
        private final RowsEnd end;
        /** How each column's value is read, decided once for the result instead of for every value. */
        private final Read[] reads;
        private boolean exhausted;
        private java.util.ArrayDeque<List<Object>> kept;
        private ProviderException refusal;

        Rows(final Statement owner, final ResultSet results, final RowsEnd end,
                final java.util.Set<String> zonedTypeNames) throws SQLException {
            this.owner = owner;
            this.results = results;
            this.end = end;
            this.columns = columns(results.getMetaData());
            this.reads = this.columns.stream().map(column -> Read.of(column, zonedTypeNames)).toArray(Read[]::new);
        }

        /** Reads the remaining rows into memory, before the implicit transaction that streams them commits. */
        void keepTheRest() throws SQLException {
            keepTheRest(Long.MAX_VALUE);
        }

        /**
         * @param maxBytes the most bytes of rows to keep
         * @return whether the rest fit; when it does not, nothing is kept
         */
        boolean keepTheRest(final long maxBytes) throws SQLException {
            final java.util.ArrayDeque<List<Object>> rest = new java.util.ArrayDeque<>();
            long bytes = 0;
            while (!this.exhausted) {
                if (this.results.next()) {
                    final List<Object> row = row();
                    bytes += bytes(row);
                    if (bytes > maxBytes) {
                        return false;
                    }
                    rest.add(row);
                } else {
                    this.exhausted = true;
                }
            }
            this.kept = rest;
            return true;
        }

        /** @return about how many bytes the row's values take in memory */
        private static long bytes(final List<Object> row) {
            long bytes = 16L * row.size();
            for (final Object value : row) {
                bytes += switch (value) {
                    case null -> 0;
                    case byte[] binary -> binary.length;
                    case String text -> 2L * text.length();
                    default -> 2L * value.toString().length();
                };
            }
            return bytes;
        }

        /** Closes the rows, whose next fetch gets the refusal. */
        void refuse(final ProviderException refusal) {
            this.refusal = refusal;
            this.exhausted = true;
            try {
                this.results.close();
                if (this.owner != null) {
                    this.owner.close();
                }
            } catch (final SQLException _) {
                // the transaction that held them ends next, which closes them as well
            }
        }

        private java.util.Optional<List<Object>> next() throws SQLException {
            if (this.kept != null) {
                return java.util.Optional.ofNullable(this.kept.poll());
            }
            if (this.exhausted) {
                return java.util.Optional.empty();
            }
            if (!this.results.next()) {
                this.exhausted = true;
                this.end.ended(this);
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(row());
        }

        private List<Object> row() throws SQLException {
            final List<Object> row = new ArrayList<>(this.columns.size());
            for (int column = 1; column <= this.columns.size(); column++) {
                row.add(value(column));
            }
            return row;
        }

        @Override
        public List<ResultColumn> columns() {
            return this.columns;
        }

        /** @return the column's value, a date or time as its {@code java.time} type, as every provider answers it */
        private Object value(final int column) throws SQLException {
            final Class<?> type = this.reads[column - 1].type();
            return type == null ? this.results.getObject(column) : this.results.getObject(column, type);
        }

        /** @param type the {@code java.time} type a column's value is read as, or {@code null} for the driver's own */
        private record Read(Class<?> type) {
            static Read of(final ResultColumn column, final java.util.Set<String> zonedTypeNames) {
                final boolean zoned = zonedTypeNames.contains(column.typeName());
                return new Read(switch (column.type()) {
                    case "DATE" -> LocalDate.class;
                    case "TIME" -> zoned ? java.time.OffsetTime.class : LocalTime.class;
                    case "TIMESTAMP" -> zoned ? OffsetDateTime.class : LocalDateTime.class;
                    case "TIMESTAMP_WITH_TIMEZONE" -> OffsetDateTime.class;
                    default -> null;
                });
            }
        }

        @Override
        public List<List<Object>> fetch(final int maximum) throws ProviderException {
            if (this.refusal != null) {
                throw this.refusal;
            }
            final List<List<Object>> chunk = new ArrayList<>();
            try {
                while (chunk.size() < maximum) {
                    final java.util.Optional<List<Object>> row = next();
                    if (row.isEmpty()) {
                        break;
                    }
                    chunk.add(row.get());
                }
                return chunk;
            } catch (final SQLException exception) {
                throw refused(exception);
            }
        }

        @Override
        public void close() throws ProviderException {
            try {
                this.results.close();
                if (this.owner != null) {
                    this.owner.close();
                }
                this.end.ended(this);
            } catch (final SQLException exception) {
                throw refused(exception);
            }
        }

        private static List<ResultColumn> columns(final ResultSetMetaData metadata) throws SQLException {
            final List<ResultColumn> columns = new ArrayList<>();
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                columns.add(new ResultColumn(metadata.getColumnLabel(column), type(metadata.getColumnType(column)),
                        metadata.getColumnTypeName(column), metadata.getPrecision(column), metadata.getScale(column),
                        metadata.isNullable(column) != ResultSetMetaData.columnNoNulls));
            }
            return List.copyOf(columns);
        }

        private static String type(final int code) {
            try {
                return JDBCType.valueOf(code).getName();
            } catch (final IllegalArgumentException _) {
                return JDBCType.OTHER.getName();
            }
        }
    }
}
