package net.skycomposer.sgc.jdbc;

import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;

import net.skycomposer.sgc.errors.ErrorMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A connection of the driver: one session of the gateway's protocol, logged in with the client's own login, which the
 * gateway forwards to the database (ADR-58), with its attributes as the database's own driver sets them.
 */
final class SgcConnection implements UnsupportedConnectionMethods {
    private static final String ATTRIBUTES = "attributes";
    private static final String AUTOCOMMIT_ATTRIBUTE = "autocommit";
    private static final String CURRENT_SCHEMA = "currentSchema";
    private static final String READ_ONLY = "readOnly";
    private static final String MAX_READ_LAG_TRANSACTIONS = "maxReadLagTransactions";
    private final ConnectionSettings settings;
    private final GatewaySession session;
    private final Properties clientInfo = new Properties();
    private volatile boolean closed;
    private boolean autocommit = true;
    private SQLWarning warnings;
    private boolean readOnly;

    private SgcConnection(final ConnectionSettings settings, final GatewaySession session) {
        this.settings = settings;
        this.session = session;
        this.clientInfo.setProperty("ApplicationName", settings.applicationName());
    }

    /**
     * @param settings the connection settings
     * @return the logged-in connection
     * @throws SQLException when the gateway cannot be reached or the login is refused
     */
    static SgcConnection open(final ConnectionSettings settings) throws SQLException {
        return open(settings, address -> WebSocketTransport.connect(settings, address));
    }

    /**
     * @param settings  the connection settings
     * @param transport the open connection to the gateway
     * @return the logged-in connection, with the URL's schema and read-only setting
     * @throws SQLException when the login or a setting is refused
     */
    static SgcConnection open(final ConnectionSettings settings, final Transport transport) throws SQLException {
        return open(settings, address -> transport);
    }

    /**
     * @param settings the connection settings
     * @param opener   opens a connection to one of the URL's hosts, the first that can be reached, and again after a
     *                 drop
     * @return the logged-in connection, with the URL's schema and read-only setting
     * @throws SQLException when no host can be reached, or the login or a setting is refused
     */
    static SgcConnection open(final ConnectionSettings settings, final GatewaySession.Opener opener)
            throws SQLException {
        final GatewaySession session = GatewaySession.logIn(settings, opener);
        final SgcConnection connection = new SgcConnection(settings, session);
        final ObjectNode attributes = Json.MAPPER.createObjectNode();
        settings.currentSchema().ifPresent(schema -> attributes.put(CURRENT_SCHEMA, schema));
        if (settings.readOnly()) {
            attributes.put(READ_ONLY, true);
        }
        settings.maxReadLagTransactions().ifPresent(lag -> attributes.put(MAX_READ_LAG_TRANSACTIONS, lag));
        try {
            if (!attributes.isEmpty()) {
                connection.setAttributes(attributes);
            }
            connection.readOnly = settings.readOnly();
        } catch (final SQLException exception) {
            connection.close();
            throw exception;
        }
        return connection;
    }

    ConnectionSettings settings() {
        return this.settings;
    }

    GatewaySession session() {
        return this.session;
    }

    private JsonNode setAttributes(final ObjectNode attributes) throws SQLException {
        return this.session.setAttributes(attributes);
    }

    void open() throws SQLException {
        if (this.closed) {
            throw new SQLException(ErrorMessage.error("E-JDBC-8").message("The connection is closed.")
                    .mitigation("Open a new connection.").toString(), "08003");
        }
    }

    @Override
    public Statement createStatement() throws SQLException {
        open();
        return new SgcStatement(this);
    }

    @Override
    public Statement createStatement(final int type, final int concurrency) throws SQLException {
        check(type, concurrency);
        return createStatement();
    }

    @Override
    public Statement createStatement(final int type, final int concurrency, final int holdability)
            throws SQLException {
        return createStatement(type, concurrency);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql) throws SQLException {
        open();
        return new SgcPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql, final int type, final int concurrency)
            throws SQLException {
        check(type, concurrency);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql, final int type, final int concurrency,
            final int holdability) throws SQLException {
        return prepareStatement(sql, type, concurrency);
    }

    private static void check(final int type, final int concurrency) throws SQLException {
        if (type != ResultSet.TYPE_FORWARD_ONLY || concurrency != ResultSet.CONCUR_READ_ONLY) {
            throw Unsupported.feature("a result set other than forward-only and read-only");
        }
    }

    @Override
    public String nativeSQL(final String sql) {
        return sql;
    }

    @Override
    public void setAutoCommit(final boolean on) throws SQLException {
        open();
        if (on != this.autocommit) {
            setAttributes(Json.MAPPER.createObjectNode().put(AUTOCOMMIT_ATTRIBUTE, on));
            this.autocommit = on;
        }
    }

    @Override
    public boolean getAutoCommit() throws SQLException {
        open();
        return this.autocommit;
    }

    @Override
    public void commit() throws SQLException {
        open();
        if (!this.autocommit) {
            this.session.answer(Json.command("commit"));
        }
    }

    @Override
    public void rollback() throws SQLException {
        open();
        if (!this.autocommit) {
            this.session.answer(Json.command("rollback"));
        }
    }

    /** Asks the gateway to cancel the statement that runs now, from any thread. */
    void cancel() {
        if (!this.closed) {
            this.session.send(Json.command("cancel"));
        }
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            this.session.close();
        }
    }

    @Override
    public void abort(final Executor executor) throws SQLException {
        if (executor == null) {
            throw new SQLException(ErrorMessage.error("E-JDBC-9").message("Connection.abort needs an executor.")
                    .mitigation("Pass an executor.").toString(), "22023");
        }
        executor.execute(this::close);
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public boolean isValid(final int timeout) throws SQLException {
        if (timeout < 0) {
            throw new SQLException(ErrorMessage.error("E-JDBC-10")
                    .message("The timeout {{timeout}} is negative.", timeout).mitigation("Pass 0 or more seconds.")
                    .toString(), "22023");
        }
        if (this.closed || !this.session.isOpen()) {
            return false;
        }
        try {
            this.session.answer(Json.command("getAttributes"));
            return true;
        } catch (final SQLException exception) {
            return false;
        }
    }

    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        open();
        return SgcDatabaseMetaData.of(this);
    }

    @Override
    public void setReadOnly(final boolean on) throws SQLException {
        open();
        if (on != this.readOnly) {
            setAttributes(Json.MAPPER.createObjectNode().put(READ_ONLY, on));
            this.readOnly = on;
        }
    }

    @Override
    public boolean isReadOnly() throws SQLException {
        open();
        return this.readOnly;
    }

    @Override
    public void setCatalog(final String catalog) {
        // As in PostgreSQL's driver: the catalog is the database of the connection, which a session cannot change.
    }

    @Override
    public String getCatalog() throws SQLException {
        open();
        return this.settings.database();
    }

    @Override
    public void setSchema(final String schema) throws SQLException {
        open();
        setAttributes(Json.MAPPER.createObjectNode().put(CURRENT_SCHEMA, schema));
    }

    @Override
    public String getSchema() throws SQLException {
        open();
        final JsonNode schema = this.session.answer(Json.command("getAttributes")).path(ATTRIBUTES)
                .path(CURRENT_SCHEMA);
        return schema.isNull() || schema.isMissingNode() ? null : schema.asString();
    }

    @Override
    public void setTransactionIsolation(final int level) throws SQLException {
        open();
        if (level != TRANSACTION_READ_COMMITTED) {
            throw Unsupported.feature("Connection.setTransactionIsolation(" + level + ")");
        }
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        open();
        return TRANSACTION_READ_COMMITTED;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        open();
        this.warnings = GatewaySession.chained(this.warnings, this.session.takeWarnings());
        return this.warnings;
    }

    @Override
    public void clearWarnings() {
        this.session.takeWarnings();
        this.warnings = null;
    }

    @Override
    public void setHoldability(final int holdability) throws SQLException {
        if (holdability != ResultSet.HOLD_CURSORS_OVER_COMMIT) {
            throw Unsupported.feature("Connection.setHoldability(" + holdability + ")");
        }
    }

    @Override
    public int getHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public Map<String, Class<?>> getTypeMap() {
        return Map.of();
    }

    @Override
    public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
        this.clientInfo.setProperty(name, value);
    }

    @Override
    public void setClientInfo(final Properties properties) throws SQLClientInfoException {
        this.clientInfo.putAll(properties);
    }

    @Override
    public String getClientInfo(final String name) {
        return this.clientInfo.getProperty(name);
    }

    @Override
    public Properties getClientInfo() {
        final Properties copy = new Properties();
        copy.putAll(this.clientInfo);
        return copy;
    }

    @Override
    public int getNetworkTimeout() {
        return 0;
    }

    @Override
    public <T> T unwrap(final Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw Unsupported.feature("Connection.unwrap(" + type.getName() + ")");
    }

    @Override
    public boolean isWrapperFor(final Class<?> type) {
        return type.isInstance(this);
    }
}
