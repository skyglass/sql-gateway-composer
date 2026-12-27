package net.skycomposer.sgc.gateway.intake.internal.adapter.websocket;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.jetty.server.Server;
import org.springframework.context.ApplicationContext;

import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.gateway.ProtocolTls;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.access.RecordingLog;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralProtocolSessionServerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.domain.NeutralProtocolAdmission;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * A WebSocket instance of a scenario's own, on a free port beside the shared application: the real connector and use
 * case with the application's references and provider endpoints, and the scenario's keeper, allowed origins, message
 * size limit, token logins, and providers, so that a scenario can fill, drain, and stand in for them without touching
 * the shared application.
 */
public final class OwnWebSocketInstance implements AutoCloseable {
    private static final TestCertificateAuthority CERTIFICATES = TestCertificateAuthority.shared();

    private final Server server = new Server();
    private final WebSocketConnector connector;
    private final ProtocolSessionKeeperUseCase keeper;
    private final List<String> operatorLog = new CopyOnWriteArrayList<>();
    private final int port;

    /**
     * @param application the shared application, whose references and provider endpoints the instance uses
     * @param keeper      the instance's own keeper
     * @param options     the scenario's installation and stand-ins
     */
    public OwnWebSocketInstance(final ApplicationContext application, final ProtocolSessionKeeperUseCase keeper,
            final Options options) {
        this.keeper = keeper;
        final NeutralProtocolSessionServerUseCase sessionServer = new NeutralProtocolSessionServerUseCase(
                new NeutralProtocolAdmission(options.allowedOrigins(),
                        new TreeSet<>(NeutralProtocolSessionServerUseCase.SERVED_VERSIONS)),
                application.getBean(ReferenceDatabases.class),
                application.getEnvironment().getRequiredProperty("sgc.gateway.default-reference"),
                new NeutralProtocolSessionServerUseCase.Collaborators(options.providers(),
                        application.getBean(ProviderEndpoints.class), options.tokenLogins()),
                new RecordingLog(this.operatorLog));
        this.connector = new WebSocketConnector(sessionServer, keeper, ProtocolTls.server(
                Secret.of(base64Keystore()), Secret.of(CERTIFICATES.keystorePassword())),
                new WebSocketConnector.Settings(0, options.maxMessageSize(), 4_194_304, Duration.ofMinutes(5)));
        this.connector.decideStatements(Optional.ofNullable(application.getBeanProvider(ProtocolSession.class)
                .getIfAvailable()));
        this.connector.routeReads(Optional.ofNullable(application.getBeanProvider(
                net.skycomposer.sgc.gateway.intake.application.service.StatementRouterUseCase.class).getIfAvailable()));
        this.connector.customize(this.server);
        try {
            this.server.start();
        } catch (final Exception exception) {
            throw new IllegalStateException("The scenario's own WebSocket instance did not start.", exception);
        }
        this.connector.start();
        this.port = this.connector.port();
    }

    /**
     * What a scenario installs and stands in for.
     *
     * @param allowedOrigins the browser origins the installation allows
     * @param maxMessageSize the largest message a client may send, in bytes
     * @param tokenLogins    the gateway's admission of token logins
     * @param providers      the installed database providers
     */
    public record Options(Set<String> allowedOrigins, long maxMessageSize, TokenLogins tokenLogins,
            DatabaseProviderLoader providers) {
    }

    /** @return the port the instance started on, also after the drain closed it */
    public int port() {
        return this.port;
    }

    /** @return completes when the drain that this starts ended every session, as Spring's shutdown waits for it */
    public CompletableFuture<Void> drain() {
        this.connector.stop();
        this.keeper.drain();
        return this.keeper.drained();
    }

    /**
     * Runs the instance's idle cursor job once, as its scheduler would (ADR-187).
     *
     * @param now the time to measure the sessions' idleness at
     */
    public void releaseIdleResults(final java.time.Instant now) {
        this.connector.releaseIdleResults(now);
    }

    /** @return what the instance told the operator, recorded instead of printed */
    public List<String> operatorLog() {
        return List.copyOf(this.operatorLog);
    }

    @Override
    public void close() {
        try {
            this.server.stop();
        } catch (final Exception exception) {
            throw new IllegalStateException("The scenario's own WebSocket instance did not stop.", exception);
        }
    }

    private static String base64Keystore() {
        try {
            return Base64.getMimeEncoder().encodeToString(Files.readAllBytes(CERTIFICATES.serverKeystore()));
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
