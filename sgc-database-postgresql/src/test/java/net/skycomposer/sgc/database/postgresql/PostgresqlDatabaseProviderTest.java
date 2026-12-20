package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderCapability;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ReferenceEndpoint;
import net.skycomposer.sgc.identity.spi.AccessToken;

/**
 * The PostgreSQL provider logs PostgreSQL's JDBC driver in through the login shim, against the scripted reference
 * database: the shim answers OAUTHBEARER with the client's token (DB-8) and passes refusals on unchanged.
 */
class PostgresqlDatabaseProviderTest {
    private final PostgresqlDatabaseProvider provider = new PostgresqlDatabaseProvider();
    private FakeReferenceDatabase database;

    @BeforeEach
    void start() throws Exception {
        this.database = new FakeReferenceDatabase();
        this.database.letLogInWithTokens();
    }

    @AfterEach
    void stop() throws Exception {
        this.database.close();
    }

    @Test
    void offersEveryCapabilityAndItsPlugInParts() {
        assertThat(this.provider.name()).isEqualTo("postgresql");
        assertThat(this.provider.capabilities()).contains(ProviderCapability.TOKEN_LOGIN,
                ProviderCapability.NATIVE_WIRE_PROTOCOL, ProviderCapability.CHANGE_CAPTURE);
        assertThat(this.provider.nativeTransactionLogReader()).isPresent();
        assertThat(this.provider.ownCommitMarker()).isPresent();
        assertThat(this.provider.captureReadiness()).isPresent();
        assertThat(this.provider.sharesConnectionsBetweenTransactions()).isFalse();
        assertThat(this.provider.wireProtocolServer()).isPresent();
        assertThat(this.provider.statementAnalyzer()).isPresent();
        assertThat(this.provider.sqlDialect()).isPresent();
    }

    // [utest -> dsn~pluggable-database-providers~1]
    @Test
    void logsInWithTheClientsTokenThroughTheShim() throws ProviderException {
        final ProviderSession session = this.provider.open(endpoint(this.database.port()),
                new LoginCredentials.Token("teller", AccessToken.of("valid")));
        assertThat(this.database.received()).contains("p bearer valid");
        assertThat(this.database.database()).isEqualTo("bank");
        session.close();
    }

    @Test
    void passesTheDatabasesRefusalOfATokenOn() {
        final ProviderException refusal = catchThrowableOfType(ProviderException.class, () -> this.provider.open(
                endpoint(this.database.port()), new LoginCredentials.Token("teller", AccessToken.of("expired"))));
        assertThat(refusal.sqlState()).isEqualTo("28000");
        assertThat(refusal.getMessage()).contains("OAuth bearer authentication failed").doesNotContain("expired");
    }

    @Test
    void refusesWhenTheDatabaseCannotBeReached() throws Exception {
        final int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        final ProviderException refusal = catchThrowableOfType(ProviderException.class, () -> this.provider.open(
                endpoint(closed), new LoginCredentials.Password("teller", "secret".toCharArray())));
        assertThat(refusal.sqlState()).isEqualTo("08006");
        assertThat(refusal.getMessage()).contains("E-PG-3", "cannot be reached");
    }

    @Test
    void knowsNoSessionThatWasNotRegistered() {
        final Properties properties = new Properties();
        properties.setProperty("socketFactoryArg", "unknown");
        assertThat(catchThrowableOfType(IllegalStateException.class,
                () -> new PostgresqlLoginShim.SocketFactory(properties))).hasMessageContaining("knows no session");
        final String key = PostgresqlLoginShim.register(endpoint(1), new LoginCredentials.Password("teller",
                "secret".toCharArray()));
        properties.setProperty("socketFactoryArg", key);
        final PostgresqlLoginShim.SocketFactory factory = new PostgresqlLoginShim.SocketFactory(properties);
        assertThat(catchThrowableOfType(UnsupportedOperationException.class, () -> factory.createSocket("db", 1)))
                .isNotNull();
        assertThat(catchThrowableOfType(UnsupportedOperationException.class,
                () -> factory.createSocket("db", 1, null, 0))).isNotNull();
        assertThat(catchThrowableOfType(UnsupportedOperationException.class,
                () -> factory.createSocket((java.net.InetAddress) null, 1))).isNotNull();
        assertThat(catchThrowableOfType(UnsupportedOperationException.class,
                () -> factory.createSocket((java.net.InetAddress) null, 1, null, 0))).isNotNull();
        PostgresqlLoginShim.forget(key);
    }

    private static ProviderEndpoint endpoint(final int port) {
        return new ProviderEndpoint(new ReferenceEndpoint("rewind-bank", "localhost", port, "bank"),
                TestTls.trusting(), Duration.ofSeconds(5));
    }
}
