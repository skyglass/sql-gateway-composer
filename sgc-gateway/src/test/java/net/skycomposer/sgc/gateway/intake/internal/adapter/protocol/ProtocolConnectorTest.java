package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import org.awaitility.Awaitility;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.ConnectionOpening.Step;
import net.skycomposer.sgc.database.spi.ConnectionOpening;
import net.skycomposer.sgc.database.spi.ForwardedLogin;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginForwarder;
import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.ProtocolStreams;
import net.skycomposer.sgc.database.spi.ReferenceEndpoint;
import net.skycomposer.sgc.database.spi.TokenAdmission;
import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.database.spi.WireProtocolServer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.DeadLetterNotices;
import net.skycomposer.sgc.gateway.ProtocolTls;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.access.RecordingLog;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.service.ClientSessionOpenerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.StatementForwarderUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.ClientTransaction;
import net.skycomposer.sgc.gateway.intake.domain.OwnAsynchronousWrites;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.ProtocolSessions;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/** The protocol's Jetty connector: each kind of opening, TLS with the database's certificate, and the plugin's questions. */
class ProtocolConnectorTest {
    private static final SessionRole TELLER = SessionRole.of("teller");
    private static final TestCertificateAuthority AUTHORITY = TestCertificateAuthority.shared();
    private static final byte ASK_AGAIN = 1;
    private static final byte START_TLS = 2;
    private static final byte SERVE = 3;
    private static final byte UNDECIDED = 9;

    private final ClientSessionOpenerUseCase opener = mock(ClientSessionOpenerUseCase.class);
    private final StatementForwarderUseCase forwarder = mock(StatementForwarderUseCase.class);
    private final GatewayStatementParser parser = mock(GatewayStatementParser.class);
    private final SchemaDeclarerUseCase declarer = mock(SchemaDeclarerUseCase.class);
    private final SchemaListerUseCase lister = mock(SchemaListerUseCase.class);
    private final TokenLogins tokenLogins = mock(TokenLogins.class);
    private final ProtocolSessionKeeperUseCase keeper = new ProtocolSessionKeeperUseCase(
            new ProtocolSessions(2, Duration.ofSeconds(1)), Clock.systemUTC());
    private final List<String> operatorLog = new ArrayList<>();
    private PublicKey presented;
    private Server server;
    private ProtocolConnector connector;

    /**
     * A plugin with two-byte requests: {@code 1 x} is answered {@code N} and asked again, {@code 2 x} is answered
     * {@code S} and starts TLS, {@code 3 x} is served as it is, and a TLS handshake starts TLS. A session echoes one
     * byte and says whether it is encrypted.
     */
    private static final class TwoByteProtocol implements WireProtocolServer {
        @Override
        public LoginForwarder logins() {
            return (client, database, user, session) -> ForwardedLogin.admitted();
        }

        @Override
        public String name() {
            return "postgresql";
        }

        @Override
        public List<String> applicationProtocols() {
            return List.of("postgresql");
        }

        @Override
        public ConnectionOpening open(final ByteBuffer first) {
            if (first.hasRemaining() && first.get(first.position()) == 0x16) {
                return new ConnectionOpening(Step.START_TLS, 0, new byte[0]);
            }
            if (first.remaining() < 2 || first.get(first.position()) == UNDECIDED) {
                return ConnectionOpening.moreBytes();
            }
            return switch (first.get(first.position())) {
                case ASK_AGAIN -> new ConnectionOpening(Step.ANSWER_AND_ASK_AGAIN, 2, new byte[] { 'N' });
                case START_TLS -> new ConnectionOpening(Step.ANSWER_AND_START_TLS, 2, new byte[] { 'S' });
                default -> new ConnectionOpening(Step.SERVE_UNENCRYPTED, 0, new byte[0]);
            };
        }

        @Override
        public void serve(final ProtocolStreams client, final boolean encrypted, final ProtocolSession session)
                throws IOException {
            final int echoed = client.input().read();
            switch (echoed) {
                case 'c' -> {
                    client.output().write('c');
                    client.output().close();
                }
                case 'f' -> throw new IllegalStateException("the plugin failed");
                default -> client.output().write(new byte[] { (byte) echoed, (byte) (encrypted ? 'E' : 'P') });
            }
            client.output().flush();
        }
    }

    @BeforeEach
    void start() throws Exception {
        when(this.forwarder.awaitOwnWrites(any(), any())).thenAnswer(call -> new StatementForwarderUseCase.Awaiting(
                call.getArgument(0), call.getArgument(1), java.util.Optional.empty()));
        final SSLContext tls = ProtocolTls.server(Secret.of(Base64.getMimeEncoder().encodeToString(
                Files.readAllBytes(AUTHORITY.serverKeystore()))), Secret.of(AUTHORITY.keystorePassword()));
        this.presented = ProtocolTls.presentedKey(Secret.of(Base64.getMimeEncoder().encodeToString(
                Files.readAllBytes(AUTHORITY.serverKeystore()))), Secret.of(AUTHORITY.keystorePassword()));
        this.connector = new ProtocolConnector(this.opener, this.forwarder,
                new ProtocolGatewayStatements(this.parser, this.declarer, this.lister, mock(AsynchronousOutcomes.class),
                        mock(LongReadRunnerUseCase.class), mock(net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase.class),
                        mock(net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.class)),
                this.tokenLogins,
                this.keeper,
                new TwoByteProtocol(), tls, tls, 0,
                new ProtocolConnector.Timeouts(Duration.ofSeconds(3), Duration.ofSeconds(30)),
                new DatabaseKeyCheck(this.presented, new RecordingLog(this.operatorLog)));
        this.server = new Server();
        this.connector.customize(this.server);
        this.server.start();
    }

    @AfterEach
    void stop() throws Exception {
        this.server.stop();
    }

    @Test
    void choosesThePluginByTheDatabasesName() {
        assertThat(ProtocolConnector.plugin("postgresql", List.of(new TwoByteProtocol())))
                .isInstanceOf(TwoByteProtocol.class);
        assertThatIllegalStateException()
                .isThrownBy(() -> ProtocolConnector.plugin("oracle", List.of(new TwoByteProtocol())))
                .withMessageStartingWith("E-SGC-27: No database plugin serves the wire protocol of 'oracle'");
    }

    // [utest -> dsn~wire-protocol-through-plugin~1]
    @Test
    void handsAnUnencryptedConnectionWithItsFirstBytesToThePlugin() throws IOException {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            client.getOutputStream().write(new byte[] { SERVE, 'x' });
            assertThat(client.getInputStream().readNBytes(2)).containsExactly(SERVE, 'P');
        }
        assertThat(this.server.getConnectors()).extracting(Connector::getName)
                .contains(ProtocolConnector.CONNECTOR);
    }

    // [utest -> dsn~database-certificate-at-the-gateway~1]
    @Test
    void answersTheTlsRequestAndEndsTheClientsTlsWithTheDatabasesCertificate() throws IOException {
        try (Socket plain = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            plain.getOutputStream().write(new byte[] { ASK_AGAIN, 'x', START_TLS, 'x' });
            assertThat(plain.getInputStream().readNBytes(2)).containsExactly('N', 'S');
            try (SSLSocket tls = handshake(plain, false)) {
                assertThat(exchange(tls)).containsExactly('q', 'E');
                assertThat(tls.getSession().getPeerPrincipal().getName()).contains("CN=");
            }
        }
    }

    // [utest -> dsn~database-certificate-at-the-gateway~1]
    @Test
    void agreesOnTheApplicationProtocolOfDirectTls() throws IOException {
        try (SSLSocket tls = handshake(new Socket(InetAddress.getLoopbackAddress(), this.connector.port()), true)) {
            assertThat(tls.getApplicationProtocol()).isEqualTo("postgresql");
            assertThat(exchange(tls)).containsExactly('q', 'E');
        }
    }

    @Test
    void closesAConnectionThatEndsDuringItsOpening() throws IOException {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            client.getOutputStream().write(ASK_AGAIN);
            client.shutdownOutput();
            assertThat(client.getInputStream().read()).isEqualTo(-1);
        }
    }

    @Test
    void closesAConnectionWhoseOpeningNeverDecides() throws IOException {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            final byte[] undecided = new byte[100];
            java.util.Arrays.fill(undecided, UNDECIDED);
            client.getOutputStream().write(undecided);
            assertThat(client.getInputStream().read()).isEqualTo(-1);
        }
    }

    @Test
    void closesTheConnectionWhenThePluginClosesItsStream() throws IOException {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            client.getOutputStream().write(new byte[] { SERVE, 'x' });
            assertThat(client.getInputStream().readNBytes(2)).containsExactly(SERVE, 'P');
        }
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            client.getOutputStream().write(new byte[] { SERVE, 'c', 'c' });
            final InputStream input = client.getInputStream();
            assertThat(input.readNBytes(2)).containsExactly(SERVE, 'P');
        }
    }

    @Test
    void closesTheConnectionWhenThePluginFails() throws IOException {
        try (SSLSocket tls = handshake(new Socket(InetAddress.getLoopbackAddress(), this.connector.port()), true)) {
            tls.getOutputStream().write('f');
            tls.getOutputStream().flush();
            assertThat(tls.getInputStream().read()).isEqualTo(-1);
        }
        try (SSLSocket tls = handshake(new Socket(InetAddress.getLoopbackAddress(), this.connector.port()), true)) {
            tls.getOutputStream().write('c');
            tls.getOutputStream().flush();
            assertThat(tls.getInputStream().read()).isEqualTo('c');
            assertThat(tls.getInputStream().read()).isEqualTo(-1);
        }
    }

    @Test
    void waitsForAnOpeningThatArrivesInParts() throws IOException {
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), this.connector.port())) {
            client.setTcpNoDelay(true);
            client.getOutputStream().write(SERVE);
            client.getOutputStream().flush();
            Awaitility.await().pollDelay(Duration.ofMillis(200)).until(() -> true);
            client.getOutputStream().write('x');
            assertThat(client.getInputStream().readNBytes(2)).containsExactly(SERVE, 'P');
        }
    }

    @Test
    void endsTheSessionWhenTheClientEndsItsTls() throws IOException {
        try (SSLSocket tls = handshake(new Socket(InetAddress.getLoopbackAddress(), this.connector.port()), true)) {
            tls.shutdownOutput();
            assertThat(tls.getInputStream().readAllBytes()).hasSizeLessThanOrEqualTo(2);
        }
    }

    @Test
    void readsItsKeyStoreAndTrustFromTheSecretStore() throws IOException {
        final SecretStore secrets = mock(SecretStore.class);
        when(secrets.read(any())).thenReturn(
                Secret.of(Base64.getMimeEncoder().encodeToString(Files.readAllBytes(AUTHORITY.serverKeystore()))),
                Secret.of(AUTHORITY.keystorePassword()), Secret.of(Files.readString(AUTHORITY.caCertificate())),
                // read again for the certificate the connector presents
                Secret.of(Base64.getMimeEncoder().encodeToString(Files.readAllBytes(AUTHORITY.serverKeystore()))),
                Secret.of(AUTHORITY.keystorePassword()));
        final ProtocolConnector configured = new ProtocolConnector(this.opener, this.forwarder, this.parser,
                this.declarer, this.lister, this.tokenLogins, this.keeper, secrets, "postgresql",
                0, "env:KEYSTORE", "env:KEYSTORE_PASSWORD", "env:UPSTREAM_TRUST", Duration.ofSeconds(4),
                Duration.ofMinutes(5), ids -> ids.contains("tx-7")
                        ? List.of(new DeadLetterNotices.Notice("tx-7", "W-SGC-97: tx-7 is a dead letter"))
                        : List.of(), mock(AsynchronousOutcomes.class), mock(LongReadRunnerUseCase.class),
                mock(net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase.class),
                mock(net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.class),
                mock(net.skycomposer.sgc.gateway.DeadLetterRetries.class));
        assertThat(configured.loginTimeout()).isEqualTo(Duration.ofSeconds(4));
        assertThat(configured.referenceTls().getProtocol()).isEqualTo("TLS");

        final ClientStatements statements = configured.statements("rewind-bank");
        assertThat(statements.notices()).isEmpty();
        final ClientStatement bound = ClientStatement.bound("INSERT", List.of("7"), ClientStatement.Transaction.NONE);
        when(this.forwarder.buffer(any(), any(), any(), any(), any())).thenReturn(new StatementForwarderUseCase.Decided(
                Optional.of(new GatewayAnswer.Accepted("INSERT 0 0", "W-SGC-96: taken")), ClientTransaction.none(),
                Optional.of("tx-7")));
        statements.decide(bound, SessionSearchPath.of("transfers"), TELLER);
        assertThat(statements.notices()).containsExactly("W-SGC-97: tx-7 is a dead letter");
        assertThat(statements.notices()).isEmpty();
    }

    @Test
    void sendsTheWarningOfAReadThatWaitedTooLongForTheSessionsOwnWritesOnce() {
        final ClientStatements statements = this.connector.statements("rewind-bank");
        final ClientStatement read = ClientStatement.unbound("SELECT 1", ClientStatement.Transaction.NONE);
        final StatementForwarderUseCase.Decided passes = new StatementForwarderUseCase.Decided(Optional.empty(),
                ClientTransaction.none(), Optional.empty());
        when(this.forwarder.admit(any(), any(), any(), any(), any(), any())).thenReturn(passes);
        when(this.forwarder.awaitOwnWrites(passes, OwnAsynchronousWrites.none())).thenReturn(
                new StatementForwarderUseCase.Awaiting(passes, OwnAsynchronousWrites.none(),
                        Optional.of("W-SGC-120: not applied yet")));
        assertThat(statements.decide(read, SessionSearchPath.of("transfers"), TELLER)).isEmpty();
        assertThat(statements.notices()).containsExactly("W-SGC-120: not applied yet");
        assertThat(statements.notices()).isEmpty();
    }

    // [utest -> dsn~database-certificate-at-the-gateway~1]
    @Test
    void warnsOncePerReferenceWhoseOwnCertificateTheConnectorPresents() throws Exception {
        final Certificate own;
        try (var pem = Files.newInputStream(AUTHORITY.serverCertificate())) {
            own = CertificateFactory.getInstance("X.509").generateCertificate(pem);
        }
        final Certificate other;
        try (var pem = Files.newInputStream(AUTHORITY.caCertificate())) {
            other = CertificateFactory.getInstance("X.509").generateCertificate(pem);
        }
        this.connector.referenceCertificate("other", other);
        this.connector.referenceCertificate("bank", own);
        this.connector.referenceCertificate("bank", own);
        assertThat(this.operatorLog).singleElement().asString().startsWith("W-SGC-45").contains("bank",
                "channel_binding=disable");
    }

    @Test
    void asksTheGatewaysTokenLoginsToAdmitATokenLogin() {
        final TokenAdmission refused = new TokenAdmission.Refused("E-SGC-34: refused");
        when(this.tokenLogins.admit("bank_app", "token")).thenReturn(refused);
        assertThat(this.connector.admitTokenLogin("bank_app", "token")).isSameAs(refused);
    }

    @Test
    void answersThePluginsQuestionsWithTheUseCases() {
        final ReferenceDatabase bank = new ReferenceDatabase("rewind-bank", "db", 5432, "bank", "postgresql");
        when(this.opener.open("rewind-bank")).thenReturn(bank);
        when(this.opener.references()).thenReturn(List.of(bank));
        final SessionSearchPath transfers = SessionSearchPath.of("transfers");
        final GatewayAnswer.Refused refused = new GatewayAnswer.Refused("0A000", "E-SGC-20: no");
        final ClientSession session = new ClientSession("rewind-bank", "transfers");
        final ClientStatement unbound = ClientStatement.unbound("INSERT", ClientStatement.Transaction.OPEN);
        final ClientTransaction failed = ClientTransaction.none().fail();
        when(this.forwarder.admit(unbound, session, TELLER, transfers, ClientTransaction.none(), SessionSettings.none()))
                .thenReturn(new StatementForwarderUseCase.Decided(Optional.of(refused), failed, Optional.empty()));

        final ReferenceEndpoint endpoint = new ReferenceEndpoint("rewind-bank", "db", 5432, "bank");
        assertThat(this.connector.open("rewind-bank")).isEqualTo(endpoint);
        assertThat(this.connector.references()).containsExactly(endpoint);
        final ClientStatements statements = this.connector.statements("rewind-bank");
        assertThat(statements.decide(unbound, transfers, TELLER)).contains(refused);
        final GatewayAnswer accepted = new GatewayAnswer.Accepted("INSERT 0 0", "W-SGC-96: taken");
        final ClientStatement bound = ClientStatement.bound("INSERT", List.of("7"), ClientStatement.Transaction.OPEN);
        when(this.forwarder.buffer(bound, session, TELLER, transfers, failed))
                .thenReturn(new StatementForwarderUseCase.Decided(Optional.of(accepted), ClientTransaction.none(),
                        Optional.empty()));
        assertThat(statements.decide(bound, transfers, TELLER)).contains(accepted);
        assertThat(this.connector.referenceTls()).isNotNull();
        assertThat(this.connector.loginTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(this.connector.threads()).isNotNull();
    }

    @Test
    void answersTheGatewaysStatementsWithTheSchemaLister() {
        when(this.parser.mayBeGatewayStatement("SHOW GATEWAY SCHEMAS")).thenReturn(true);
        when(this.parser.parse("SHOW GATEWAY SCHEMAS")).thenReturn(Optional.of(new GatewayStatement.ListDeclarations()));
        when(this.lister.list(any(), any())).thenReturn(
                new net.skycomposer.sgc.gateway.intake.domain.SchemaListing.Listed(List.of()));
        assertThat(this.connector.describeGatewayStatement("SHOW GATEWAY SCHEMAS"))
                .contains(ProtocolGatewayStatements.COLUMNS);
        assertThat(this.connector.gatewayStatement("SHOW GATEWAY SCHEMAS", "public", "rewind-bank",
                schemas -> new net.skycomposer.sgc.database.spi.ClientSessionFacts("teller", false, schemas)))
                .contains(new GatewayAnswer.Rows(ProtocolGatewayStatements.COLUMNS, List.of(), "SHOW"));
    }

    private static SSLSocket handshake(final Socket plain, final boolean offerApplicationProtocol) throws IOException {
        final SSLContext trusting = ProtocolTls.trusting(Secret.of(Files.readString(AUTHORITY.caCertificate())));
        final SSLSocket tls = (SSLSocket) trusting.getSocketFactory().createSocket(plain, "localhost",
                plain.getPort(), true);
        final SSLParameters parameters = tls.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        if (offerApplicationProtocol) {
            parameters.setApplicationProtocols(new String[] { "postgresql" });
        }
        tls.setSSLParameters(parameters);
        tls.startHandshake();
        return tls;
    }

    private static byte[] exchange(final SSLSocket tls) throws IOException {
        final OutputStream output = tls.getOutputStream();
        output.write('q');
        output.flush();
        final InputStream input = tls.getInputStream();
        return input.readNBytes(2);
    }
}
