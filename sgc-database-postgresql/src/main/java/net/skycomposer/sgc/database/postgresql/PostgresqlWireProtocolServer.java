package net.skycomposer.sgc.database.postgresql;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.Optional;

import javax.net.ssl.SSLSocket;

import net.skycomposer.sgc.database.postgresql.ReferenceConnector.ReferenceRefusedException;
import net.skycomposer.sgc.database.spi.ConnectionOpening;
import net.skycomposer.sgc.database.spi.ConnectionOpening.Step;
import net.skycomposer.sgc.database.spi.ForwardedLogin;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginForwarder;
import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.ProtocolStreams;
import net.skycomposer.sgc.database.spi.ReferenceEndpoint;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.WireProtocolServer;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Serves PostgreSQL's protocol v3 for one client connection (ADR-57): it tells the gateway's connector when the
 * client's TLS starts, after an {@code SSLRequest} or directly (ALPN {@code postgresql}), and refuses an unencrypted
 * login; then it connects to the reference that the startup's {@code database} names, forwards the client's own login (ADR-58), learns
 * the session's schema, and relays the session. A {@code CancelRequest} names no reference, so it goes to each one;
 * the databases that do not know its key ignore it.
 */
public final class PostgresqlWireProtocolServer implements WireProtocolServer {
    private static final String FATAL = "FATAL";
    /** The SQLSTATE of a session whose token expired: its connection ends, as {@code connection_failure}. */
    static final String CONNECTION_FAILURE = "08006";
    private static final String TOKEN_EXPIRED = CONNECTION_FAILURE;

    static final int PROTOCOL_3 = 196_608;
    static final int CANCEL_REQUEST = 80_877_102;
    static final int GSSENC_REQUEST = 80_877_104;
    static final String NAME = "postgresql";
    /** PostgreSQL's application protocol (ALPN) for direct TLS is its own name. */
    static final String APPLICATION_PROTOCOL = NAME;
    private static final int TLS_HANDSHAKE = 0x16;
    private static final int REQUEST_LENGTH = 8;
    private static final String DATABASE = "database";

    private final LoginForwarder logins = new PostgresqlLoginForwarder();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<String> applicationProtocols() {
        return List.of(APPLICATION_PROTOCOL);
    }

    /**
     * A TLS handshake starts TLS at once (direct TLS); an {@code SSLRequest} is answered {@code S} and starts TLS; a
     * {@code GSSENCRequest} is answered {@code N}, as the gateway offers no GSSAPI encryption; anything else, such as a
     * {@code CancelRequest}, is served unencrypted.
     */
    @Override
    // [impl -> dsn~database-certificate-at-the-gateway~1]
    public ConnectionOpening open(final ByteBuffer first) {
        if (!first.hasRemaining()) {
            return ConnectionOpening.moreBytes();
        }
        if (first.get(first.position()) == TLS_HANDSHAKE) {
            return new ConnectionOpening(Step.START_TLS, 0, new byte[0]);
        }
        if (first.remaining() < REQUEST_LENGTH) {
            return ConnectionOpening.moreBytes();
        }
        final int code = first.getInt(first.position() + Integer.BYTES);
        if (code == GSSENC_REQUEST) {
            return new ConnectionOpening(Step.ANSWER_AND_ASK_AGAIN, REQUEST_LENGTH, new byte[] { 'N' });
        }
        if (code == ReferenceConnector.SSL_REQUEST) {
            return new ConnectionOpening(Step.ANSWER_AND_START_TLS, REQUEST_LENGTH, new byte[] { 'S' });
        }
        return new ConnectionOpening(Step.SERVE_UNENCRYPTED, 0, new byte[0]);
    }

    @Override
    // [impl -> dsn~wire-protocol-through-plugin~1]
    public void serve(final ProtocolStreams client, final boolean encrypted, final ProtocolSession session)
            throws IOException {
        final DataInputStream input = client.input();
        final int length = input.readInt();
        final int code = input.readInt();
        final byte[] body = input.readNBytes(length - 2 * Integer.BYTES);
        if (code == CANCEL_REQUEST) {
            cancel(body, session);
        } else if (!encrypted) {
            PostgresqlMessage.error(FATAL, "28000", ErrorMessage.error("E-PG-4")
                    .message("The gateway accepts encrypted connections only.")
                    .mitigation("Connect with sslmode=require or stronger, such as verify-full.").toString())
                    .write(client.output());
        } else {
            relay(client, code, body, session);
        }
    }

    /**
     * Leases the session first, before it uses a database connection, and refuses it before the login, as PostgreSQL
     * refuses one connection too many (ADR-181).
     */
    private void relay(final ProtocolStreams given, final int protocol, final byte[] parameters,
            final ProtocolSession session) throws IOException {
        final ProtocolStreams client = new ProtocolStreams(given.input(), new WholeMessageOutput(given.output()));
        try (SessionLease lease = session.leaseSession()) {
            final Optional<GatewayAnswer.Refused> refused = lease.refusal();
            if (refused.isPresent()) {
                PostgresqlMessage.error(FATAL, refused.get().sqlState(), refused.get().message())
                        .write(client.output());
                return;
            }
            relay(client, protocol, parameters, session, lease);
        }
    }

    private void relay(final ProtocolStreams client, final int protocol, final byte[] parameters,
            final ProtocolSession session, final SessionLease lease) throws IOException {
        final Map<String, String> startup = parameters(parameters);
        final ReferenceEndpoint reference;
        final SSLSocket database;
        try {
            reference = session.open(startup.getOrDefault(DATABASE, startup.getOrDefault("user", "")));
            database = ReferenceConnector.connect(reference, session.referenceTls(), session.loginTimeout());
        } catch (final ReferenceRefusedException | IllegalArgumentException exception) {
            PostgresqlMessage.error(FATAL, CONNECTION_FAILURE, exception.getMessage()).write(client.output());
            return;
        }
        try (database) {
            session.referenceCertificate(reference.name(), database.getSession().getPeerCertificates()[0]);
            startup.put(DATABASE, reference.database());
            final ProtocolStreams side = new ProtocolStreams(new DataInputStream(database.getInputStream()),
                    database.getOutputStream());
            side.output().write(startupMessage(protocol, startup));
            side.output().flush();
            final ForwardedLogin login = this.logins.forward(client, side, startup.getOrDefault("user", ""), session);
            session.loginEnded(login.kind(), login.accepted());
            if (!login.accepted()) {
                return;
            }
            final List<String> facts = sessionFacts(client, side);
            database.setSoTimeout(0);
            new PostgresqlMessage('Z', new byte[] { 'I' }).write(client.output());
            login.sessionEnd().thenAccept(message -> end(client, database, TOKEN_EXPIRED, message));
            // the drain ends many sessions at once: each writes to its client on its own thread
            final CompletableFuture<Void> drained = lease.end().thenAcceptAsync(
                    refused -> end(client, database, refused.sqlState(), refused.message()), session.threads());
            try {
                new PostgresqlSessionRelay(client, side, session, reference.name(), facts, lease, login.kept()).run();
            } finally {
                login.sessionEnd().cancel(false);
                drained.cancel(false);
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Ends a session the gateway ends, such as one whose token expired or one of a draining instance: the client gets
     * the error, and closing the database's side ends the relay.
     */
    // [impl -> dsn~gateway-ends-token-sessions~1]
    // [impl -> dsn~postgresql-protocol-entry-point~1]
    private static void end(final ProtocolStreams client, final SSLSocket database, final String sqlState,
            final String message) {
        try {
            PostgresqlMessage.error(FATAL, sqlState, message).write(client.output());
        } catch (final IOException _) {
            // the client is gone already; closing the database's side below ends the session anyway
        }
        try {
            database.close();
        } catch (final IOException _) {
            // closed already
        }
    }

    /**
     * Asks the database for the session's schema, search path, and role right after the login, before the client may
     * send anything.
     */
    private static List<String> sessionFacts(final ProtocolStreams client, final ProtocolStreams database)
            throws IOException {
        PostgresqlMessage.ofText('Q', PostgresqlSessionRelay.CURRENT_SCHEMA).write(database.output());
        List<String> schema = List.of();
        while (true) {
            final PostgresqlMessage message = PostgresqlMessage.read(database.input());
            switch (message.type()) {
                case 'D' -> schema = message.values();
                case 'Z' -> {
                    return schema;
                }
                case 'T', 'C', 'E' -> {
                    // the gateway's own query: its answer is not the client's
                }
                default -> message.write(client.output());
            }
        }
    }

    private static void cancel(final byte[] key, final ProtocolSession session) {
        final byte[] request = ByteBuffer.allocate(16).putInt(16).putInt(CANCEL_REQUEST).put(key, 0, 8).array();
        for (final ReferenceEndpoint reference : session.references()) {
            try (SSLSocket database = ReferenceConnector.connect(reference, session.referenceTls(),
                    session.loginTimeout())) {
                database.getOutputStream().write(request);
                database.getOutputStream().flush();
                database.getInputStream().read();
            } catch (final IOException | ReferenceRefusedException _) {
                // a reference that cannot be reached cannot run the query to cancel either
            }
        }
    }

    private static Map<String, String> parameters(final byte[] body) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        final String[] parts = new String(body, StandardCharsets.UTF_8).split("\0", -1);
        for (int index = 0; index + 1 < parts.length && !parts[index].isEmpty(); index += 2) {
            parameters.put(parts[index], parts[index + 1]);
        }
        return parameters;
    }

    private static byte[] startupMessage(final int protocol, final Map<String, String> parameters) {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        parameters.forEach((name, value) -> {
            body.writeBytes(name.getBytes(StandardCharsets.UTF_8));
            body.write(0);
            body.writeBytes(value.getBytes(StandardCharsets.UTF_8));
            body.write(0);
        });
        body.write(0);
        final byte[] bytes = body.toByteArray();
        return ByteBuffer.allocate(2 * Integer.BYTES + bytes.length).putInt(2 * Integer.BYTES + bytes.length)
                .putInt(protocol).put(bytes).array();
    }


    @Override
    public LoginForwarder logins() {
        return this.logins;
    }
}
