package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.net.ssl.SSLContext;

import org.eclipse.jetty.server.Server;
import org.springframework.context.ApplicationContext;

import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.database.spi.WireProtocolServer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.ProtocolTls;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.access.RecordingLog;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.service.ClientSessionOpenerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.StatementForwarderUseCase;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * A protocol instance of a scenario's own, on a free port beside the shared application: the real connector, the
 * PostgreSQL plugin, and the application's use cases, with a keeper of the scenario's session limit and drain timeout,
 * so that a scenario can fill it and drain it without touching the shared connector.
 */
public final class OwnProtocolInstance implements AutoCloseable {
    private static final TestCertificateAuthority DATABASES = TestCertificateAuthority.shared();

    private final Server server = new Server();
    private final ProtocolConnector connector;
    private final ProtocolDrain drain;
    private final int port;
    private final List<String> operatorLog = new CopyOnWriteArrayList<>();

    /**
     * An instance that presents the database's own certificate, as the shared connector does.
     *
     * @param application the shared application, whose use cases the instance uses
     * @param keeper      the instance's own keeper
     */
    public OwnProtocolInstance(final ApplicationContext application, final ProtocolSessionKeeperUseCase keeper) {
        this(application, keeper, DATABASES);
    }

    /**
     * @param application the shared application, whose use cases the instance uses
     * @param keeper      the instance's own keeper
     * @param presented   the authority whose server certificate the instance presents: the database's, or
     *                    {@link TestCertificateAuthority#gateways()} for a certificate of the gateway's own
     */
    public OwnProtocolInstance(final ApplicationContext application, final ProtocolSessionKeeperUseCase keeper,
            final TestCertificateAuthority presented) {
        final Secret keystore = Secret.of(base64Keystore(presented));
        final SSLContext clientTls = ProtocolTls.server(keystore, Secret.of(presented.keystorePassword()));
        final SSLContext referenceTls = ProtocolTls.trusting(Secret.of(read(DATABASES.caCertificate())));
        this.connector = new ProtocolConnector(application.getBean(ClientSessionOpenerUseCase.class),
                application.getBean(StatementForwarderUseCase.class),
                new ProtocolGatewayStatements(application.getBean(GatewayStatementParser.class),
                        application.getBean(SchemaDeclarerUseCase.class),
                        application.getBean(SchemaListerUseCase.class),
                        application.getBean(AsynchronousOutcomes.class),
                        application.getBean(LongReadRunnerUseCase.class),
                        application.getBean(net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase.class),
                        application.getBean(net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.class),
                        application.getBean(net.skycomposer.sgc.gateway.DeadLetterRetries.class)),
                application.getBean(TokenLogins.class), keeper,
                ProtocolConnector.plugin("postgresql", ServiceLoader.load(WireProtocolServer.class)), clientTls,
                referenceTls, 0, new ProtocolConnector.Timeouts(Duration.ofSeconds(10), Duration.ofMinutes(5)),
                new DatabaseKeyCheck(ProtocolTls.presentedKey(keystore, Secret.of(presented.keystorePassword())),
                        new RecordingLog(this.operatorLog)));
        this.connector.customize(this.server);
        this.drain = new ProtocolDrain(this.connector, keeper);
        try {
            this.server.start();
        } catch (final Exception exception) {
            throw new IllegalStateException("The scenario's own protocol instance did not start.", exception);
        }
        this.drain.start();
        // Jetty forgets the port when the drain closes it
        this.port = this.connector.port();
    }

    /** @return the port the instance started on, also after the drain closed it */
    public int port() {
        return this.port;
    }

    /** @return completes when the drain that this starts is done, as Spring's shutdown would wait for it */
    public CompletableFuture<Void> drain() {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        this.drain.stop(() -> done.complete(null));
        return done;
    }

    /** @return what the instance told the operator, recorded instead of printed */
    public List<String> operatorLog() {
        return List.copyOf(this.operatorLog);
    }

    /**
     * @param directory where to write the file
     * @return a PEM file with the roots of the databases' and the gateways' authorities, as a client trusts both
     */
    public static Path bothRoots(final Path directory) {
        try {
            Files.createDirectories(directory);
            final Path roots = directory.resolve("database-and-gateway-roots.pem");
            Files.writeString(roots, read(DATABASES.caCertificate()) + read(TestCertificateAuthority.gateways()
                    .caCertificate()));
            return roots;
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @Override
    public void close() {
        try {
            this.server.stop();
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        } catch (final Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String base64Keystore(final TestCertificateAuthority authority) {
        try {
            return Base64.getMimeEncoder().encodeToString(Files.readAllBytes(authority.serverKeystore()));
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
