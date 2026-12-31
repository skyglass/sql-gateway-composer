package net.skycomposer.sgc.database.postgresql;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.ProtocolSession;
import net.skycomposer.sgc.database.spi.ProtocolStreams;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Relays one logged-in session in both directions, message by message and unchanged (ADR-57). Before a simple query
 * or a {@code Parse} goes on, the gateway decides its route by the session's schema (ADR-177):
 * <ul>
 * <li>A refused statement does not reach the database: the relay sends it a {@code Sync} in its place, and answers
 * the client with an {@code ErrorResponse} (SQLSTATE {@code 0A000}) just before the {@code ReadyForQuery} that the
 * {@code Sync} returns, so the answers of a pipeline keep their order; in the extended protocol it drops the client's
 * messages until its {@code Sync}, as PostgreSQL does after an error.</li>
 * <li>After a statement that can change the search path, the relay asks the database for {@code current_schema()}
 * and holds the statement's {@code ReadyForQuery} back until the answer arrived, so the client's next statement is
 * routed by its new schema.</li>
 * <li>One of the gateway's own statements (ADR-66) never reaches the database: the gateway answers it, in the simple
 * protocol and in the extended one, after the answers before it, with the session's own transaction status; it asks
 * the client's own session what the gateway needs to know, with queries whose answers the client never sees.</li>
 * <li>A statement the gateway defers (ADR-149) never reaches the database either: the relay holds it like the
 * gateway's own statements, and when it runs, after the answers before it, asks the gateway again with its bound
 * values and the session's transaction status, and answers with the gateway's answer, such as an accepted write's
 * command tag after its warning as a {@code NoticeResponse}.</li>
 * </ul>
 * Every simple query, {@code Sync}, and function call returns exactly one {@code ReadyForQuery}; the relay keeps what
 * it expects of each in the order it sent them.
 */
final class PostgresqlSessionRelay {
    static final String CURRENT_SCHEMA = "SELECT current_schema(), array_to_string(current_schemas(true), ','), "
            + "session_user, current_user, current_setting('TimeZone'), current_setting('DateStyle'), "
            + "current_setting('IntervalStyle')";
    /** The settings that change how PostgreSQL turns values into text, which a pinned write keeps (ADR-214). */
    static final List<String> SETTINGS = List.of("TimeZone", "DateStyle", "IntervalStyle");
    private static final List<Pattern> CHANGES_SEARCH_PATH = List.of(
            Pattern.compile("(?is)(^|;)\\s*SET\\s+((SESSION|LOCAL)\\s+)?search_path\\b"),
            Pattern.compile("(?is)(^|;)\\s*RESET\\s+(search_path|ALL)\\b"),
            Pattern.compile("(?is)(^|;)\\s*DISCARD\\s+ALL\\b"),
            Pattern.compile("(?is)\\bset_config\\s*\\(\\s*'search_path'"));
    private static final List<Pattern> CHANGES_ROLE = List.of(
            Pattern.compile("(?is)(^|;)\\s*SET\\s+((SESSION|LOCAL)\\s+)?(ROLE|SESSION\\s+AUTHORIZATION)\\b"),
            Pattern.compile("(?is)(^|;)\\s*RESET\\s+(ROLE|SESSION\\s+AUTHORIZATION|ALL)\\b"),
            Pattern.compile("(?is)(^|;)\\s*DISCARD\\s+ALL\\b"));
    private static final String NOT_SUPPORTED = "0A000";
    private static final char IDLE = 'I';
    private static final char IN_TRANSACTION = 'T';
    private static final char FAILED = 'E';
    private static final String LEADING = "\\s*+(?:/\\*(?:[^*]|\\*(?!/))*+\\*/\\s*+)*+";
    private static final Pattern BEGINS = Pattern.compile(LEADING + "(?:BEGIN|START\\s+TRANSACTION)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ENDS = Pattern.compile(LEADING
            + "(?:COMMIT|END|ABORT|ROLLBACK)\\b(?!\\s+(?:TO|PREPARED)\\b)(?!\\s+(?:WORK|TRANSACTION)\\s+TO\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final ProtocolStreams client;
    private final ProtocolStreams database;
    private final CoalescingOutput toDatabase;
    private final ProtocolSession session;
    private final ClientStatements statements;
    private static final String SEVERITY_ERROR = "ERROR";

    private final String reference;
    private final SessionLease lease;
    /** Whether the lease was last told the session is idle; the two directions race, so this is a hint only. */
    private volatile boolean reportedIdle = true;
    private final ConcurrentLinkedDeque<Expected> expected = new ConcurrentLinkedDeque<>();
    private final AtomicReference<SessionSearchPath> searchPath = new AtomicReference<>();
    private final AtomicReference<SessionRole> role = new AtomicReference<>();
    private final Map<String, String> reportedSettings = new java.util.concurrent.ConcurrentHashMap<>();
    private final Optional<LoginCredentials> kept;
    /** Whether a statement changed the role inside a transaction, which its end may undo. */
    private boolean roleChangedInTransaction;
    private volatile boolean closed;
    private volatile char transactionStatus = IDLE;

    private GatewayAnswer.Refused refusalUntilSync;
    private boolean refreshAtSync;
    private boolean forwardedSinceSync;
    private final Map<String, String> gatewayStatements = new HashMap<>();
    private final Map<String, String> gatewayPortals = new HashMap<>();
    private final List<PostgresqlMessage> gatewayGroup = new ArrayList<>();
    /** The text of each named statement passed to the database, decided again at each {@code Bind}. */
    private final Map<String, String> forwardedStatements = new HashMap<>();
    /** The deferred statements by name, with their parameter types. */
    private final Map<String, List<Integer>> deferredStatements = new HashMap<>();
    /** The {@code Bind}s of the portals of deferred statements by portal name. */
    private final Map<String, PostgresqlMessage> deferredPortals = new HashMap<>();

    private boolean errorSinceReady;
    private PostgresqlMessage heldReady;

    /** What the relay expects of the database up to its next {@code ReadyForQuery}. */
    private record Expected(Optional<InternalQuery> internal, Optional<GatewayAnswer.Refused> refusal,
            boolean refreshSchema) {
        static Expected client(final boolean refreshSchema) {
            return new Expected(Optional.empty(), Optional.empty(), refreshSchema);
        }

        static Expected refused(final GatewayAnswer.Refused refusal) {
            return new Expected(Optional.empty(), Optional.of(refusal), false);
        }

        static Expected internal(final InternalQuery query) {
            return new Expected(Optional.of(query), Optional.empty(), false);
        }
    }

    /** What the relay does when the answer of one of its own queries is complete, on the answers' thread. */
    @FunctionalInterface
    private interface Completion {
        void complete(InternalQuery query) throws IOException;
    }

    /** A query of the gateway's own on the client's session, whose answer the client never sees. */
    private static final class InternalQuery {
        private final List<List<String>> rows = new ArrayList<>();
        private final CompletableFuture<InternalQuery> done = new CompletableFuture<>();
        private final Completion completion;
        private PostgresqlMessage error;

        InternalQuery(final Completion completion) {
            this.completion = completion;
        }
    }

    PostgresqlSessionRelay(final ProtocolStreams client, final ProtocolStreams database, final ProtocolSession session,
            final String reference, final List<String> facts, final SessionLease lease,
            final Optional<LoginCredentials> kept) {
        this.lease = lease;
        this.kept = kept;
        this.client = new ProtocolStreams(client.input(),
                new CoalescingOutput(client.output(), () -> CoalescingOutput.waiting(database.input())));
        this.toDatabase = new CoalescingOutput(database.output(), () -> CoalescingOutput.waiting(client.input()));
        this.database = new ProtocolStreams(database.input(), this.toDatabase);
        this.session = session;
        this.statements = session.statements(reference);
        this.reference = reference;
        this.searchPath.set(searchPath(facts));
        this.role.set(role(facts, facts.size() > 2 && facts.get(2) != null ? facts.get(2) : ""));
        settings(facts);
    }

    /** Takes the settings of a row of {@link #CURRENT_SCHEMA}, its fifth value and the ones after it. */
    private void settings(final List<String> values) {
        for (int index = 0; index < SETTINGS.size() && index + 4 < values.size(); index++) {
            if (values.get(index + 4) != null) {
                this.reportedSettings.put(SETTINGS.get(index), values.get(index + 4));
            }
        }
    }

    /** Follows a setting PostgreSQL reports with {@code ParameterStatus}, as after {@code SET TimeZone}. */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    private void reported(final PostgresqlMessage status) {
        final String name = status.firstText();
        if (SETTINGS.contains(name)) {
            this.reportedSettings.put(name, status.secondText());
        }
    }

    /**
     * @param values the row of {@link #CURRENT_SCHEMA}: the session's schema, which is {@code null} when no schema of
     *               its path exists, and its search path, separated by commas
     * @return the session's search path
     */
    static SessionSearchPath searchPath(final List<String> values) {
        final String schema = values.isEmpty() || values.getFirst() == null ? "" : values.getFirst();
        final String path = values.size() < 2 || values.get(1) == null ? "" : values.get(1);
        return path.isEmpty() ? SessionSearchPath.of(schema)
                : new SessionSearchPath(schema, List.of(path.split(",")));
    }

    /**
     * @param values the row of {@link #CURRENT_SCHEMA}, whose third and fourth values are {@code session_user} and
     *               {@code current_user}
     * @param login  the role the client logged in as
     * @return the session's role; unchanged when the row does not name the users
     */
    static SessionRole role(final List<String> values, final String login) {
        if (values.size() < 4) {
            return SessionRole.of(login);
        }
        return SessionRole.of(login, values.get(2), values.get(3));
    }

    /**
     * Relays until either side closes; the caller closes both connections afterwards.
     *
     * @throws InterruptedException if the relay is interrupted
     */
    void run() throws InterruptedException {
        final CompletableFuture<Void> answers = CompletableFuture.runAsync(this::relayAnswers, this.session.threads());
        try {
            relayRequests();
        } catch (final IOException _) {
            // the client closed the connection, or the database did and the answers stopped
        } finally {
            this.closed = true;
            close(this.database);
        }
        try {
            answers.get();
        } catch (final ExecutionException _) {
            // the answers' relay ended with the connection
        }
    }

    private void relayRequests() throws IOException {
        while (true) {
            final PostgresqlMessage message = PostgresqlMessage.read(this.client.input());
            working();
            switch (message.type()) {
                case 'Q' -> query(message);
                case 'P' -> parse(message);
                case 'B' -> bind(message);
                case 'D', 'C' -> extended(message, message.describedKind() == 'S'
                        ? this.gatewayStatements.containsKey(message.describedName())
                        : this.gatewayPortals.containsKey(message.describedName()));
                case 'E' -> extended(message, this.gatewayPortals.containsKey(message.firstText()));
                case 'H' -> extended(message, !this.gatewayGroup.isEmpty());
                case 'S' -> sync(message);
                case 'F' -> {
                    this.expected.add(Expected.client(false));
                    message.write(this.database.output());
                }
                case 'X' -> {
                    message.write(this.database.output());
                    return;
                }
                default -> {
                    if (this.refusalUntilSync == null) {
                        message.write(this.database.output());
                    }
                }
            }
        }
    }

    private void query(final PostgresqlMessage message) throws IOException {
        final String statement = message.firstText();
        final Optional<List<String>> columns = describe(statement);
        if (columns.isPresent()) {
            answerSimple(statement, columns.get());
            return;
        }
        final Optional<GatewayAnswer> decision = decide(ClientStatement.unbound(statement, transaction()));
        if (decision.isPresent() && decision.get() instanceof GatewayAnswer.Deferred) {
            answerDeferred(statement);
            return;
        }
        if (decision.isPresent() && decision.get() instanceof final GatewayAnswer.Refused refusal) {
            this.expected.add(Expected.refused(refusal));
            PostgresqlMessage.empty('S').write(this.database.output());
            return;
        }
        final boolean refresh = refreshes(statement);
        this.expected.add(Expected.client(refresh));
        message.write(this.database.output());
        expectStatusAfter(statement);
        askSchemaIf(refresh);
    }

    private void parse(final PostgresqlMessage message) throws IOException {
        if (this.refusalUntilSync != null) {
            return;
        }
        final String name = message.firstText();
        final String statement = message.parsedStatement();
        this.deferredStatements.remove(name);
        this.forwardedStatements.remove(name);
        if (describe(statement).isPresent()) {
            this.gatewayStatements.put(name, statement);
            extended(message, true);
            return;
        }
        this.gatewayStatements.remove(name);
        final Optional<GatewayAnswer> decision = decide(ClientStatement.unbound(statement, transaction()));
        if (decision.isPresent() && decision.get() instanceof GatewayAnswer.Deferred) {
            this.gatewayStatements.put(name, statement);
            this.deferredStatements.put(name, message.parsedParameterTypes());
            extended(message, true);
            return;
        }
        if (!this.gatewayGroup.isEmpty()) {
            refuseMixed();
            return;
        }
        if (decision.isPresent() && decision.get() instanceof final GatewayAnswer.Refused refusal) {
            this.refusalUntilSync = refusal;
            return;
        }
        this.refreshAtSync |= refreshes(statement);
        message.write(this.database.output());
        this.forwardedSinceSync = true;
        expectStatusAfter(statement);
        if (!name.isEmpty()) {
            this.forwardedStatements.put(name, statement);
        }
    }

    /**
     * Binds a portal. A named statement passed to the database is decided again from its text, since the session may
     * have changed since its {@code Parse}: a driver prepares its {@code COMMIT} once and binds it at every later
     * commit, which ends a transaction of held asynchronous writes only through the gateway.
     */
    private void bind(final PostgresqlMessage message) throws IOException {
        final String forwarded = this.forwardedStatements.get(message.secondText());
        if (forwarded == null || this.refusalUntilSync != null) {
            extended(message, this.gatewayStatements.containsKey(message.secondText()));
            return;
        }
        final Optional<GatewayAnswer> decision = decide(ClientStatement.unbound(forwarded, transaction()));
        if (decision.isPresent() && decision.get() instanceof GatewayAnswer.Deferred) {
            if (this.forwardedSinceSync) {
                refuseMixed();
                return;
            }
            this.gatewayPortals.put(message.firstText(), forwarded);
            this.deferredPortals.put(message.firstText(), message);
            this.gatewayGroup.add(message);
            return;
        }
        if (decision.isPresent() && decision.get() instanceof final GatewayAnswer.Refused refusal) {
            this.refusalUntilSync = refusal;
            return;
        }
        extended(message, false);
    }

    /**
     * Takes the transaction status a forwarded {@code BEGIN}, {@code COMMIT}, or {@code ROLLBACK} leads to before the
     * database's ReadyForQuery says it: a driver sends {@code BEGIN} with the first statement of a transaction, before
     * one Sync, and the next ReadyForQuery corrects the status.
     */
    private void expectStatusAfter(final String statement) {
        if (BEGINS.matcher(statement).lookingAt()) {
            this.transactionStatus = IN_TRANSACTION;
        } else if (ENDS.matcher(statement).lookingAt()) {
            this.transactionStatus = IDLE;
        }
    }

    /**
     * Sends a message of the extended protocol on, or keeps it for the gateway's answer at the next {@code Sync}; the
     * gateway's statements and the database's do not share the messages between two {@code Sync}s.
     */
    private void extended(final PostgresqlMessage message, final boolean gateways) throws IOException {
        if (this.refusalUntilSync != null) {
            return;
        }
        if (gateways) {
            if (this.forwardedSinceSync) {
                refuseMixed();
                return;
            }
            if (message.type() == 'B') {
                this.gatewayPortals.put(message.firstText(), this.gatewayStatements.get(message.secondText()));
                if (this.deferredStatements.containsKey(message.secondText())) {
                    this.deferredPortals.put(message.firstText(), message);
                } else {
                    this.deferredPortals.remove(message.firstText());
                }
            }
            this.gatewayGroup.add(message);
            return;
        }
        if (!this.gatewayGroup.isEmpty()) {
            refuseMixed();
            return;
        }
        if (message.type() == 'B') {
            this.gatewayPortals.remove(message.firstText());
            this.deferredPortals.remove(message.firstText());
        }
        message.write(this.database.output());
        this.forwardedSinceSync = true;
    }

    private void refuseMixed() {
        this.gatewayGroup.clear();
        this.refusalUntilSync = new GatewayAnswer.Refused(NOT_SUPPORTED, ErrorMessage.error("E-PG-7")
                .message("A gateway statement and a database statement were sent between the same two Syncs.")
                .mitigation("Send the gateway statement on its own, followed by Sync, as a single statement does.")
                .toString());
    }

    private void sync(final PostgresqlMessage message) throws IOException {
        this.forwardedSinceSync = false;
        if (this.refusalUntilSync == null && !this.gatewayGroup.isEmpty()) {
            answerExtended();
            this.gatewayGroup.clear();
            this.gatewayPortals.clear();
            this.deferredPortals.clear();
            return;
        }
        this.gatewayPortals.clear();
        this.deferredPortals.clear();
        if (this.refusalUntilSync != null) {
            this.expected.add(Expected.refused(this.refusalUntilSync));
            this.refusalUntilSync = null;
        } else {
            this.expected.add(Expected.client(this.refreshAtSync));
        }
        message.write(this.database.output());
        final boolean refresh = this.refreshAtSync;
        this.refreshAtSync = false;
        askSchemaIf(refresh);
    }

    /**
     * Whether the session's facts must be asked again after the statement: it can change the search path or the role,
     * or it ends a transaction in which the role changed, whose end may undo the change.
     */
    private boolean refreshes(final String statement) {
        final boolean changesRole = CHANGES_ROLE.stream().anyMatch(pattern -> pattern.matcher(statement).find());
        if (changesRole && (this.transactionStatus != IDLE || BEGINS.matcher(statement).lookingAt())) {
            this.roleChangedInTransaction = true;
        }
        final boolean ends = this.roleChangedInTransaction && ENDS.matcher(statement).lookingAt();
        if (ends) {
            this.roleChangedInTransaction = false;
        }
        return changesRole || ends || CHANGES_SEARCH_PATH.stream().anyMatch(pattern -> pattern.matcher(statement).find());
    }

    private void askSchemaIf(final boolean refresh) throws IOException {
        if (refresh) {
            this.expected.add(Expected.internal(new InternalQuery(query -> {
                if (!query.rows.isEmpty() && query.error == null) {
                    this.searchPath.set(searchPath(query.rows.getFirst()));
                    this.role.set(role(query.rows.getFirst(), this.role.get().login()));
                    settings(query.rows.getFirst());
                } else {
                    this.role.set(this.role.get().uncertain());
                }
                if (this.heldReady != null) {
                    this.heldReady.write(this.client.output());
                    this.heldReady = null;
                }
            })));
            PostgresqlMessage.ofText('Q', CURRENT_SCHEMA).write(this.database.output());
        }
    }

    private Optional<GatewayAnswer> decide(final ClientStatement statement) {
        try {
            return this.statements.decide(statement, this.searchPath.get(), this.role.get(),
                    SessionSettings.of(this.reportedSettings));
        } catch (final RuntimeException exception) {
            return Optional.of(new GatewayAnswer.Refused(NOT_SUPPORTED, ErrorMessage.error("E-PG-5")
                    .message("The gateway cannot decide the route of the statement: {{reason}}.",
                            exception.getClass().getSimpleName())
                    .mitigation("Send the statement again; if it keeps failing, check the gateway's log and its "
                            + "configuration database.")
                    .toString()));
        }
    }

    private Optional<List<String>> describe(final String statement) {
        return this.session.describeGatewayStatement(statement);
    }

    /** Answers a gateway statement of a simple query: its rows or its command, then the session's status. */
    private void answerSimple(final String statement, final List<String> columns) throws IOException {
        waitForEarlierAnswers();
        final List<PostgresqlMessage> answer = new ArrayList<>();
        final GatewayAnswer executed = execute(statement);
        if (executed instanceof GatewayAnswer.Rows) {
            answer.add(PostgresqlMessage.rowDescription(columns));
        }
        executed(executed, answer);
        answer.addAll(notices());
        answer.add(PostgresqlMessage.ready(this.transactionStatus));
        PostgresqlMessage.writeAll(this.client.output(), answer);
    }

    /** Answers a deferred statement of a simple query, after the answers before it, with the session's status. */
    private void answerDeferred(final String statement) throws IOException {
        waitForEarlierAnswers();
        final List<PostgresqlMessage> answer = new ArrayList<>();
        executed(run(statement, List.of()), answer);
        answer.addAll(notices());
        answer.add(PostgresqlMessage.ready(this.transactionStatus));
        PostgresqlMessage.writeAll(this.client.output(), answer);
    }

    /** @return the gateway's answer to a deferred statement when it runs with its bound values */
    private GatewayAnswer run(final String statement, final List<String> values) {
        return decide(ClientStatement.bound(statement, values, transaction()))
                .orElseGet(() -> notAnswered("it passed the statement through after it deferred it"));
    }

    private ClientStatement.Transaction transaction() {
        return switch (this.transactionStatus) {
            case IDLE -> ClientStatement.Transaction.NONE;
            case FAILED -> ClientStatement.Transaction.FAILED;
            default -> ClientStatement.Transaction.OPEN;
        };
    }

    private static GatewayAnswer.Refused notAnswered(final String reason) {
        return new GatewayAnswer.Refused("58000", ErrorMessage.error("E-PG-6")
                .message("The gateway cannot answer its statement: {{reason}}.", reason)
                .mitigation("Send the statement again; if it keeps failing, check the gateway's log and its "
                        + "configuration database.")
                .toString());
    }

    /**
     * Answers the gateway's messages of the extended protocol between two {@code Sync}s, each as PostgreSQL would, and
     * skips the rest after an error, as PostgreSQL does.
     */
    private void answerExtended() throws IOException {
        waitForEarlierAnswers();
        final List<PostgresqlMessage> answer = new ArrayList<>();
        for (final PostgresqlMessage message : this.gatewayGroup) {
            if (!answerExtended(message, answer)) {
                break;
            }
        }
        answer.addAll(notices());
        answer.add(PostgresqlMessage.ready(this.transactionStatus));
        PostgresqlMessage.writeAll(this.client.output(), answer);
    }

    private boolean answerExtended(final PostgresqlMessage message, final List<PostgresqlMessage> answer)
            throws IOException {
        switch (message.type()) {
            case 'P' -> answer.add(PostgresqlMessage.empty('1'));
            case 'B' -> answer.add(PostgresqlMessage.empty('2'));
            case 'D' -> answerDescribe(message, answer);
            case 'E' -> {
                final PostgresqlMessage bind = this.deferredPortals.get(message.firstText());
                final String statement = this.gatewayPortals.get(message.firstText());
                return executed(bind == null ? execute(statement) : runBound(statement, bind), answer);
            }
            case 'C' -> {
                (message.describedKind() == 'S' ? this.gatewayStatements : this.gatewayPortals)
                        .remove(message.describedName());
                (message.describedKind() == 'S' ? this.deferredStatements : this.deferredPortals)
                        .remove(message.describedName());
                answer.add(PostgresqlMessage.empty('3'));
            }
            default -> {
                // a Flush: the answer follows at the Sync
            }
        }
        return true;
    }

    private void answerDescribe(final PostgresqlMessage message, final List<PostgresqlMessage> answer) {
        final boolean statement = message.describedKind() == 'S';
        if (statement) {
            final List<Integer> types = this.deferredStatements.get(message.describedName());
            answer.add(types == null ? PostgresqlMessage.noParameters() : PostgresqlMessage.parameterDescription(types));
        }
        final String described = (statement ? this.gatewayStatements : this.gatewayPortals)
                .get(message.describedName());
        final List<String> columns = describe(described).orElse(List.of());
        answer.add(columns.isEmpty() ? PostgresqlMessage.empty('n') : PostgresqlMessage.rowDescription(columns));
    }

    private GatewayAnswer runBound(final String statement, final PostgresqlMessage bind) {
        final List<String> values;
        try {
            values = bind.boundValues();
        } catch (final IllegalArgumentException binary) {
            return new GatewayAnswer.Refused(NOT_SUPPORTED, binary.getMessage());
        }
        return run(statement, values);
    }

    /** @return whether the statement succeeded */
    private boolean executed(final GatewayAnswer executed, final List<PostgresqlMessage> answer) throws IOException {
        switch (executed) {
            case final GatewayAnswer.Rows rows -> {
                rows.rows().forEach(row -> answer.add(PostgresqlMessage.dataRow(row)));
                answer.add(PostgresqlMessage.ofText('C', rows.commandTag()));
            }
            case GatewayAnswer.Completed(final String commandTag, final String warning) -> {
                if (!warning.isEmpty()) {
                    answer.add(PostgresqlMessage.notice(warning));
                }
                answer.add(PostgresqlMessage.ofText('C', commandTag));
            }
            case GatewayAnswer.Accepted(final String commandTag, final String warning) -> {
                if (!warning.isEmpty()) {
                    answer.add(PostgresqlMessage.notice(warning));
                }
                answer.add(PostgresqlMessage.ofText('C', commandTag));
            }
            case GatewayAnswer.EndsTransaction(final String statement, final GatewayAnswer ending) -> {
                final InternalQuery ended = internal(PostgresqlMessage.ofText('Q', statement));
                if (ended.error != null) {
                    answer.add(ended.error);
                    return false;
                }
                return executed(ending, answer);
            }
            case GatewayAnswer.Refused(final String sqlState, final String message) -> {
                answer.add(PostgresqlMessage.error(SEVERITY_ERROR, sqlState, message));
                return false;
            }
            case GatewayAnswer.Deferred _ -> {
                final GatewayAnswer.Refused refused = notAnswered("it deferred the statement again when it ran");
                answer.add(PostgresqlMessage.error(SEVERITY_ERROR, refused.sqlState(), refused.message()));
                return false;
            }
        }
        return true;
    }

    private GatewayAnswer execute(final String statement) {
        try {
            return this.session.gatewayStatement(statement, this.searchPath.get().schema(), this.reference, new SessionAccess())
                    .orElseThrow(() -> new IllegalStateException("The statement is not the gateway's."));
        } catch (final RuntimeException exception) {
            return notAnswered(exception.getMessage());
        }
    }

    /** Sends a {@code Sync} of the gateway's own, whose answer comes after every earlier one, with the status. */
    private void waitForEarlierAnswers() throws IOException {
        internal(PostgresqlMessage.empty('S'));
    }

    private InternalQuery internal(final PostgresqlMessage message) throws IOException {
        final InternalQuery query = new InternalQuery(_ -> {
            // the requests' thread waits for it
        });
        this.expected.add(Expected.internal(query));
        message.write(this.database.output());
        this.toDatabase.send();
        try {
            return query.done.get();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("The session was interrupted.", interrupted);
        } catch (final ExecutionException failed) {
            throw new IOException("The database closed the session.", failed.getCause());
        }
    }

    /** The client's own session, as the gateway asks it about one of its statements. */
    private final class SessionAccess implements ClientSessionAccess {
        @Override
        public ClientSessionFacts facts(final Set<String> schemas) {
            if (PostgresqlSessionRelay.this.transactionStatus != IDLE) {
                return new ClientSessionFacts("", true, Set.of());
            }
            final InternalQuery query = ask("SELECT current_user, n.nspname FROM (SELECT 1) one LEFT JOIN "
                    + "pg_catalog.pg_namespace n ON n.nspname = ANY (ARRAY[" + schemas.stream()
                            .map(PostgresqlSessionRelay::literal).collect(Collectors.joining(", "))
                    + "]::text[]) AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')");
            if (query.error != null || query.rows.isEmpty()) {
                throw new IllegalStateException(query.error == null ? "no answer" : query.error.errorField('M'));
            }
            return new ClientSessionFacts(query.rows.getFirst().get(0), false, query.rows.stream()
                    .map(row -> row.get(1)).filter(Objects::nonNull).collect(Collectors.toSet()));
        }

        @Override
        public boolean roleChanged() {
            return PostgresqlSessionRelay.this.role.get().changed();
        }

        @Override
        public Optional<String> login() {
            return Optional.of(PostgresqlSessionRelay.this.role.get().login());
        }

        @Override
        public SessionSettings settings() {
            return SessionSettings.of(PostgresqlSessionRelay.this.reportedSettings);
        }

        @Override
        public Optional<LoginCredentials> keptLogin() {
            return PostgresqlSessionRelay.this.kept;
        }

        @Override
        public List<List<String>> rows(final String sql) throws ProviderException {
            final InternalQuery query = ask(sql);
            if (query.error != null) {
                throw new ProviderException(query.error.errorField('C'), query.error.errorField('M'), null);
            }
            return List.copyOf(query.rows);
        }

        private InternalQuery ask(final String sql) {
            try {
                return internal(PostgresqlMessage.ofText('Q', sql));
            } catch (final IOException exception) {
                throw new IllegalStateException(exception.getMessage(), exception);
            }
        }
    }

    /** @return a string constant that means the text whatever {@code standard_conforming_strings} is */
    static String literal(final String text) {
        return "E'" + text.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /** @return a quoted identifier */
    static String identifier(final String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private void relayAnswers() {
        try {
            while (!this.closed) {
                answer(PostgresqlMessage.read(this.database.input()));
            }
        } catch (final IOException _) {
            // the database closed the connection, or the client did and the requests stopped
        } finally {
            this.expected.forEach(next -> next.internal()
                    .ifPresent(query -> query.done.completeExceptionally(new EOFException("The session closed."))));
            close(this.client);
        }
    }

    private void answer(final PostgresqlMessage message) throws IOException {
        final Expected next = this.expected.peek();
        final Optional<InternalQuery> internal = next == null ? Optional.empty() : next.internal();
        if (internal.isPresent()) {
            internalAnswer(internal.get(), message);
            return;
        }
        switch (message.type()) {
            case 'E' -> {
                this.errorSinceReady = true;
                message.write(this.client.output());
            }
            case 'Z' -> ready(message);
            case 'S' -> {
                reported(message);
                message.write(this.client.output());
            }
            default -> message.write(this.client.output());
        }
    }

    private void ready(final PostgresqlMessage message) throws IOException {
        this.transactionStatus = message.transactionStatus();
        final Expected done = this.expected.poll();
        final Optional<GatewayAnswer.Refused> refusal = done == null ? Optional.empty() : done.refusal();
        if (refusal.isPresent() && !this.errorSinceReady) {
            PostgresqlMessage.error(SEVERITY_ERROR, refusal.get().sqlState(), refusal.get().message())
                    .write(this.client.output());
        }
        this.errorSinceReady = false;
        final List<PostgresqlMessage> notices = notices();
        if (!notices.isEmpty()) {
            PostgresqlMessage.writeAll(this.client.output(), notices);
        }
        if (done != null && done.refreshSchema()) {
            this.heldReady = message;
        } else {
            message.write(this.client.output());
            idleIfDone();
        }
    }

    /** @return the gateway's warnings for the client, as notices before the answer's ReadyForQuery */
    private List<PostgresqlMessage> notices() {
        return this.statements.notices().stream().map(PostgresqlMessage::notice).toList();
    }

    /** Tells the lease that the session works, from the client's request on. */
    private void working() {
        if (this.reportedIdle) {
            this.reportedIdle = false;
            this.lease.inTransaction(true);
        }
    }

    /**
     * Tells the lease that the session is idle once the client has its {@code ReadyForQuery} outside a transaction
     * and nothing else is pending. A statement the client sends at that very moment may still be ended by a drain,
     * as PostgreSQL's own fast shutdown ends it.
     */
    private void idleIfDone() {
        if (this.transactionStatus == IDLE && this.expected.isEmpty() && this.heldReady == null
                && !this.reportedIdle) {
            this.reportedIdle = true;
            this.lease.inTransaction(false);
        }
    }

    private void internalAnswer(final InternalQuery query, final PostgresqlMessage message) throws IOException {
        switch (message.type()) {
            case 'D' -> query.rows.add(message.values());
            case 'E' -> query.error = message;
            case 'T', 'C', 'I', 'n' -> {
                // the gateway's own query: its answer is not the client's
            }
            case 'Z' -> {
                this.expected.poll();
                this.transactionStatus = message.transactionStatus();
                query.completion.complete(query);
                query.done.complete(query);
                idleIfDone();
            }
            case 'S' -> {
                reported(message);
                message.write(this.client.output());
            }
            default -> message.write(this.client.output());
        }
    }

    private static void close(final ProtocolStreams side) {
        try {
            side.output().close();
        } catch (final IOException _) {
            // already closed
        }
    }
}
