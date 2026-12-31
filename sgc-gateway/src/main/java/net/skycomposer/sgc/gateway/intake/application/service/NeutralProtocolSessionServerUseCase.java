package net.skycomposer.sgc.gateway.intake.application.service;

import java.lang.System.Logger.Level;
import java.util.Optional;
import java.util.function.Function;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.GuardedProviderSession;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.TokenAdmission;
import net.skycomposer.sgc.database.spi.PasswordAdmission;
import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.domain.NeutralProtocolAdmission;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.identity.spi.AccessToken;

/**
 * Serves the sessions of the gateway's WebSocket protocol ({@code uc~statement-intake.neutral-protocol-session-server~1},
 * ADR-152): it admits a handshake and a session's first message by {@link NeutralProtocolAdmission}, and logs a client
 * in by opening a session of the reference's provider with the client's own login, a database password, an access
 * token, or a client secret exchanged for the client's token (ADR-58, ADR-61, ADR-145).
 */
@ApplicationService
@Service
public class NeutralProtocolSessionServerUseCase {
    /** The protocol's name, which the session meters carry. */
    public static final String PROTOCOL = "websocket";
    /** The protocol versions the gateway serves. */
    public static final Set<Integer> SERVED_VERSIONS = Set.of(1);

    private final NeutralProtocolAdmission admission;
    private final ReferenceDatabases references;
    private final String defaultReference;
    private final DatabaseProviderLoader providers;
    private final ProviderEndpoints endpoints;
    private final TokenLogins tokenLogins;
    private final System.Logger log;
    private Function<String, ClientStatements> statements = reference -> NeutralSession.PASSES;
    private Optional<ReadRouter> router = Optional.empty();
    private GatewayStatements own = (statement, sessionSchema, reference, access) -> Optional.empty();

    /** The gateway's answers to its own statements, as for PostgreSQL's wire protocol (ADR-66). */
    @FunctionalInterface
    public interface GatewayStatements {
        /**
         * @param statement     the statement
         * @param sessionSchema the session's current schema
         * @param reference     the session's reference
         * @param access        the client's own session
         * @return the answer, or empty when the statement is not the gateway's
         */
        Optional<GatewayAnswer> answer(String statement, String sessionSchema, String reference,
                ClientSessionAccess access);
    }

    @Autowired
    @SuppressWarnings("java:S107") // one collaborator or setting each, as Spring injects them
    NeutralProtocolSessionServerUseCase(final ReferenceDatabases references,
            @Value("${sgc.gateway.default-reference}") final String defaultReference,
            final DatabaseProviderLoader providers, final ProviderEndpoints endpoints, final TokenLogins tokenLogins,
            @Value("${sgc.gateway.ws.allowed-origins:}") final Set<String> allowedOrigins) {
        this(new NeutralProtocolAdmission(allowedOrigins, new TreeSet<>(SERVED_VERSIONS)), references,
                defaultReference, new Collaborators(providers, endpoints, tokenLogins),
                System.getLogger(NeutralProtocolSessionServerUseCase.class.getName()));
    }

    /**
     * @param admission        what the protocol lets in
     * @param references       the configured reference databases
     * @param defaultReference the reference of a login that names no configured database
     * @param collaborators    the providers, their endpoints, and the token logins
     * @param log              the operator's log, which names each session's client and driver
     */
    public NeutralProtocolSessionServerUseCase(final NeutralProtocolAdmission admission,
            final ReferenceDatabases references, final String defaultReference, final Collaborators collaborators,
            final System.Logger log) {
        this.admission = admission;
        this.references = references;
        this.defaultReference = defaultReference;
        this.providers = collaborators.providers();
        this.endpoints = collaborators.endpoints();
        this.tokenLogins = collaborators.tokenLogins();
        this.log = log;
    }

    /**
     * Lets the gateway decide the statements of every session as for PostgreSQL's wire protocol: the write mode, the
     * write log, and the warnings of an asynchronous write (ADR-150). The protocol's inbound adapter gives the
     * decisions, as only an inbound adapter runs a use case (ADR-19).
     *
     * @param statements the decisions on the statements of a new session, by its reference database
     */
    public void decideStatements(final Function<String, ClientStatements> statements) {
        this.statements = statements;
    }

    /**
     * Lets the gateway route the reads of exclusive replicable virtual schemas of every session (ADR-84). The
     * protocol's inbound adapter gives the router, as only an inbound adapter runs a use case (ADR-19).
     *
     * @param router routes each read
     */
    public void routeReads(final ReadRouter router) {
        this.router = Optional.of(router);
    }

    /**
     * @param database the database
     * @param login    the client's own login
     * @return a session of the login on the database, which the reads of its session are routed to
     * @throws ProviderException when the database is not configured or refuses the login
     */
    private ProviderSession openOn(final String database, final LoginCredentials login) throws ProviderException {
        final ReferenceDatabase found = this.references.find(database).orElseThrow(
                () -> new ProviderException("08006", "The database " + database + " is not configured.", null));
        final DatabaseProvider provider = this.providers.provider(found.provider()).orElseThrow(
                () -> new ProviderException("08006", "The provider of " + database + " is not installed.", null));
        return new GuardedProviderSession(provider.name(), provider.open(this.endpoints.endpoint(found), login));
    }

    /**
     * Lets the gateway answer its own statements in every session, as on PostgreSQL's wire protocol, such as those of
     * long reads (ADR-144).
     *
     * @param own the gateway's answers
     */
    public void answerGatewayStatements(final GatewayStatements own) {
        this.own = own;
    }

    /**
     * What the use case works with besides the references.
     *
     * @param providers   the installed database providers
     * @param endpoints   how a provider reaches a reference
     * @param tokenLogins the gateway's admission of token logins
     */
    public record Collaborators(DatabaseProviderLoader providers, ProviderEndpoints endpoints,
            TokenLogins tokenLogins) {
    }

    /**
     * @param origin the handshake's {@code Origin} header
     * @return why the handshake is refused, or empty when it is admitted
     */
    public Optional<Refusal> handshake(final Optional<String> origin) {
        return this.admission.handshake(origin);
    }

    /**
     * @param command the command of a session's first message
     * @return why the message is refused, or empty when it is the login
     */
    public Optional<Refusal> firstMessage(final String command) {
        return this.admission.firstMessage(command);
    }

    /**
     * Logs a client in. The lease is given back when the login is refused, and by the session when it closes.
     *
     * @param login the client's login
     * @param lease the session's lease of the instance's session limit, which may be refused
     * @return the session, or why the gateway or the database refused the login
     */
    // [impl -> dsn~database-neutral-protocol-over-websocket~1]
    public LoginOutcome logIn(final NeutralLogin login, final SessionLease lease) {
        final Optional<Refusal> refusal = this.admission.login(login.protocolVersion())
                .or(() -> lease.refusal().map(refused -> new Refusal(refused.sqlState(), refused.message())));
        if (refusal.isPresent()) {
            lease.close();
            return new LoginOutcome.Refused(refusal.get());
        }
        final LoginOutcome outcome = open(login, lease);
        if (outcome instanceof LoginOutcome.Refused) {
            lease.close();
        }
        return outcome;
    }

    private LoginOutcome open(final NeutralLogin login, final SessionLease lease) {
        final Optional<ReferenceDatabase> reference = this.references.find(login.database())
                .or(() -> this.references.find(this.defaultReference));
        if (reference.isEmpty()) {
            return new LoginOutcome.Refused(new Refusal("3D000", ErrorMessage.error("E-SGC-56")
                    .message("No reference database serves the database {{database}}, and the default reference "
                            + "{{reference}} is not configured.", login.database(), this.defaultReference)
                    .mitigation("Log in to the database of a configured reference, or configure "
                            + "sgc.gateway.references.{{reference|uq}}.url.", this.defaultReference)
                    .toString()));
        }
        final DatabaseProvider provider = this.providers.provider(reference.get().provider()).orElseThrow(
                () -> new IllegalStateException("The provider " + reference.get().provider() + " of the reference "
                        + reference.get().name() + " is not installed, although the gateway started with it."));
        final Admission granted = admit(login.credentials());
        final Optional<Refusal> refusal = granted.refusal();
        if (refusal.isPresent()) {
            return new LoginOutcome.Refused(refusal.get());
        }
        try {
            final ProviderSession opened = provider.open(this.endpoints.endpoint(reference.get()),
                    granted.credentials());
            if (!NeutralLogin.ClientDetails.UNKNOWN.equals(login.client().name())) {
                nameTheApplication(opened, login.client().name());
            }
            this.log.log(Level.INFO, "A WebSocket session of role {0} logged in to {1} with protocol version {2}: "
                    + "client {3} {4}, driver {5}", login.credentials().role(), reference.get().name(),
                    login.protocolVersion(), login.client().name(), login.client().version(),
                    login.client().driver());
            return new LoginOutcome.LoggedIn(new NeutralSession(new GuardedProviderSession(provider.name(), opened),
                    lease, granted.sessionEnd(), new NeutralSession.Decisions(
                            this.statements.apply(reference.get().name()),
                            SessionRole.of(login.credentials().role()),
                            (statement, schema, access) -> this.own.answer(statement, schema, reference.get().name(),
                                    access),
                            Optional.of(granted.credentials()), this.router.map(router ->
                                    new NeutralSession.Reads(router, this::openOn)))), provider.name());
        } catch (final ProviderException exception) {
            granted.refusedByDatabase().run();
            return new LoginOutcome.Refused(refusal(granted.credentials(), exception));
        }
    }

    /**
     * A database that refuses a token or a password says only that the authentication failed, so the client learns
     * what to check, as on the PostgreSQL protocol (E-PG-8); another refusal comes through unchanged.
     */
    private static Refusal refusal(final LoginCredentials credentials, final ProviderException exception) {
        if (credentials instanceof LoginCredentials.Token token && exception.sqlState() != null
                && exception.sqlState().startsWith("28")) {
            return new Refusal("28000", ErrorMessage.error("E-SGC-57")
                    .message("The database refused the token of role {{role}}.", token.user())
                    .mitigation("Check that the token carries the scope sgc-database and has not expired, and that "
                            + "the DBA mapped its subject to the role in pg_ident.conf.")
                    .toString());
        }
        if (credentials instanceof LoginCredentials.Password password && exception.sqlState() != null
                && exception.sqlState().startsWith("28")) {
            return new Refusal(exception.sqlState(), ErrorMessage.error("E-SGC-58")
                    .message("The database refused the password of role {{role}}.", password.user())
                    .mitigation("Check the user name and the password, and that the DBA lets the role log in with a "
                            + "password.")
                    .toString());
        }
        return new Refusal(exception.sqlState(), exception.getMessage());
    }

    /** The database session shows the client's application, as with the database's own driver (J1). */
    private static void nameTheApplication(final ProviderSession opened, final String name)
            throws ProviderException {
        try {
            opened.setApplicationName(name);
        } catch (final ProviderException exception) {
            opened.close();
            throw exception;
        }
    }

    private Admission admit(final NeutralLogin.Credentials credentials) {
        final TokenAdmission admitted;
        switch (credentials) {
            case NeutralLogin.DatabasePassword(String role, Secret password) -> {
                return switch (this.tokenLogins.admitPasswordLogin(role)) {
                    case PasswordAdmission.Admitted(CompletableFuture<String> sessionEnd) -> new Admission(
                            Optional.empty(), new LoginCredentials.Password(role, password.use(DatabasePassword::of)),
                            sessionEnd, () -> { });
                    case PasswordAdmission.Refused(String message) -> new Admission(
                            Optional.of(new Refusal("28P01", message)), null, new CompletableFuture<>(), () -> { });
                };
            }
            case NeutralLogin.AccessToken(String role, Secret token) -> admitted = this.tokenLogins
                    .admitAccessToken(role, token.use(String::new));
            case NeutralLogin.ClientSecret(String clientId, Secret secret) -> admitted = this.tokenLogins
                    .admitClientSecret(clientId, secret.use(String::new));
        }
        return switch (admitted) {
            case TokenAdmission.Admitted(AccessToken token, CompletableFuture<String> sessionEnd,
                    Runnable refusedByDatabase) -> new Admission(Optional.empty(),
                            new LoginCredentials.Token(credentials.role(), token), sessionEnd, refusedByDatabase);
            case TokenAdmission.Refused(String message, String sqlState) -> new Admission(
                    Optional.of(new Refusal(sqlState, message)), null, new CompletableFuture<>(), () -> { });
        };
    }

    /** How the gateway admitted a login before the database checks it. */
    private record Admission(Optional<Refusal> refusal, LoginCredentials credentials,
            CompletableFuture<String> sessionEnd, Runnable refusedByDatabase) {
    }

    /** How a login ended. */
    public sealed interface LoginOutcome {
        /**
         * @param session  the client's session
         * @param provider the name of the provider that serves it
         */
        record LoggedIn(NeutralSession session, String provider) implements LoginOutcome {
        }

        /** @param refusal why the gateway or the database refused the login */
        record Refused(Refusal refusal) implements LoginOutcome {
        }
    }
}
