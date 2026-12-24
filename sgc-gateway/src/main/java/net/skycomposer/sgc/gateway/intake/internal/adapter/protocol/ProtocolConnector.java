package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import java.security.cert.Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginKind;
import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.ReferenceEndpoint;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.PasswordAdmission;
import net.skycomposer.sgc.database.spi.TokenAdmission;
import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.database.spi.WireProtocolServer;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.DeadLetterNotices;
import net.skycomposer.sgc.gateway.ProtocolTls;
import net.skycomposer.sgc.gateway.SecretReference;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ClientSessionOpenerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.StatementForwarderUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.ClientTransaction;
import net.skycomposer.sgc.gateway.intake.domain.OwnAsynchronousWrites;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;

/**
 * The database's wire protocol on its own port ({@code sgc.gateway.protocol.port}, 5432 by default), as a connector
 * of the instance's Jetty server, beside its HTTP connector (ADR-57, ADR-75): the database's plugin reads each
 * connection's opening, the connector ends the client's TLS with the reference database's own certificate (ADR-161),
 * and the plugin serves the session with the gateway's decisions as its {@link ProtocolSession}. The sessions run on
 * the connector's own virtual threads, apart from Jetty's request limit, and the keeper leases each one up to the
 * instance's session limit (ADR-181). The connector exists when a key store is configured; without one the instance
 * serves only its HTTP API.
 */
@PrimaryAdapter
@Component
@ConditionalOnProperty("sgc.gateway.protocol.keystore")
class ProtocolConnector implements JettyServerCustomizer, ProtocolSession {
    static final String CONNECTOR = "sgc-protocol";
    /** The connector's own threads beside the two of each session: its acceptor, selector, and drain. */
    static final int OWN_THREADS = 64;

    private final WireProtocolServer protocol;
    private final ClientSessionOpenerUseCase opener;
    private final StatementForwarderUseCase forwarder;
    private DeadLetterNotices deadLetters = transactionIds -> List.of();
    private final ProtocolGatewayStatements gatewayStatements;
    private final TokenLogins tokenLogins;
    private final ProtocolSessionKeeperUseCase keeper;
    private final SSLContext clientTls;
    private final SSLContext referenceTls;
    private final DatabaseKeyCheck keyCheck;
    private final int configuredPort;
    private final Duration loginTimeout;
    private final Duration idleTimeout;
    private final VirtualThreadPool threads;
    private final AtomicReference<ServerConnector> serverConnector = new AtomicReference<>();

    @Autowired
    @SuppressWarnings("java:S107") // one setting each, as Spring injects them
    ProtocolConnector(final ClientSessionOpenerUseCase opener, final StatementForwarderUseCase forwarder,
            final GatewayStatementParser parser, final SchemaDeclarerUseCase declarer,
            final SchemaListerUseCase lister, final TokenLogins tokenLogins,
            final ProtocolSessionKeeperUseCase keeper, final SecretStore secrets, @Value("${sgc.gateway.database}") final String database,
            @Value("${sgc.gateway.protocol.port:5432}") final int port,
            @Value("${sgc.gateway.protocol.keystore}") final String keystore,
            @Value("${sgc.gateway.protocol.keystore-password}") final String keystorePassword,
            @Value("${sgc.gateway.protocol.upstream-trust}") final String upstreamTrust,
            @Value("${sgc.gateway.protocol.login-timeout:10s}") final Duration loginTimeout,
            @Value("${sgc.gateway.protocol.idle-timeout:1h}") final Duration idleTimeout,
            final DeadLetterNotices deadLetters, final AsynchronousOutcomes outcomes,
            final LongReadRunnerUseCase longReads, final ExclusiveSchemaDeclarerUseCase exclusive,
            final ReplicatedWritePinnerUseCase pinner, final DeadLetterRetries retries) {
        this(opener, forwarder, new ProtocolGatewayStatements(parser, declarer, lister, outcomes, longReads, exclusive,
                pinner, retries),
                tokenLogins, keeper, plugin(database, ServiceLoader.load(WireProtocolServer.class)),
                ProtocolTls.server(secrets.read(SecretReference.parse(keystore)),
                        secrets.read(SecretReference.parse(keystorePassword))),
                ProtocolTls.trusting(secrets.read(SecretReference.parse(upstreamTrust))), port,
                new Timeouts(loginTimeout, idleTimeout),
                new DatabaseKeyCheck(ProtocolTls.presentedKey(secrets.read(SecretReference.parse(keystore)),
                        secrets.read(SecretReference.parse(keystorePassword))),
                        System.getLogger(ProtocolConnector.class.getName())));
        this.deadLetters = deadLetters;
    }

    @SuppressWarnings("java:S107")
    ProtocolConnector(final ClientSessionOpenerUseCase opener, final StatementForwarderUseCase forwarder,
            final ProtocolGatewayStatements gatewayStatements, final TokenLogins tokenLogins,
            final ProtocolSessionKeeperUseCase keeper, final WireProtocolServer protocol, final SSLContext clientTls, final SSLContext referenceTls,
            final int port, final Timeouts timeouts, final DatabaseKeyCheck keyCheck) {
        this.keyCheck = keyCheck;
        this.opener = opener;
        this.forwarder = forwarder;
        this.gatewayStatements = gatewayStatements;
        this.tokenLogins = tokenLogins;
        this.keeper = keeper;
        // two threads per session, one per direction
        this.threads = new VirtualThreadPool(2 * keeper.rules().sessionLimit() + OWN_THREADS);
        this.protocol = protocol;
        this.clientTls = clientTls;
        this.referenceTls = referenceTls;
        this.configuredPort = port;
        this.loginTimeout = timeouts.login();
        this.idleTimeout = timeouts.idle();
        this.threads.setName("sgc-protocol-");
    }

    /**
     * @param login how long connecting to the reference database and its login may take
     * @param idle  how long a session may stay idle before the connector closes it
     */
    record Timeouts(Duration login, Duration idle) {
    }

    static WireProtocolServer plugin(final String database, final Iterable<WireProtocolServer> plugins) {
        for (final WireProtocolServer plugin : plugins) {
            if (plugin.name().equals(database)) {
                return plugin;
            }
        }
        throw new IllegalStateException(ErrorMessage.error("E-SGC-27")
                .message("No database plugin serves the wire protocol of {{database}}.", database)
                .mitigation("Put the plugin of {{database}} on the class path, or set sgc.gateway.database to the "
                        + "name of a plugin that is there.", database)
                .toString());
    }

    /** Adds the protocol's connector to the instance's Jetty server, which starts and stops it with HTTP. */
    @Override
    // [impl -> dsn~wire-protocol-through-plugin~1]
    public void customize(final Server server) {
        final ProtocolSessionConnection.Factory sessions = new ProtocolSessionConnection.Factory(this.protocol, this,
                this.idleTimeout);
        final SslConnectionFactory tls = new SslConnectionFactory(
                new ApplicationProtocolTls(this.clientTls, this.protocol.applicationProtocols()),
                ProtocolSessionConnection.PROTOCOL);
        final ServerConnector added = new ServerConnector(server, this.threads, null, null, -1, -1,
                new ProtocolOpeningConnection.Factory(this.protocol, tls, sessions), tls, sessions);
        added.setName(CONNECTOR);
        added.setPort(this.configuredPort);
        added.setIdleTimeout(this.idleTimeout.toMillis());
        server.addConnector(added);
        this.serverConnector.set(added);
    }

    /**
     * Stops accepting connections, while the open ones go on: Traefik's TCP health check then finds the port closed
     * and sends new sessions to the other instances (ADR-133). Jetty opens the port again when it starts again.
     */
    void stopAccepting() {
        final ServerConnector connector = this.serverConnector.get();
        if (connector != null) {
            connector.close();
        }
    }

    /** @return the port the connector listens on, also when it was configured as 0 */
    int port() {
        return this.serverConnector.get().getLocalPort();
    }

    @Override
    public SSLContext referenceTls() {
        return this.referenceTls;
    }

    @Override
    public Executor threads() {
        return this.threads;
    }

    @Override
    public Duration loginTimeout() {
        return this.loginTimeout;
    }

    @Override
    public ReferenceEndpoint open(final String database) {
        return endpoint(this.opener.open(database));
    }

    @Override
    public List<ReferenceEndpoint> references() {
        return this.opener.references().stream().map(ProtocolConnector::endpoint).toList();
    }

    @Override
    public ClientStatements statements(final String reference) {
        return new SessionStatements(this.forwarder, reference, this.deadLetters);
    }

    /** The gateway's decisions on one client session's statements, which keep its transaction between them. */
    private static final class SessionStatements implements ClientStatements {
        /** How many of its asynchronous transactions a session waits for a dead letter of at most. */
        static final int WATCHED_TRANSACTIONS = 1_000;

        private final StatementForwarderUseCase forwarder;
        private final String reference;
        private final DeadLetterNotices deadLetters;
        private final Set<String> written = new LinkedHashSet<>();
        private ClientTransaction transaction = ClientTransaction.none();
        private OwnAsynchronousWrites own = OwnAsynchronousWrites.none();
        private final List<String> warnings = new ArrayList<>();

        SessionStatements(final StatementForwarderUseCase forwarder, final String reference,
                final DeadLetterNotices deadLetters) {
            this.forwarder = forwarder;
            this.reference = reference;
            this.deadLetters = deadLetters;
        }

        @Override
        public synchronized List<String> notices() {
            final List<String> notices = new ArrayList<>(this.warnings);
            this.warnings.clear();
            if (this.written.isEmpty()) {
                return List.copyOf(notices);
            }
            final List<DeadLetterNotices.Notice> taken = this.deadLetters.take(this.written);
            taken.forEach(notice -> this.written.remove(notice.transactionId()));
            taken.stream().map(DeadLetterNotices.Notice::warning).forEach(notices::add);
            return List.copyOf(notices);
        }

        private synchronized void warn(final String warning) {
            this.warnings.add(warning);
        }

        private synchronized void wrote(final String transactionId) {
            this.written.add(transactionId);
            if (this.written.size() > WATCHED_TRANSACTIONS) {
                this.written.remove(this.written.iterator().next());
            }
        }

        @Override
        public Optional<GatewayAnswer> decide(final ClientStatement statement, final SessionSearchPath searchPath,
                final SessionRole role) {
            return decide(statement, searchPath, role, SessionSettings.none());
        }

        @Override
        public Optional<GatewayAnswer> decide(final ClientStatement statement, final SessionSearchPath searchPath,
                final SessionRole role, final SessionSettings settings) {
            final ClientSession session = new ClientSession(this.reference, searchPath.schema());
            final StatementForwarderUseCase.Decided admitted = statement.parameters().isPresent()
                    ? this.forwarder.buffer(statement, session, role, searchPath, this.transaction)
                    : this.forwarder.admit(statement, session, role, searchPath, this.transaction, settings);
            final StatementForwarderUseCase.Awaiting awaited = this.forwarder.awaitOwnWrites(admitted, this.own);
            final StatementForwarderUseCase.Decided decided = awaited.decided();
            this.own = awaited.own();
            this.transaction = decided.transaction();
            decided.written().ifPresent(this::wrote);
            awaited.warning().ifPresent(this::warn);
            return decided.answer();
        }
    }

    @Override
    public Optional<List<String>> describeGatewayStatement(final String statement) {
        return this.gatewayStatements.describe(statement);
    }

    @Override
    public Optional<GatewayAnswer> gatewayStatement(final String statement, final String sessionSchema,
            final String reference, final ClientSessionAccess session) {
        return this.gatewayStatements.answer(statement, new ClientSession(reference, sessionSchema), session);
    }

    @Override
    public SessionLease leaseSession() {
        return this.keeper.lease(this.protocol.name());
    }

    @Override
    public void referenceCertificate(final String reference, final Certificate certificate) {
        this.keyCheck.check(reference, certificate);
    }

    @Override
    public void loginEnded(final LoginKind kind, final boolean accepted) {
        this.keeper.loginEnded(this.protocol.name(), kind, accepted);
    }

    @Override
    public PasswordAdmission admitPasswordLogin(final String user) {
        return this.tokenLogins.admitPasswordLogin(user);
    }

    @Override
    public TokenAdmission admitTokenLogin(final String user, final String password) {
        return this.tokenLogins.admit(user, password);
    }

    private static ReferenceEndpoint endpoint(final ReferenceDatabase reference) {
        return new ReferenceEndpoint(reference.name(), reference.host(), reference.port(), reference.database());
    }

    /**
     * The client's TLS with the reference database's certificate, which agrees on the protocol's application protocol
     * (ALPN) when the client offers it, as direct TLS requires.
     */
    static final class ApplicationProtocolTls extends SslContextFactory.Server {
        private final List<String> applicationProtocols;

        ApplicationProtocolTls(final SSLContext context, final List<String> applicationProtocols) {
            setSslContext(context);
            this.applicationProtocols = List.copyOf(applicationProtocols);
        }

        @Override
        // [impl -> dsn~database-certificate-at-the-gateway~1]
        public void customize(final SSLEngine engine) {
            super.customize(engine);
            engine.setHandshakeApplicationProtocolSelector((handshake, offered) -> offered.stream()
                    .filter(this.applicationProtocols::contains).findFirst().orElse(null));
        }
    }
}
