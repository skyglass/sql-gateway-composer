package net.skycomposer.sgc.database.postgresql;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.ForwardedLogin;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.LoginForwarder;
import net.skycomposer.sgc.database.spi.LoginKind;
import net.skycomposer.sgc.database.spi.PasswordAdmission;
import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.ProtocolStreams;
import net.skycomposer.sgc.database.spi.TokenAdmission;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Relays a password login end to end (ADR-58): every authentication request of PostgreSQL goes to the client, and the
 * client's answer back, so SCRAM and its channel binding run between the client and the database, and the gateway
 * never holds a reusable secret. A role that PostgreSQL lets log in only with a token (SASL {@code OAUTHBEARER}) gives
 * its token as its password: the gateway asks the client for it, lets the gateway admit it, and sends the admitted token
 * to PostgreSQL, since not every driver speaks {@code OAUTHBEARER}. The login ends with the database's
 * {@code ReadyForQuery}, which the session relay passes on after it learned the session's schema, or with its error.
 */
final class PostgresqlLoginForwarder implements LoginForwarder {
    static final int AUTHENTICATION_OK = 0;
    private static final int CLEARTEXT_PASSWORD = 3;
    static final int SASL = 10;
    static final int SASL_CONTINUE = 11;
    /** SASL's last message carries the server's proof and needs no answer; every other request needs one. */
    private static final int SASL_FINAL = 12;
    static final String OAUTHBEARER = "OAUTHBEARER";
    /** RFC 7628's separator of the client's key-value pairs; alone, it ends an exchange the server refused. */
    static final byte SEPARATOR = 0x01;
    private static final String INVALID_AUTHORIZATION = "28000";
    private static final String INVALID_PASSWORD = "28P01";
    private static final String FATAL = "FATAL";

    @Override
    // [impl -> dsn~forwarded-client-login~1]
    public ForwardedLogin forward(final ProtocolStreams client, final ProtocolStreams database, final String user,
            final ProtocolSession session) throws IOException {
        PasswordAdmission admission = null;
        while (true) {
            final PostgresqlMessage message = PostgresqlMessage.read(database.input());
            switch (message.type()) {
                case 'Z' -> {
                    admission = admitOnce(admission, session, user);
                    return switch (admission) {
                        case PasswordAdmission.Admitted(final var sessionEnd) -> new ForwardedLogin(true, sessionEnd);
                        case PasswordAdmission.Refused(final String refusal) -> refusedPassword(client, refusal);
                    };
                }
                case 'E' -> {
                    refusedLogin(message).write(client.output());
                    return ForwardedLogin.refused();
                }
                case 'R' -> {
                    final int kind = kind(message);
                    if (kind == SASL && mechanisms(message).contains(OAUTHBEARER)) {
                        return token(client, database, user, session);
                    }
                    admission = admitOnce(admission, session, user);
                    if (admission instanceof PasswordAdmission.Refused(final String refusal)) {
                        return refusedPassword(client, refusal);
                    }
                    message.write(client.output());
                    if (kind != AUTHENTICATION_OK && kind != SASL_FINAL) {
                        PostgresqlMessage.read(client.input()).write(database.output());
                    }
                }
                default -> message.write(client.output());
            }
        }
    }

    /** Asks once whether the identity provider admits the password login, before the password reaches the database. */
    private static PasswordAdmission admitOnce(final PasswordAdmission admission, final ProtocolSession session,
            final String user) {
        return admission != null ? admission : session.admitPasswordLogin(user);
    }

    /** Refuses a password login the gateway does not admit, with the answer of a wrong password (ADR-145). */
    // [impl -> dsn~postgresql-authorizes-keycloak-admits~1]
    private static ForwardedLogin refusedPassword(final ProtocolStreams client, final String refusal)
            throws IOException {
        PostgresqlMessage.error(FATAL, INVALID_PASSWORD, refusal).write(client.output());
        return ForwardedLogin.refused();
    }

    /**
     * Passes the database's refusal of a password login on, and names the fix when PostgreSQL refused its channel
     * binding: the gateway presented a certificate of its own, not the database's (ADR-161).
     */
    // [impl -> dsn~database-certificate-at-the-gateway~1]
    static PostgresqlMessage refusedLogin(final PostgresqlMessage refusal) {
        final String reason = refusal.errorField('M');
        if (!reason.toLowerCase(Locale.ROOT).contains("channel binding")) {
            return refusal;
        }
        final String sqlState = refusal.errorField('C');
        return PostgresqlMessage.error(FATAL, sqlState.isEmpty() ? INVALID_AUTHORIZATION : sqlState,
                ErrorMessage.error("E-PG-9").message("PostgreSQL refused the login's channel binding: {{reason}}", reason)
                        .mitigation("The gateway presents its own certificate, not the database's: connect with "
                                + "channel_binding=disable (channelBinding=disable in JDBC) and sslmode=verify-full, "
                                + "or log in with an access token.")
                        .toString());
    }

    /** Asks the client for its password, lets the gateway admit it, and logs in to PostgreSQL with the token. */
    private static ForwardedLogin token(final ProtocolStreams client, final ProtocolStreams database, final String user,
            final ProtocolSession session) throws IOException {
        new PostgresqlMessage('R', ByteBuffer.allocate(Integer.BYTES).putInt(CLEARTEXT_PASSWORD).array())
                .write(client.output());
        final PostgresqlMessage answer = PostgresqlMessage.read(client.input());
        if (answer.type() != 'p') {
            throw new IOException("The client answered the password request with message " + answer.type() + ".");
        }
        final TokenAdmission admission = session.admitTokenLogin(user, cString(answer.body()));
        return switch (admission) {
            case TokenAdmission.Refused(final String refusal, final String sqlState) -> {
                PostgresqlMessage.error(FATAL, sqlState, refusal).write(client.output());
                yield ForwardedLogin.refused(LoginKind.TOKEN);
            }
            case TokenAdmission.Admitted admitted -> bearer(client, database, user, admitted);
        };
    }

    private static ForwardedLogin bearer(final ProtocolStreams client, final ProtocolStreams database,
            final String user, final TokenAdmission.Admitted admitted) throws IOException {
        initialResponse(admitted.token().value()).write(database.output());
        while (true) {
            final PostgresqlMessage message = PostgresqlMessage.read(database.input());
            switch (message.type()) {
                case 'Z' -> {
                    return new ForwardedLogin(true, admitted.sessionEnd(), LoginKind.TOKEN,
                            Optional.of(new LoginCredentials.Token(user, admitted.token())));
                }
                case 'E' -> {
                    admitted.sessionEnd().cancel(false);
                    admitted.refusedByDatabase().run();
                    PostgresqlMessage.error(FATAL, INVALID_AUTHORIZATION, ErrorMessage.error("E-PG-8")
                            .message("PostgreSQL refused the token.")
                            .mitigation("Check that the token carries the scope sgc-database and has not expired, "
                                    + "and that the DBA mapped its subject to the role in pg_ident.conf.")
                            .toString()).write(client.output());
                    return ForwardedLogin.refused(LoginKind.TOKEN);
                }
                case 'R' -> {
                    if (kind(message) == SASL_CONTINUE) {
                        new PostgresqlMessage('p', new byte[] { SEPARATOR }).write(database.output());
                    } else {
                        message.write(client.output());
                    }
                }
                default -> message.write(client.output());
            }
        }
    }

    /** @return the SASL initial response of {@code OAUTHBEARER} with the token (RFC 7628, section 3.1) */
    static PostgresqlMessage initialResponse(final String token) {
        final byte[] response = ("n,," + (char) SEPARATOR + "auth=Bearer " + token + (char) SEPARATOR
                + (char) SEPARATOR).getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(OAUTHBEARER.getBytes(StandardCharsets.US_ASCII));
        body.write(0);
        body.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(response.length).array());
        body.writeBytes(response);
        return new PostgresqlMessage('p', body.toByteArray());
    }

    static int kind(final PostgresqlMessage message) {
        return ByteBuffer.wrap(message.body()).getInt();
    }

    /** @return the mechanisms of an {@code AuthenticationSASL} request, each a C string, the list ended by an empty one */
    static List<String> mechanisms(final PostgresqlMessage message) {
        final byte[] body = message.body();
        final List<String> mechanisms = new ArrayList<>();
        int start = Integer.BYTES;
        for (int index = start; index < body.length; index++) {
            if (body[index] == 0) {
                if (index == start) {
                    break;
                }
                mechanisms.add(new String(body, start, index - start, StandardCharsets.US_ASCII));
                start = index + 1;
            }
        }
        return mechanisms;
    }

    private static String cString(final byte[] body) {
        int end = 0;
        while (end < body.length && body[end] != 0) {
            end++;
        }
        return new String(body, 0, end, StandardCharsets.UTF_8);
    }
}
