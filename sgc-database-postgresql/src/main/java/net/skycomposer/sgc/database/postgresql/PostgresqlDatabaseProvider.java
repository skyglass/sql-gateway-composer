package net.skycomposer.sgc.database.postgresql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import org.postgresql.Driver;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader;
import net.skycomposer.sgc.database.spi.OwnCommitMarker;
import net.skycomposer.sgc.database.spi.ProviderCapability;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultTables;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.ReferenceEndpoint;
import net.skycomposer.sgc.database.spi.SqlDialect;
import net.skycomposer.sgc.database.spi.StatementAnalyzer;
import net.skycomposer.sgc.database.spi.StructureCatalog;
import net.skycomposer.sgc.database.spi.WireProtocolServer;

/**
 * The PostgreSQL provider (ADR-151): sessions on PostgreSQL's own JDBC driver, logged in through the login shim with a
 * password or the client's token (DB-8), and the plugin's wire protocol, grammar, and dialect as its optional parts.
 */
public final class PostgresqlDatabaseProvider implements DatabaseProvider {
    /** The provider's name, also its addresses' scheme. */
    public static final String SCHEME = "postgresql";
    private static final String DISABLE = "disable";
    /** PostgreSQL's driver reports these as TIME and TIMESTAMP, and refuses to read them without their offset. */
    private static final java.util.Set<String> ZONED_TYPE_NAMES = java.util.Set.of("timestamptz", "timetz");
    private static final Driver DRIVER = new Driver();

    @Override
    public String name() {
        return SCHEME;
    }

    @Override
    public Set<ProviderCapability> capabilities() {
        return EnumSet.allOf(ProviderCapability.class);
    }

    // [impl -> dsn~pluggable-database-providers~1]
    @Override
    public ProviderSession open(final ProviderEndpoint endpoint, final LoginCredentials login)
            throws ProviderException {
        final PostgresqlLogApplier.Connected connected = connect(endpoint, login);
        return new JdbcProviderSession(connected.connection(), connected.release(), ZONED_TYPE_NAMES,
                PostgresqlDatabaseProvider::settings, PostgresqlParameterMarkers::numbered);
    }

    /**
     * @param connection a session's connection
     * @return the settings a pinned write keeps, as PostgreSQL reported them to the driver (ADR-214)
     * @throws SQLException when the connection is not PostgreSQL's driver's
     */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    static SessionSettings settings(final Connection connection) throws SQLException {
        final java.util.Map<String, String> reported = connection.unwrap(org.postgresql.PGConnection.class)
                .getParameterStatuses();
        final java.util.Map<String, String> kept = new java.util.TreeMap<>();
        for (final String name : PostgresqlSessionRelay.SETTINGS) {
            if (reported.get(name) != null) {
                kept.put(name, reported.get(name));
            }
        }
        return SessionSettings.of(kept);
    }

    private static PostgresqlLogApplier.Connected connect(final ProviderEndpoint endpoint,
            final LoginCredentials login) throws ProviderException {
        final String key = PostgresqlLoginShim.register(endpoint, login);
        final ReferenceEndpoint reference = endpoint.reference();
        final Properties properties = new Properties();
        properties.setProperty("user", login.user());
        if (login instanceof LoginCredentials.Password password) {
            properties.setProperty("password", new String(password.password().value()));
        }
        // the shim encrypts and verifies the database; the driver talks to the shim in memory
        properties.setProperty("sslmode", DISABLE);
        properties.setProperty("gssEncMode", DISABLE);
        properties.setProperty("channelBinding", DISABLE);
        properties.setProperty("socketFactory", PostgresqlLoginShim.SocketFactory.class.getName());
        properties.setProperty("socketFactoryArg", key);
        properties.setProperty("loginTimeout", String.valueOf(Math.max(1, endpoint.loginTimeout().toSeconds())));
        properties.setProperty("ApplicationName", "sgc-gateway");
        try {
            final Connection connection = DRIVER.connect("jdbc:postgresql://" + reference.host() + ":"
                    + reference.port() + "/" + reference.database(), properties);
            return new PostgresqlLogApplier.Connected(connection, () -> PostgresqlLoginShim.forget(key));
        } catch (final SQLException exception) {
            PostgresqlLoginShim.forget(key);
            throw refused(exception);
        }
    }

    /** @return the shim's refusal with its error code when the database could not be reached, the database's otherwise */
    private static ProviderException refused(final SQLException exception) {
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().startsWith("E-PG-")) {
                return new ProviderException(PostgresqlWireProtocolServer.CONNECTION_FAILURE, cause.getMessage(),
                        exception);
            }
        }
        return JdbcProviderSession.refused(exception);
    }

    @Override
    public Optional<WireProtocolServer> wireProtocolServer() {
        return Optional.of(new PostgresqlWireProtocolServer());
    }

    @Override
    public Optional<StatementAnalyzer> statementAnalyzer() {
        return Optional.of(new PostgresqlStatementAnalyzer());
    }

    @Override
    public Optional<SqlDialect> sqlDialect() {
        return Optional.of(new PostgresqlDialect());
    }

    @Override
    public Optional<StructureCatalog> structureCatalog() {
        return Optional.of(new PostgresqlStructureCatalog());
    }

    @Override
    public Optional<ResultTables> resultTables() {
        return Optional.of(new PostgresqlResultTables());
    }

    @Override
    public Optional<LogApplier> logApplier() {
        return Optional.of(new PostgresqlLogApplier(PostgresqlDatabaseProvider::connect));
    }

    // [impl -> dsn~change-capture-through-provider-parts~1]
    @Override
    public Optional<NativeTransactionLogReader> nativeTransactionLogReader() {
        return Optional.of(new PostgresqlNativeTransactionLogReader(PostgresqlDatabaseProvider::connect));
    }

    // [impl -> dsn~change-capture-through-provider-parts~1]
    @Override
    public Optional<OwnCommitMarker> ownCommitMarker() {
        return Optional.of(new PostgresqlOwnCommitMarker());
    }

    // [impl -> dsn~change-capture-through-provider-parts~1]
    @Override
    public Optional<CaptureReadiness> captureReadiness() {
        return Optional.of(new PostgresqlCaptureReadiness(PostgresqlDatabaseProvider::connect));
    }
}
