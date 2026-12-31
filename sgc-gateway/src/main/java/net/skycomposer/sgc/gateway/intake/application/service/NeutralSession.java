package net.skycomposer.sgc.gateway.intake.application.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.Locale;

import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.MetadataQuery;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.intake.domain.NeutralProtocolAdmission;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;

/**
 * One logged-in session of the gateway's WebSocket protocol (ADR-152): it runs the client's commands on its provider's
 * session of the client's own login, keeps the handles of its open results and prepared statements, and tells the
 * session keeper whether it is in a transaction (ADR-181). The gateway decides each statement, commit, and rollback as
 * for PostgreSQL's wire protocol, so an asynchronous write is taken into the write log the same way (ADR-150), and the
 * session keeps the warnings it has for the client until they go out with the next answer. Its commands come one after
 * the other; only
 * {@link #cancel()} comes from another thread.
 */
public final class NeutralSession implements AutoCloseable {
    /** The attribute that says whether each statement commits on its own. */
    public static final String AUTOCOMMIT = "autocommit";
    /** The attribute that names the schema of unqualified names. */
    public static final String CURRENT_SCHEMA = "currentSchema";
    /** The attribute that makes the session's transactions read-only. */
    public static final String READ_ONLY = "readOnly";
    /** The attribute of the most lag, in transactions, the session accepts for a routed read (ADR-84). */
    public static final String MAX_READ_LAG_TRANSACTIONS = "maxReadLagTransactions";
    private static final String UNKNOWN_HANDLE = "E-SGC-55";
    private static final String COMMIT = "COMMIT";
    private static final String ROLLBACK = "ROLLBACK";
    /** The decisions of a session without the gateway's statement decisions: every statement passes through. */
    static final ClientStatements PASSES = (statement, searchPath, role) -> Optional.empty();

    /**
     * The gateway's decisions on a session's statements, and the role they run as.
     *
     * @param statements the decisions, which keep the session's transaction between its statements
     * @param role       the login the session's statements run as
     * @param own        the gateway's answers to its own statements
     * @param kept       the login the gateway can open another session with
     */
    record Decisions(ClientStatements statements, SessionRole role, OwnStatements own,
            Optional<LoginCredentials> kept, Optional<Reads> reads) {
        /**
         * @param statements the decisions
         * @param role       the login the session's statements run as
         * @param own        the gateway's answers to its own statements
         * @param kept       the login the gateway can open another session with
         */
        Decisions(final ClientStatements statements, final SessionRole role, final OwnStatements own,
                final Optional<LoginCredentials> kept) {
            this(statements, role, own, kept, Optional.empty());
        }

        /**
         * @param statements the decisions
         * @param role       the login the session's statements run as
         */
        Decisions(final ClientStatements statements, final SessionRole role) {
            this(statements, role, OwnStatements.NONE, Optional.empty());
        }
    }

    /** The SQLSTATE of a read that no database of its schema can answer yet (E-SGC-187). */
    private static final String NOT_CAUGHT_UP = "55000";

    /**
     * The routing of a session's reads of exclusive replicable virtual schemas (ADR-84).
     *
     * @param router routes each read
     * @param opener opens a session of the client's own login on a subscriber
     */

    record Reads(ReadRouter router, Opener opener) {
    }

    /** Opens a session of the client's own login on one of a schema's databases. */
    @FunctionalInterface
    interface Opener {
        /**
         * @param database the database
         * @param login    the client's own login
         * @return a session of the login on the database
         * @throws ProviderException when the database refuses the login
         */
        ProviderSession open(String database, LoginCredentials login) throws ProviderException;
    }

    /** The gateway's answers to its own statements in one session, such as those of long reads (ADR-66, ADR-144). */
    @FunctionalInterface
    interface OwnStatements {
        /** Answers none. */
        OwnStatements NONE = (statement, sessionSchema, access) -> Optional.empty();

        /**
         * @param statement     the statement
         * @param sessionSchema the session's current schema
         * @param access        the client's own session
         * @return the answer, or empty when the statement is not the gateway's
         */
        Optional<GatewayAnswer> answer(String statement, String sessionSchema, ClientSessionAccess access);
    }

    private static final Pattern SETS_AUTHORIZATION = Pattern.compile(
            "(?is)(^|;)\\s*SET\\s+(SESSION\\s+)?SESSION\\s+AUTHORIZATION\\b(?!\\s+DEFAULT\\b)");
    private static final Pattern RESETS_AUTHORIZATION = Pattern.compile(
            "(?is)(^|;)\\s*(RESET\\s+SESSION\\s+AUTHORIZATION|SET\\s+(SESSION\\s+)?SESSION\\s+AUTHORIZATION\\s+DEFAULT)\\b");
    private static final Pattern DISCARDS_ALL = Pattern.compile("(?is)(^|;)\\s*DISCARD\\s+ALL\\b");
    private static final Pattern SETS_ROLE = Pattern.compile(
            "(?is)(^|;)\\s*SET\\s+(SESSION\\s+)?ROLE\\b(?!\\s+NONE\\b)");
    private static final Pattern SETS_ROLE_LOCALLY = Pattern.compile("(?is)(^|;)\\s*SET\\s+LOCAL\\s+(ROLE|SESSION\\s+"
            + "AUTHORIZATION)\\b");
    private static final Pattern RESETS_ROLE = Pattern.compile(
            "(?is)(^|;)\\s*(RESET\\s+(ROLE|ALL)|SET\\s+(SESSION\\s+)?ROLE\\s+NONE|DISCARD\\s+ALL)\\b");
    private static final Pattern CHANGES_SETTINGS = Pattern.compile("(?is)(^|;)\\s*(SET|RESET|DISCARD)\\b");

    /** A provider call whose failure fails an open transaction. */
    @FunctionalInterface
    private interface Run<T> {
        T run() throws ProviderException;
    }

    private final ProviderSession session;
    private final SessionLease lease;
    /** The SQLSTATE of a session that ends because its access token expired. */
    static final String TOKEN_EXPIRED = "08006";

    private final CompletableFuture<Refusal> end = new CompletableFuture<>();
    private final Map<Integer, ResultRows> results = new ConcurrentHashMap<>();
    private final Map<Integer, ProviderSession.PreparedStatement> statements = new ConcurrentHashMap<>();
    private final Map<Integer, String> texts = new ConcurrentHashMap<>();
    private final AtomicInteger handles = new AtomicInteger();
    private final ClientStatements decisions;
    private final OwnStatements own;
    private final Optional<LoginCredentials> kept;
    private final Optional<Reads> reads;
    /** The session's sessions on the subscribers its reads were routed to, by database. */
    private final Map<String, ProviderSession> replicas = new LinkedHashMap<>();
    /** The sessions the open results were read on, by handle, when not on the session's own. */
    private final Map<Integer, ProviderSession> resultSessions = new ConcurrentHashMap<>();
    private ReadFloor floor = ReadFloor.none();
    private OptionalLong maxReadLag = OptionalLong.empty();
    /**
     * Whether a statement other than a routed read ran since the last routed read; true at the start, so a new
     * session's first read is at least at the reference's applied position, also after a reconnect to another instance.
     */
    private boolean wrote = true;
    /** Whether a statement changed a setting of the session, so another session of its login would differ. */
    private boolean settingsChanged;
    private final SessionRole login;
    /** Whether a statement set the session's authorization or role, so its grants are not the login's (ADR-150). */
    private boolean authorizationSet;
    private boolean roleSet;
    private boolean roleSetLocally;
    private final List<String> warnings = new ArrayList<>();
    private boolean autocommitOn = true;
    private boolean readOnly;
    private boolean failed;
    private String schema;

    /**
     * @param session  the provider's session of the client's own login
     * @param lease    the session's lease of the instance's session limit
     * @param tokenEnd completes with the message that ends the session when its token expires; never for a password
     */
    NeutralSession(final ProviderSession session, final SessionLease lease, final CompletableFuture<String> tokenEnd) {
        this(session, lease, tokenEnd, new Decisions(PASSES, SessionRole.of("")));
    }

    /**
     * @param session   the provider's session of the client's own login
     * @param lease     the session's lease of the instance's session limit
     * @param tokenEnd  completes with the message that ends the session when its token expires; never for a password
     * @param decisions the gateway's decisions on the session's statements, and the role they run as
     */
    NeutralSession(final ProviderSession session, final SessionLease lease, final CompletableFuture<String> tokenEnd,
            final Decisions decisions) {
        this.session = session;
        this.lease = lease;
        this.decisions = decisions.statements();
        this.own = decisions.own();
        this.kept = decisions.kept();
        this.reads = decisions.reads();
        this.login = decisions.role();
        lease.end().thenAccept(refused -> this.end.complete(new Refusal(refused.sqlState(), refused.message())));
        tokenEnd.thenAccept(message -> this.end.complete(new Refusal(TOKEN_EXPIRED, message)));
    }

    /** @return completes with why the session ends: the instance drains, or the token expired */
    public CompletableFuture<Refusal> end() {
        return this.end;
    }

    /**
     * @param sql        the statement
     * @param firstChunk how many rows of a result the answer carries at most
     * @return the statement's result
     * @throws ProviderException when the database refuses the statement
     */
    // [impl -> dsn~write-mode-chosen-per-transaction~1]
    public NeutralResult execute(final String sql, final int firstChunk) throws ProviderException {
        final Optional<NeutralResult> owned = own(sql);
        if (owned.isPresent()) {
            return owned.get();
        }
        final Optional<GatewayAnswer> decided = decide(ClientStatement.unbound(sql, status()));
        if (decided.isEmpty()) {
            final Optional<StatementRouterUseCase.Plan> plan = plan(sql);
            if (plan.isPresent()) {
                return routed(sql, plan.get(), firstChunk);
            }
            this.wrote = true;
            return ran(sql, () -> answer(this.session.execute(sql), firstChunk));
        }
        this.wrote = true;
        return answered(decided.get(), sql, List.of(), () -> answer(this.session.execute(sql), firstChunk));
    }

    /**
     * @return the routed read of an exclusive replicable virtual schema, outside a transaction; empty for any other
     *         statement, or a session without routing
     */
    private Optional<StatementRouterUseCase.Plan> plan(final String sql) throws ProviderException {
        if (this.reads.isEmpty() || !this.autocommitOn) {
            return Optional.empty();
        }
        return this.reads.get().router().plan(sql, searchPath().schema(), repeatable());
    }

    /**
     * @return whether the gateway can open another session of the client's login that reads as this one: a login it
     *         keeps, a token or the password of an {@code sgc-jdbc} session, whose session has changed none of its
     *         settings or its role
     */
    private boolean repeatable() {
        return this.kept.isPresent() && !this.settingsChanged
                && !this.authorizationSet && !this.roleSet;
    }

    /**
     * Runs a routed read on the first of its schema's databases that admits it, and names its read boundary (ADR-84);
     * after a write of the session, the floor first rises to the reference's applied position, which includes it.
     */
    // [impl -> dsn~read-write-routing~1]
    private NeutralResult routed(final String sql, final StatementRouterUseCase.Plan plan, final int firstChunk)
            throws ProviderException {
        final Reads routing = this.reads.get();
        final boolean afterWrite = this.wrote;
        final StatementRouterUseCase.Answer read = routing.router().read(plan, this.floor, this.maxReadLag,
                this.login.login(), afterWrite, database -> database.equals(plan.reference())
                        ? this.session.execute(sql)
                        : replica(routing, database).execute(sql));
        this.wrote = false;
        this.floor = this.floor.raisedTo(read.boundary());
        final ProviderSession answering = read.database().equals(plan.reference()) ? this.session
                : this.replicas.get(read.database());
        final NeutralResult answer = answer(read.result(), firstChunk);
        if (answer instanceof final NeutralResult.ResultSet rows) {
            if (rows.more() && answering != this.session) {
                this.resultSessions.put(rows.handle(), answering);
            }
            return rows.bounded(read.boundary());
        }
        return answer;
    }

    /**
     * @return the session's read-only session on a subscriber, opened with the client's own login on the first read
     *         routed there; a subscriber whose session still holds an open result refuses the read, so the next
     *         database answers it
     */
    private ProviderSession replica(final Reads routing, final String database) throws ProviderException {
        ProviderSession replica = this.replicas.get(database);
        if (replica != null && this.resultSessions.containsValue(replica)) {
            throw new ProviderException(NOT_CAUGHT_UP,
                    "The session's session on " + database + " still holds an open result.", null);
        }
        if (replica == null) {
            replica = routing.opener().open(database, this.kept.orElseThrow());
            try {
                replica.setReadOnly(true);
            } catch (final ProviderException refused) {
                replica.close();
                throw refused;
            }
            this.replicas.put(database, replica);
        }
        final String current = searchPath().schema();
        if (!current.isEmpty()) {
            replica.setCurrentSchema(current);
        }
        return replica;
    }

    /**
     * @param sql the statements, run as one batch
     * @return the rows each statement changed
     * @throws ProviderException when the database refuses the batch
     */
    public NeutralResult.RowCounts executeBatch(final List<String> sql) throws ProviderException {
        final List<Long> counts = new ArrayList<>();
        final List<String> passing = new ArrayList<>();
        for (final String statement : sql) {
            final Optional<GatewayAnswer> decided = decide(ClientStatement.unbound(statement, status()));
            if (decided.isEmpty()) {
                passing.add(statement);
                continue;
            }
            counts.addAll(passBatch(passing));
            counts.add(count(answered(decided.get(), statement, List.of(),
                    () -> answer(this.session.execute(statement), 1))));
        }
        counts.addAll(passBatch(passing));
        return new NeutralResult.RowCounts(counts);
    }

    private List<Long> passBatch(final List<String> passing) throws ProviderException {
        if (passing.isEmpty()) {
            return List.of();
        }
        final List<String> batch = List.copyOf(passing);
        passing.clear();
        final List<Long> counts = ran("", () -> {
            final NeutralResult.RowCounts ran = counts(this.session.executeBatch(batch));
            ran();
            return ran;
        }).counts();
        batch.forEach(this::changedSettings);
        return counts;
    }

    /**
     * @param sql a statement with parameters, marked {@code ?}
     * @return the prepared statement's handle
     * @throws ProviderException when the database refuses the statement
     */
    public int prepare(final String sql) throws ProviderException {
        final int handle = this.handles.incrementAndGet();
        this.statements.put(handle, this.session.prepare(sql));
        this.texts.put(handle, this.session.nativeMarkers(sql));
        return handle;
    }

    /**
     * @param handle        a prepared statement's handle
     * @param parameterSets the parameters of one run, or of a batch of several
     * @param firstChunk    how many rows of a result the answer carries at most
     * @return the result of one run, or the row counts of a batch
     * @throws ProviderException when the database refuses, or when the handle is unknown
     */
    public NeutralResult executePrepared(final int handle, final List<List<Object>> parameterSets,
            final int firstChunk) throws ProviderException {
        final ProviderSession.PreparedStatement statement = known(this.statements, handle, "prepared statement");
        final String sql = this.texts.get(handle);
        if (parameterSets.size() == 1) {
            final List<Object> parameters = parameterSets.getFirst();
            final Optional<NeutralResult> owned = parameters.isEmpty() ? own(sql) : Optional.empty();
            if (owned.isPresent()) {
                return owned.get();
            }
            final Optional<GatewayAnswer> decided = decide(ClientStatement.unbound(sql, status()));
            if (decided.isEmpty()) {
                return ran(sql, () -> answer(statement.execute(parameters), firstChunk));
            }
            return answered(decided.get(), sql, parameters, () -> answer(statement.execute(parameters), firstChunk));
        }
        final List<Long> counts = new ArrayList<>();
        final List<List<Object>> passing = new ArrayList<>();
        for (final List<Object> parameters : parameterSets) {
            final Optional<GatewayAnswer> decided = decide(ClientStatement.unbound(sql, status()));
            if (decided.isEmpty()) {
                passing.add(parameters);
                continue;
            }
            counts.addAll(passPrepared(statement, sql, passing));
            counts.add(count(answered(decided.get(), sql, parameters,
                    () -> answer(statement.execute(parameters), 1))));
        }
        counts.addAll(passPrepared(statement, sql, passing));
        return new NeutralResult.RowCounts(counts);
    }

    private List<Long> passPrepared(final ProviderSession.PreparedStatement statement, final String sql,
            final List<List<Object>> passing) throws ProviderException {
        if (passing.isEmpty()) {
            return List.of();
        }
        final List<List<Object>> batch = List.copyOf(passing);
        passing.clear();
        return ran(sql, () -> {
            final NeutralResult.RowCounts counts = counts(statement.executeBatch(batch));
            ran();
            return counts;
        }).counts();
    }

    /**
     * @param handle a prepared statement's handle
     * @throws ProviderException when the database refuses, or when the handle is unknown
     */
    public void closePrepared(final int handle) throws ProviderException {
        known(this.statements, handle, "prepared statement").close();
        this.statements.remove(handle);
        this.texts.remove(handle);
    }

    /**
     * @param handle a result's handle
     * @param rows   how many rows the chunk carries at most
     * @return the next chunk of the result, which closes when nothing is left
     * @throws ProviderException when the database refuses, or when the handle is unknown
     */
    public NeutralResult.ResultSet fetch(final int handle, final int rows) throws ProviderException {
        final ResultRows result = known(this.results, handle, "result");
        final List<List<Object>> chunk = result.fetch(rows);
        if (chunk.size() < rows) {
            closeResult(handle);
            return new NeutralResult.ResultSet(0, result.columns(), chunk, false);
        }
        return new NeutralResult.ResultSet(handle, result.columns(), chunk, true);
    }

    /**
     * @param handle a result's handle
     * @throws ProviderException when the database refuses, or when the handle is unknown
     */
    public void closeResult(final int handle) throws ProviderException {
        known(this.results, handle, "result").close();
        this.results.remove(handle);
        this.resultSessions.remove(handle);
    }

    /**
     * @param query      what the client asks about the database's objects
     * @param firstChunk how many rows the answer carries at most
     * @return the answer as a result
     * @throws ProviderException when the database refuses
     */
    public NeutralResult.ResultSet metadata(final MetadataQuery query, final int firstChunk)
            throws ProviderException {
        return chunked(this.session.metadata(query), firstChunk);
    }

    /**
     * @return the session's attributes: whether each statement commits on its own, the current schema, and whether
     *         its transactions are read-only
     * @throws ProviderException when the database refuses
     */
    public Map<String, Object> attributes() throws ProviderException {
        final Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put(AUTOCOMMIT, this.autocommitOn);
        attributes.put(CURRENT_SCHEMA, this.session.currentSchema());
        attributes.put(READ_ONLY, this.readOnly);
        if (this.maxReadLag.isPresent()) {
            attributes.put(MAX_READ_LAG_TRANSACTIONS, this.maxReadLag.getAsLong());
        }
        return attributes;
    }

    /**
     * @param autocommit    whether each statement commits on its own, unchanged when empty
     * @param currentSchema the schema of unqualified names, unchanged when empty
     * @param readOnly      whether the session's transactions are read-only, unchanged when empty
     * @throws ProviderException when the database refuses
     */
    public void setAttributes(final Optional<Boolean> autocommit, final Optional<String> currentSchema,
            final Optional<Boolean> readOnly) throws ProviderException {
        if (currentSchema.isPresent()) {
            this.session.setCurrentSchema(currentSchema.get());
            this.schema = currentSchema.get();
        }
        if (readOnly.isPresent()) {
            this.session.setReadOnly(readOnly.get());
            this.readOnly = readOnly.get();
        }
        if (autocommit.isPresent()) {
            final boolean on = autocommit.get();
            if (on && !this.autocommitOn && this.decisions != PASSES) {
                commit();
            }
            this.session.setAutocommit(autocommit.get());
            this.autocommitOn = autocommit.get();
            if (this.autocommitOn) {
                this.lease.inTransaction(false);
            }
        }
    }

    /**
     * @param maxReadLagTransactions the most lag, in transactions, the session accepts for a routed read; empty for any
     */
    public void acceptReadLag(final OptionalLong maxReadLagTransactions) {
        this.maxReadLag = maxReadLagTransactions;
    }

    /** @throws ProviderException when the database refuses the commit */
    public void commit() throws ProviderException {
        try {
            final Optional<GatewayAnswer> decided = decide(ClientStatement.unbound(COMMIT, status()));
            if (decided.isEmpty()) {
                this.session.commit();
            } else {
                answered(decided.get(), COMMIT, List.of(), () -> {
                    this.session.commit();
                    return new NeutralResult.RowCount(0);
                });
            }
        } finally {
            ended();
        }
    }

    /** @throws ProviderException when the database refuses the rollback */
    public void rollback() throws ProviderException {
        try {
            decide(ClientStatement.unbound(ROLLBACK, status()));
            this.session.rollback();
        } finally {
            ended();
        }
    }

    /**
     * @return the warnings the gateway has for the client since the last answer, each given once, such as
     *         {@code W-SGC-96} of an asynchronous write; they go out with the answer of the command that ran last
     */
    public List<String> warnings() {
        final List<String> all = new ArrayList<>(this.warnings);
        this.warnings.clear();
        all.addAll(this.decisions.notices());
        return List.copyOf(all);
    }

    /**
     * Releases what an open result of an autocommit session holds in the database, after the client stopped reading it
     * (ADR-187); in the client's own transaction the result stays as it is.
     *
     * @param maxBytes the most bytes of the result's rest the gateway keeps in memory
     * @return what the release did
     * @throws ProviderException when the database fails while the rest is read or the transaction ends
     */
    public ProviderSession.IdleRelease releaseIdleResult(final long maxBytes) throws ProviderException {
        if (this.autocommitOn && !this.results.isEmpty()) {
            return this.session.releaseIdleResult(maxBytes);
        }
        return ProviderSession.IdleRelease.NOTHING_HELD;
    }

    /** Asks the database to cancel the statement that runs now, from any thread. */
    public void cancel() {
        this.session.cancel();
    }

    /** Closes the provider's session, which ends an open transaction, and gives the lease back. */
    @Override
    public void close() {
        try {
            this.replicas.values().forEach(ProviderSession::close);
            this.session.close();
        } finally {
            this.lease.close();
        }
    }

    private NeutralResult answer(final StatementResult result, final int firstChunk) throws ProviderException {
        ran();
        return switch (result) {
            case StatementResult.Rows(final ResultRows rows) -> chunked(rows, firstChunk);
            case StatementResult.UpdateCount(final long count) -> new NeutralResult.RowCount(count);
        };
    }

    private NeutralResult.ResultSet chunked(final ResultRows rows, final int firstChunk) throws ProviderException {
        final List<List<Object>> chunk = rows.fetch(firstChunk);
        if (chunk.size() < firstChunk) {
            rows.close();
            return new NeutralResult.ResultSet(0, rows.columns(), chunk, false);
        }
        final int handle = this.handles.incrementAndGet();
        this.results.put(handle, rows);
        return new NeutralResult.ResultSet(handle, rows.columns(), chunk, true);
    }

    /** A statement ran: without autocommit, the session is now in a transaction. */
    private void ran() {
        if (!this.autocommitOn) {
            this.lease.inTransaction(true);
        }
    }

    private static NeutralResult.RowCounts counts(final long[] counts) {
        return new NeutralResult.RowCounts(Arrays.stream(counts).boxed().toList());
    }

    private static <T> T known(final Map<Integer, T> handles, final int handle, final String kind)
            throws ProviderException {
        final T known = handles.get(handle);
        if (known == null) {
            throw new ProviderException(NeutralProtocolAdmission.PROTOCOL_VIOLATION,
                    ErrorMessage.error(UNKNOWN_HANDLE).message("The session has no {{kind|uq}} of the handle {{handle}}.",
                            kind, handle)
                            .mitigation("Use a handle that the session answered and has not closed; a result closes "
                                    + "when its last chunk was fetched.")
                            .toString(), null);
        }
        return known;
    }

    private Optional<GatewayAnswer> decide(final ClientStatement statement) throws ProviderException {
        if (this.decisions == PASSES) {
            return Optional.empty();
        }
        return this.decisions.decide(statement, searchPath(), role(), settings());
    }

    /** @return the session's settings, as its provider tracks them; none when the database cannot tell */
    private SessionSettings settings() {
        try {
            return this.session.settings();
        } catch (final ProviderException _) {
            return SessionSettings.none();
        }
    }

    /**
     * Gives the gateway's answer to a statement it decided: a refusal fails it, a deferral asks again with its
     * parameters as it runs, a write the gateway took answers with no rows and its warning, and the end of a
     * transaction that held asynchronous writes ends the database's transaction first.
     */
    private NeutralResult answered(final GatewayAnswer decided, final String sql, final List<Object> parameters,
            final Run<NeutralResult> passes) throws ProviderException {
        return switch (decided) {
            case GatewayAnswer.Refused(final String sqlState, final String message) -> {
                if (!this.autocommitOn) {
                    this.failed = true;
                }
                throw new ProviderException(sqlState, message, null);
            }
            case GatewayAnswer.Deferred _ -> {
                final Optional<GatewayAnswer> bound = decide(ClientStatement.bound(sql, text(parameters), status()));
                if (bound.isEmpty() || bound.get() instanceof GatewayAnswer.Deferred) {
                    yield ran(sql, passes);
                }
                yield answered(bound.get(), sql, parameters, passes);
            }
            case GatewayAnswer.Accepted accepted -> {
                warn(accepted.warning());
                ran();
                yield new NeutralResult.RowCount(0);
            }
            case GatewayAnswer.EndsTransaction(final String statement, final GatewayAnswer answer) -> {
                if (COMMIT.equals(statement.toUpperCase(Locale.ROOT))) {
                    this.session.commit();
                } else {
                    this.session.rollback();
                }
                ended();
                yield answered(answer, sql, parameters, () -> new NeutralResult.RowCount(0));
            }
            case GatewayAnswer.Completed completed -> {
                warn(completed.warning());
                yield new NeutralResult.RowCount(changedRows(completed.commandTag()));
            }
            case GatewayAnswer.Rows rows -> rows(rows);
        };
    }

    /**
     * Answers one of the gateway's own statements, such as {@code sgc.submit_query}, with the gateway's rows as text
     * columns (ADR-66, ADR-144).
     */
    private Optional<NeutralResult> own(final String sql) throws ProviderException {
        final Optional<GatewayAnswer> answer;
        try {
            answer = this.own.answer(sql, searchPath().schema(), new OwnSessionAccess());
        } catch (final IllegalStateException unanswered) {
            throw new ProviderException("0A000", unanswered.getMessage(), unanswered);
        }
        if (answer.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(answered(answer.get(), sql, List.of(), () -> new NeutralResult.RowCount(0)));
    }

    private static NeutralResult.ResultSet rows(final GatewayAnswer.Rows rows) {
        return new NeutralResult.ResultSet(0, rows.columns().stream()
                .map(column -> new ResultColumn(column, "VARCHAR", "text", 0, 0, true)).toList(),
                rows.rows().stream().map(row -> (List<Object>) new ArrayList<Object>(row)).toList(), false);
    }

    /** The client's own session, as the gateway asks it about one of its statements. */
    private final class OwnSessionAccess implements ClientSessionAccess {
        @Override
        public ClientSessionFacts facts(final Set<String> schemas) {
            throw new IllegalStateException(ErrorMessage.error("E-SGC-154")
                    .message("The gateway's statement needs facts of the session that the WebSocket protocol does not "
                            + "give yet.")
                    .mitigation("Run it through PostgreSQL's wire protocol.").toString());
        }

        @Override
        public boolean roleChanged() {
            return role().changed();
        }

        @Override
        public Optional<LoginCredentials> keptLogin() {
            return NeutralSession.this.kept;
        }

        @Override
        public Optional<String> login() {
            return Optional.of(NeutralSession.this.login.login());
        }

        @Override
        public SessionSettings settings() {
            return NeutralSession.this.settings();
        }

        @Override
        public List<List<String>> rows(final String sql) throws ProviderException {
            final StatementResult result = NeutralSession.this.session.execute(sql);
            final List<List<String>> rows = new ArrayList<>();
            if (result instanceof StatementResult.Rows(final ResultRows fetched)) {
                try (fetched) {
                    for (List<List<Object>> chunk = fetched.fetch(1_000); !chunk.isEmpty();
                            chunk = fetched.fetch(1_000)) {
                        chunk.forEach(row -> rows.add(row.stream()
                                .map(value -> value == null ? null : String.valueOf(value)).toList()));
                    }
                }
            }
            return rows;
        }
    }

    private <T> T ran(final String sql, final Run<T> run) throws ProviderException {
        try {
            final T result = run.run();
            changedSettings(sql);
            return result;
        } catch (final ProviderException failure) {
            if (!this.autocommitOn) {
                this.failed = true;
            }
            throw failure;
        }
    }

    /**
     * Notes what a statement that ran changed of the session: a setting may change the search path, and a change of
     * the role or the authorization means that the login's grants no longer decide its asynchronous writes.
     */
    private void changedSettings(final String sql) {
        if (!CHANGES_SETTINGS.matcher(sql).find()) {
            return;
        }
        this.schema = null;
        this.settingsChanged = true;
        if (RESETS_AUTHORIZATION.matcher(sql).find() || DISCARDS_ALL.matcher(sql).find()) {
            this.authorizationSet = false;
            this.roleSet = false;
        }
        if (RESETS_ROLE.matcher(sql).find()) {
            this.roleSet = false;
        }
        this.authorizationSet |= SETS_AUTHORIZATION.matcher(sql).find();
        this.roleSet |= SETS_ROLE.matcher(sql).find();
        this.roleSetLocally |= SETS_ROLE_LOCALLY.matcher(sql).find();
    }

    /** @return the role the session's statements run as: the login, or uncertain after a change of it */
    private SessionRole role() {
        return this.authorizationSet || this.roleSet || this.roleSetLocally ? this.login.uncertain() : this.login;
    }

    private void warn(final String warning) {
        if (warning != null && !warning.isEmpty()) {
            this.warnings.add(warning);
        }
    }

    private void ended() {
        this.failed = false;
        this.roleSetLocally = false;
        this.lease.inTransaction(false);
    }

    private ClientStatement.Transaction status() {
        if (this.autocommitOn) {
            return ClientStatement.Transaction.NONE;
        }
        return this.failed ? ClientStatement.Transaction.FAILED : ClientStatement.Transaction.OPEN;
    }

    private SessionSearchPath searchPath() throws ProviderException {
        if (this.schema == null) {
            try {
                this.schema = java.util.Objects.requireNonNullElse(this.session.currentSchema(), "");
            } catch (final ProviderException _) {
                this.schema = "";
            }
        }
        return SessionSearchPath.of(this.schema);
    }

    /** @return the rows a command tag such as {@code INSERT 0 1} or {@code UPDATE 3} names, 0 for none */
    static long changedRows(final String commandTag) {
        if (commandTag == null) {
            return 0;
        }
        final String[] words = commandTag.trim().split(" ");
        try {
            return words.length > 1 ? Long.parseLong(words[words.length - 1]) : 0;
        } catch (final NumberFormatException _) {
            return 0;
        }
    }

    private static long count(final NeutralResult result) {
        return result instanceof NeutralResult.RowCount(final long count) ? count : 0;
    }

    private static List<String> text(final List<Object> parameters) {
        return parameters.stream().map(parameter -> parameter == null ? null : parameter.toString()).toList();
    }
}
