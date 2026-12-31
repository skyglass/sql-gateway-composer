package net.skycomposer.sgc.gateway.intake.internal.adapter.websocket;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;

import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.eclipse.jetty.websocket.server.ServerUpgradeRequest;
import org.eclipse.jetty.websocket.server.ServerUpgradeResponse;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;
import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.gateway.ProtocolTls;
import net.skycomposer.sgc.gateway.SecretReference;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralProtocolSessionServerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.StatementRouterUseCase;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;

/**
 * The gateway's WebSocket protocol on its own port ({@code sgc.gateway.ws.port}, 8765 by default), as a connector of
 * the instance's Jetty server beside its HTTP connector, behind a Traefik TCP entry point of its own with TLS passed
 * through (ADR-152, ADR-181): the connector ends TLS with the gateway's own certificate, the key store of the
 * database's protocol (ADR-161), and serves only {@code /ws/v1}. Its sessions run on the connector's own virtual
 * threads and lease from the same keeper as the database's protocol; it stops accepting when the instance drains.
 */
@PrimaryAdapter
@Component
@ConditionalOnProperty("sgc.gateway.protocol.keystore")
class WebSocketConnector implements JettyServerCustomizer, SmartLifecycle {
    static final String CONNECTOR = "sgc-websocket";
    static final String PATH = "/ws/v1";
    /** The connector's own threads beside the one of each session: its acceptor, selector, and handshakes. */
    static final int OWN_THREADS = 64;

    private final NeutralProtocolSessionServerUseCase server;
    private final ProtocolSessionKeeperUseCase keeper;
    private final SSLContext tls;
    private final Settings settings;
    private final VirtualThreadPool threads;
    private final AtomicReference<ServerConnector> serverConnector = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final java.util.Set<WebSocketSession> sessions = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Autowired
    @SuppressWarnings("java:S107") // one setting each, as Spring injects them
    WebSocketConnector(final NeutralProtocolSessionServerUseCase server, final ProtocolSessionKeeperUseCase keeper,
            final SecretStore secrets, @Value("${sgc.gateway.protocol.keystore}") final String keystore,
            @Value("${sgc.gateway.protocol.keystore-password}") final String keystorePassword,
            @Value("${sgc.gateway.ws.port:8765}") final int port,
            @Value("${sgc.gateway.ws.max-message-size:1048576}") final long maxMessageSize,
            @Value("${sgc.gateway.ws.max-waiting-size:4194304}") final long maxWaitingSize,
            @Value("${sgc.gateway.ws.idle-timeout:1h}") final Duration idleTimeout,
            @Value("${sgc.gateway.ws.idle-cursor-timeout:30s}") final Duration idleCursorTimeout,
            @Value("${sgc.gateway.ws.idle-cursor-max-bytes:16777216}") final long idleCursorMaxBytes) {
        this(server, keeper, ProtocolTls.server(secrets.read(SecretReference.parse(keystore)),
                secrets.read(SecretReference.parse(keystorePassword))),
                new Settings(port, maxMessageSize, maxWaitingSize, idleTimeout, idleCursorTimeout,
                        idleCursorMaxBytes));
    }

    /**
     * Lets the gateway decide the statements of every session as on PostgreSQL's wire protocol (ADR-150): a session
     * of either protocol takes its decisions from the same {@link ProtocolSession}, which runs on the same condition.
     *
     * @param protocol the gateway's decisions for the sessions of a wire protocol
     */
    @Autowired
    void decideStatements(final Optional<ProtocolSession> protocol) {
        protocol.ifPresent(decisions -> {
            this.server.decideStatements(decisions::statements);
            this.server.answerGatewayStatements(decisions::gatewayStatement);
        });
    }

    /**
     * Lets the gateway route the reads of exclusive replicable virtual schemas to their databases (ADR-84).
     *
     * @param router routes each read
     */
    @Autowired
    void routeReads(final Optional<StatementRouterUseCase> router) {
        router.ifPresent(this.server::routeReads);
    }

    /**
     * @param server   logs clients in and admits their handshakes
     * @param keeper   leases the sessions
     * @param tls      the gateway's own certificate and key
     * @param settings the port, the message size limit, and the idle timeout
     */
    WebSocketConnector(final NeutralProtocolSessionServerUseCase server, final ProtocolSessionKeeperUseCase keeper,
            final SSLContext tls, final Settings settings) {
        this.server = server;
        this.keeper = keeper;
        this.tls = tls;
        this.settings = settings;
        this.threads = new VirtualThreadPool(keeper.rules().sessionLimit() + OWN_THREADS);
        this.threads.setName("sgc-websocket-connector-");
    }

    /**
     * @param port           the port, 0 for a free one
     * @param maxMessageSize the largest message a client may send, in bytes
     * @param maxWaitingSize the most bytes of a session's messages that may wait for their answers; above it the
     *                       connector stops reading the session's messages until answers went out
     * @param idleTimeout    how long a session may stay idle before the connector closes it
     * @param idleCursorTimeout  how long a session may send nothing before an open result of its autocommit gives up
     *                           its transaction (ADR-187)
     * @param idleCursorMaxBytes the most bytes of such a result's rest the gateway keeps in memory; above it the
     *                           result is closed
     */
    record Settings(int port, long maxMessageSize, long maxWaitingSize, Duration idleTimeout,
            Duration idleCursorTimeout, long idleCursorMaxBytes) {
        /**
         * @param port           the port, 0 for a free one
         * @param maxMessageSize the largest message a client may send, in bytes
         * @param maxWaitingSize the most bytes of a session's messages that may wait for their answers
         * @param idleTimeout    how long a session may stay idle before the connector closes it
         */
        Settings(final int port, final long maxMessageSize, final long maxWaitingSize, final Duration idleTimeout) {
            this(port, maxMessageSize, maxWaitingSize, idleTimeout, Duration.ofSeconds(30), 16L * 1024 * 1024);
        }
    }

    /** Adds the protocol's connector and serves {@code /ws/v1} on it alone; the other connectors keep their handler. */
    @Override
    // [impl -> dsn~database-neutral-protocol-over-websocket~1]
    // [impl -> dsn~websocket-connector-serves-any-host-name~1]
    public void customize(final Server jetty) {
        final SslContextFactory.Server serverTls = new SslContextFactory.Server();
        serverTls.setSslContext(this.tls);
        final HttpConfiguration configuration = new HttpConfiguration();
        configuration.addCustomizer(new SecureRequestCustomizer(false));
        final HttpConnectionFactory http = new HttpConnectionFactory(configuration);
        final ServerConnector added = new ServerConnector(jetty, this.threads, null, null, -1, -1,
                new SslConnectionFactory(serverTls, http.getProtocol()), http);
        added.setName(CONNECTOR);
        added.setPort(this.settings.port());
        added.setIdleTimeout(this.settings.idleTimeout().toMillis());
        jetty.addConnector(added);
        this.serverConnector.set(added);
        final WebSocketUpgradeHandler upgrades = WebSocketUpgradeHandler.from(jetty, container -> {
            container.setMaxTextMessageSize(this.settings.maxMessageSize());
            container.setIdleTimeout(this.settings.idleTimeout());
            container.addMapping(PATH, this::session);
        });
        jetty.setHandler(new ByConnector(jetty.getHandler(), upgrades));
    }

    /** Admits a handshake and creates its session, or refuses a browser origin the installation does not allow. */
    private Object session(final ServerUpgradeRequest request, final ServerUpgradeResponse response,
            final Callback callback) {
        final Optional<Refusal> refusal = this.server.handshake(Optional.ofNullable(request.getHeaders()
                .get("Origin")));
        if (refusal.isPresent()) {
            Response.writeError(request, response, callback, HttpStatus.FORBIDDEN_403, refusal.get().message());
            return null;
        }
        final WebSocketSession session = new WebSocketSession(this.server, this.keeper, this.settings, this.threads);
        this.sessions.add(session);
        return session;
    }

    /**
     * Releases the open results of the sessions that sent nothing for the idle cursor timeout (ADR-187), and forgets
     * the sessions that ended.
     *
     * @param now the time to measure the idleness at
     */
    void releaseIdleResults(final java.time.Instant now) {
        this.sessions.removeIf(WebSocketSession::closed);
        this.sessions.forEach(session -> session.releaseIdleResult(now));
    }

    /** @return how often the sessions are checked: a third of the idle cursor timeout, at least once a second */
    Duration idleCursorCheck() {
        final Duration third = this.settings.idleCursorTimeout().dividedBy(3);
        return third.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : third;
    }

    /** @return the port the connector listens on, also when it was configured as 0 */
    int port() {
        return this.serverConnector.get().getLocalPort();
    }

    @Override
    public void start() {
        this.running.set(true);
    }

    /**
     * Stops accepting connections when the instance drains, so that Traefik's TCP health check sends new sessions to
     * the other instances; the keeper ends the open sessions (ADR-181).
     */
    @Override
    public void stop() {
        final ServerConnector connector = this.serverConnector.get();
        if (connector != null) {
            connector.close();
        }
        this.running.set(false);
    }

    @Override
    public boolean isRunning() {
        return this.running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    /**
     * Serves the requests of the protocol's connector with the WebSocket upgrades alone, and the others with the
     * handler they had, so that {@code /ws/v1} answers on no other port and the HTTP API on no WebSocket port.
     */
    static final class ByConnector extends Handler.Wrapper {
        private final Handler upgrades;

        ByConnector(final Handler others, final Handler upgrades) {
            super(others);
            this.upgrades = upgrades;
            addBean(upgrades);
        }

        @Override
        public boolean handle(final Request request, final Response response, final Callback callback)
                throws Exception {
            if (CONNECTOR.equals(request.getConnectionMetaData().getConnector().getName())) {
                if (this.upgrades.handle(request, response, callback)) {
                    return true;
                }
                Response.writeError(request, response, callback, HttpStatus.NOT_FOUND_404,
                        "The WebSocket protocol answers only at " + PATH + ".");
                return true;
            }
            return super.handle(request, response, callback);
        }
    }
}
