package net.skycomposer.sgc.gateway.intake.application.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.ClientGrants;
import net.skycomposer.sgc.gateway.IntakeChecks;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayWriters;
import net.skycomposer.sgc.gateway.intake.application.port.PinRefusals;
import net.skycomposer.sgc.gateway.intake.application.port.RouteCounter;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.ClientTransaction;
import net.skycomposer.sgc.gateway.intake.domain.OwnAsynchronousWrites;
import net.skycomposer.sgc.gateway.intake.domain.PinDecision;
import net.skycomposer.sgc.gateway.intake.domain.PinnedWrite;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.Route;
import net.skycomposer.sgc.gateway.intake.domain.RouteDecision;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.gateway.intake.domain.StatementRouterDomainService;
import net.skycomposer.sgc.gateway.intake.domain.WriteMode;
import net.skycomposer.sgc.gateway.intake.domain.WriteModeMarker;

/**
 * Admits a client session's statement before the plugin passes it through unchanged
 * ({@code uc~statement-intake.statement-forwarder~1}): the statement router decides its route by the session's schema
 * and reference (ADR-177), and a route the gateway does not serve yet is refused. A write of a buffered schema passes the
 * intake checks first (ADR-208) and is deferred until it runs, when the gateway takes it into the write log (ADR-149);
 * a statement nested too deeply is refused before it is parsed (ADR-207).
 */
@ApplicationService
@Service
public class StatementForwarderUseCase {
    private static final String NOT_SUPPORTED = "0A000";
    /** PostgreSQL's SQLSTATE when the completion of a statement is not known. */
    private static final String COMPLETION_UNKNOWN = "40003";
    private static final Set<String> STRUCTURE_VERBS = Set.of("CREATE", "ALTER", "DROP");
    private static final Set<String> STRUCTURE_MODIFIERS = Set.of("OR", "REPLACE", "UNIQUE", "TEMP", "TEMPORARY",
            "UNLOGGED", "GLOBAL", "LOCAL", "CONCURRENTLY");
    private static final Set<String> TWO_WORD_OBJECTS = Set.of("MATERIALIZED", "FOREIGN", "EVENT", "TEXT");
    private static final String REGISTRAR = "gateway";
    private static final String ROLLBACK = "ROLLBACK";
    /** The command tag of a transaction's end that took its writes. */
    private static final String COMMIT_TAG = "COMMIT";

    private final StatementGrammar grammar;
    private final SchemaConfigurations configurations;
    private final RouteCounter counter;
    private final StatementRouterDomainService router;
    private final IntakeChecks checks;
    private final ClientGrants grants;
    private final AsynchronousWrites writes;
    private final Duration readYourWritesTimeout;
    private static final Duration LONGEST_SYNCHRONOUS_TIMEOUT = Duration.ofMinutes(10);
    /** How long after its acceptance a synchronous write into an exclusive schema may still be applied (A5). */
    private final Duration synchronousTimeout;
    /** One apply attempt, which a waiting client is given beyond the deadline of its write (A4). */
    private final Duration applyAttempt;
    private final ExclusiveWritePins pins;

    @SuppressWarnings("java:S107") // one setting each, as Spring injects them
    StatementForwarderUseCase(final StatementGrammar grammar, final SchemaConfigurations configurations,
            final RouteCounter counter, final IntakeChecks checks, final ClientGrants grants,
            final AsynchronousWrites writes, final GatewayWriters gatewayWriters, final PinRefusals pinRefusals,
            @Value("${sgc.gateway.default-reference}") final String defaultReference,
            @Value("${sgc.gateway.buffer.read-your-writes-timeout:5s}") final Duration readYourWritesTimeout,
            @Value("${sgc.gateway.journal.synchronous-timeout:30s}") final Duration synchronousTimeout,
            @Value("${sgc.gateway.buffer.apply.period:1s}") final Duration applyAttempt) {
        this.readYourWritesTimeout = readYourWritesTimeout;
        if (synchronousTimeout.isNegative() || synchronousTimeout.isZero()
                || synchronousTimeout.compareTo(LONGEST_SYNCHRONOUS_TIMEOUT) > 0) {
            throw new IllegalArgumentException(ErrorMessage.error("E-SGC-171")
                    .message("The synchronous timeout {{timeout}} is not above 0 and at most 10 minutes.",
                            synchronousTimeout)
                    .mitigation("Set sgc.gateway.journal.synchronous-timeout between 1 ms and 10 min.").toString());
        }
        this.synchronousTimeout = synchronousTimeout;
        this.applyAttempt = applyAttempt;
        this.pins = new ExclusiveWritePins(grammar, gatewayWriters, pinRefusals);
        this.grammar = grammar;
        this.checks = checks;
        this.grants = grants;
        this.writes = writes;
        this.configurations = configurations;
        this.counter = counter;
        this.router = new StatementRouterDomainService(defaultReference);
    }

    /**
     * What the gateway decided on a client's statement, and the session's transaction afterwards.
     *
     * @param answer      the gateway's answer; empty when the statement passes through
     * @param transaction the session's transaction after the statement
     * @param written     the ID of the asynchronous transaction the statement took into the write log, if any
     * @param logged      where in its schema's log the statement's asynchronous transaction is, if it took one
     * @param use         what a statement that passes through uses, which waits for the session's own writes
     */
    public record Decided(Optional<GatewayAnswer> answer, ClientTransaction transaction, Optional<String> written,
            Optional<OwnAsynchronousWrites.Awaited> logged, Optional<Use> use) {
        /**
         * @param answer      the gateway's answer; empty when the statement passes through
         * @param transaction the session's transaction after the statement
         * @param written     the ID of the asynchronous transaction the statement took into the write log, if any
         */
        public Decided(final Optional<GatewayAnswer> answer, final ClientTransaction transaction,
                final Optional<String> written) {
            this(answer, transaction, written, Optional.empty(), Optional.empty());
        }

        static Decided passes(final ClientTransaction transaction) {
            return new Decided(Optional.empty(), transaction, Optional.empty());
        }

        static Decided passes(final ClientTransaction transaction, final Use use) {
            return new Decided(Optional.empty(), transaction, Optional.empty(), Optional.empty(), Optional.of(use));
        }

        static Decided answers(final GatewayAnswer answer, final ClientTransaction transaction) {
            return new Decided(Optional.of(answer), transaction, Optional.empty());
        }

        static Decided appended(final AsynchronousWrites.Appended appended, final GatewayAnswer answer,
                final ClientTransaction transaction, final OwnAsynchronousWrites.Awaited.Log log) {
            return new Decided(Optional.of(answer), transaction, appended.transactionId(),
                    appended.transactionId().map(id -> new OwnAsynchronousWrites.Awaited(log, appended.position())),
                    Optional.empty());
        }
    }

    /**
     * What a statement that passes through uses.
     *
     * @param reference the reference it runs on
     * @param schemas   the schemas it names
     * @param kind      its kind
     * @param open      whether it runs in a transaction block
     */
    public record Use(String reference, SortedSet<String> schemas, StatementKind kind, boolean open) {
    }

    /**
     * A statement's decision after its wait for the session's own asynchronous writes.
     *
     * @param decided the decision, a refusal when a synchronous statement waited too long
     * @param own     the session's own asynchronous writes afterwards
     * @param warning the warning a read that waited too long runs with
     */
    public record Awaiting(Decided decided, OwnAsynchronousWrites own, Optional<String> warning) {
    }

    /**
     * Lets a statement that passes through wait until the session's own asynchronous writes into the schemas it names
     * are applied, also when another instance applies them, so the session reads its writes and keeps its order
     * (ADR-180). It runs outside any transaction of the configuration database; a read that waited too long runs with
     * a warning, and any other statement is refused.
     *
     * @param decided the statement's decision
     * @param own     the session's own asynchronous writes before the statement
     * @return the decision afterwards, the session's writes afterwards, and the warning of a late read
     */
    // [impl -> dsn~synchronous-transaction-applied-alone~1]
    public Awaiting awaitOwnWrites(final Decided decided, final OwnAsynchronousWrites own) {
        OwnAsynchronousWrites next = decided.logged().map(own::committed).orElse(own);
        final Optional<Use> using = decided.answer().isPresent() ? Optional.empty() : decided.use();
        if (using.isEmpty()) {
            return new Awaiting(decided, next, Optional.empty());
        }
        final Use use = using.get();
        final long deadline = System.nanoTime() + this.readYourWritesTimeout.toNanos();
        final List<OwnAsynchronousWrites.Awaited> late = new ArrayList<>();
        for (final OwnAsynchronousWrites.Awaited awaited : next.awaitedBy(use.reference(), use.schemas())) {
            final Duration left = Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
            if (appliedOnReference(awaited, left)) {
                next = next.applied(awaited);
            } else {
                late.add(awaited);
            }
        }
        if (late.isEmpty()) {
            return new Awaiting(decided, next, Optional.empty());
        }
        final OwnAsynchronousWrites.LateAnswer answer = OwnAsynchronousWrites.late(use.kind(), late);
        final OwnAsynchronousWrites after = next;
        return answer.refusal()
                .map(refusal -> new Awaiting(refused(refusal, decided.transaction(), use.open()), after,
                        Optional.empty()))
                .orElseGet(() -> new Awaiting(decided, after, answer.warning()));
    }

    /**
     * @return whether the reference applied a session's own write: for an exclusive schema, once its reference recorded
     *         the write's outcome, since a read runs on the reference while the other databases follow later
     */
    private boolean appliedOnReference(final OwnAsynchronousWrites.Awaited awaited, final Duration left) {
        final OwnAsynchronousWrites.Awaited.Log log = awaited.log();
        final boolean exclusive = Optional.ofNullable(this.configurations.find(Set.of(log.schema())).get(log.schema()))
                .filter(configuration -> configuration.mode() == SchemaMode.EXCLUSIVE_REPLICABLE).isPresent();
        return exclusive ? this.writes.awaitOutcome(log.reference(), log.schema(), awaited.position(), left).isPresent()
                : this.writes.awaitApplied(log.reference(), log.schema(), awaited.position(), left);
    }

    /**
     * Decides a client's statement as it arrives: it passes through, it is refused, or the gateway answers it when it
     * runs ({@link GatewayAnswer.Deferred}): an asynchronous write, and the end of a transaction that holds some.
     *
     * @param statement   the statement as the client sent it, with the session's transaction status
     * @param session     the session that sends it
     * @param role        the role the session runs as, which an asynchronous write needs the grants of
     * @param searchPath  the session's search path, where an unqualified name is found
     * @param transaction the session's transaction before the statement
     * @return the gateway's answer, with its SQLSTATE, error code, and mitigation when it is refused, and the session's
     *         transaction afterwards
     */
    @Transactional
    public Decided admit(final ClientStatement statement, final ClientSession session, final SessionRole role,
            final SessionSearchPath searchPath, final ClientTransaction transaction) {
        return admitted(statement, session, role, searchPath, transaction, SessionSettings.none());
    }

    /**
     * Admits a statement as {@link #admit(ClientStatement, ClientSession, SessionRole, SessionSearchPath,
     * ClientTransaction)} does, with the session's settings, which a write into an exclusive replicable virtual schema
     * keeps (ADR-214).
     *
     * @param statement   the statement
     * @param session     the session that sends it
     * @param role        the role the session's statements run as
     * @param searchPath  the session's search path
     * @param transaction the session's transaction
     * @param settings    the session's settings
     * @return the decision
     */
    @Transactional
    public Decided admit(final ClientStatement statement, final ClientSession session, final SessionRole role,
            final SessionSearchPath searchPath, final ClientTransaction transaction, final SessionSettings settings) {
        return admitted(statement, session, role, searchPath, transaction, settings);
    }

    // [impl -> dsn~statement-nesting-limit-before-parsing~1]
    // [impl -> dsn~write-mode-chosen-per-transaction~1]
    private Decided admitted(final ClientStatement statement, final ClientSession session, final SessionRole role,
            final SessionSearchPath searchPath, final ClientTransaction transaction, final SessionSettings settings) {
        final boolean open = statement.transaction() != ClientStatement.Transaction.NONE;
        final boolean failedThere = statement.transaction() == ClientStatement.Transaction.FAILED;
        final ClientTransaction current = transaction.observed(open, failedThere);
        final String sql = statement.sql();
        final Optional<Decided> controlled = controlled(ClientTransaction.control(sql), current, open);
        if (controlled.isPresent()) {
            return controlled.get();
        }
        if (open && current.failed() && !failedThere) {
            return refused(ClientTransaction.ignoredUntilTheEnd(), current, open);
        }
        final Optional<ClientTransaction.Setting> setting = ClientTransaction.setting(sql);
        if (setting.isPresent()) {
            final ClientTransaction.Step step = current.set(setting.get(), open);
            return step.refusal().map(refusal -> refused(refusal, step.transaction(), open))
                    .orElseGet(() -> Decided.passes(step.transaction()));
        }
        final WriteModeMarker.Reading marker = WriteModeMarker.read(sql);
        final Optional<String> unreadable = marker.refusal();
        if (unreadable.isPresent()) {
            return refused(new Refusal(WriteModeMarker.UNREADABLE, unreadable.get()), current, open);
        }
        final WriteMode mode = current.modeOf(marker.marker());
        final StatementAnalysis analysis;
        try {
            analysis = this.grammar.analyze(sql);
        } catch (final StatementTooComplexException tooComplex) {
            final GatewayAnswer.Refused refused = this.checks.tooComplex(tooComplex);
            return refused(new Refusal(refused.sqlState(), refused.message()), current, open);
        }
        final SortedSet<String> schemas = this.router.schemasNamed(analysis, session.schema());
        final Map<String, SchemaConfiguration> configured = this.configurations.find(schemas);
        final RouteDecision decision = this.router.route(analysis, session, configured, mode);
        this.counter.count(decision.route(), schemas);
        final Optional<Refusal> unpinned = unpinned(sql, analysis, decision, configured, session, role,
                settings);
        if (unpinned.isPresent()) {
            return refused(unpinned.get(), current, open);
        }
        if (analysis.kind() == StatementKind.DDL) {
            this.checks.structuresChanged(session.reference(), schemas);
        }
        final ClientTransaction.Step moded = writeMode(current, open, analysis, decision, mode);
        final Optional<Refusal> notModed = moded.refusal();
        if (notModed.isPresent()) {
            return refused(notModed.get(), moded.transaction(), open);
        }
        final ClientTransaction next = moded.transaction();
        if (decision.route() == Route.BUFFER) {
            final String reference = decision.reference().orElse(session.reference());
            final ClientTransaction afterwards = next;
            return register(reference, schemas, configured)
                    .or(() -> this.checks.refusal(reference, analysis, searchPath))
                    .or(() -> this.grants.refusal(reference, schemas.first(), role, sql, analysis))
                    .map(refused -> refused(new Refusal(refused.sqlState(), refused.message()), afterwards, open))
                    .orElseGet(() -> Decided.answers(new GatewayAnswer.Deferred(), afterwards));
        }
        if (decision.route() == Route.REPLICATE && !decision.isRefused()) {
            // pinned and authorized above; buffer(...) takes it into the schema's transaction log
            return Decided.answers(new GatewayAnswer.Deferred(), next);
        }
        final ClientTransaction afterwards = next;
        final Use use = new Use(decision.reference().orElse(session.reference()), schemas, analysis.kind(), open);
        return decision.refusal().map(refusal -> refused(new Refusal(NOT_SUPPORTED, refusal), afterwards, open))
                .orElseGet(() -> Decided.passes(afterwards, use));
    }

    /**
     * @return the transaction once a write in a transaction block chose its write mode, a synchronous write that passes
     *         through writing the database directly; or the refusal of the step that could not be taken
     */
    private static ClientTransaction.Step writeMode(final ClientTransaction current, final boolean open,
            final StatementAnalysis analysis, final RouteDecision decision, final WriteMode mode) {
        if (!open || !writes(analysis, decision)) {
            return new ClientTransaction.Step(current, Optional.empty());
        }
        final ClientTransaction.Step chosen = current.choose(mode);
        if (chosen.refusal().isPresent() || mode != WriteMode.SYNCHRONOUS || decision.route() != Route.PASS_THROUGH) {
            return chosen;
        }
        return chosen.transaction().writesDirectly();
    }

    /** @return the refusal of a write into an exclusive replicable virtual schema that is not kept the same */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    private Optional<Refusal> unpinned(final String sql, final StatementAnalysis analysis, final RouteDecision decision,
            final Map<String, SchemaConfiguration> configured, final ClientSession session, final SessionRole role,
            final SessionSettings settings) {
        if (decision.route() != Route.REPLICATE || decision.isRefused()) {
            return Optional.empty();
        }
        if (analysis.kind() == StatementKind.DDL) {
            return ExclusiveWritePins.exclusiveSchema(configured)
                    .flatMap(schema -> this.pins.structureChange(schema, session, role.login()));
        }
        if (analysis.kind() != StatementKind.WRITE) {
            return Optional.empty();
        }
        return ExclusiveWritePins.exclusiveSchema(configured)
                .map(schema -> this.pins.decide(sql, analysis, schema, session, role.login(), settings))
                .filter(PinDecision.Refused.class::isInstance).map(refused -> ((PinDecision.Refused) refused).refusal());
    }

    /** @return the decision on a statement that ends or changes the transaction block; empty for any other */
    private Optional<Decided> controlled(final ClientTransaction.Control control, final ClientTransaction current,
            final boolean open) {
        return switch (control) {
            case COMMIT -> Optional.of(current.held().isPresent() || open && current.failed()
                    ? Decided.answers(new GatewayAnswer.Deferred(), current)
                    : Decided.passes(current.ended()));
            case ROLLBACK -> Optional.of(Decided.passes(current.ended()));
            case SAVEPOINT -> Optional.of(open && current.chosen().filter(WriteMode.ASYNCHRONOUS::equals).isPresent()
                    ? refused(ClientTransaction.noSavepointsWhenAsynchronous(), current, open)
                    : Decided.passes(current));
            default -> Optional.empty();
        };
    }

    /**
     * Answers a statement the gateway deferred, as it runs: an asynchronous write goes into its schema's write log as a
     * transaction of its own in autocommit, or is held until its transaction ends; the end of a transaction that holds
     * asynchronous writes takes them into the write log as one transaction (ADR-149). It holds no transaction of the
     * configuration database while the write log answers.
     *
     * @param statement   the statement, bound, which {@link #admit} deferred, with the session's transaction status
     * @param session     the session that runs it
     * @param role        the role the session runs as now
     * @param searchPath  the session's search path, where the apply finds an unqualified name
     * @param transaction the session's transaction before the statement
     * @return the gateway's answer and the session's transaction afterwards
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    // [impl -> dsn~write-mode-chosen-per-transaction~1]
    public Decided buffer(final ClientStatement statement, final ClientSession session, final SessionRole role,
            final SessionSearchPath searchPath, final ClientTransaction transaction) {
        final boolean open = statement.transaction() != ClientStatement.Transaction.NONE;
        final boolean failedThere = statement.transaction() == ClientStatement.Transaction.FAILED;
        final ClientTransaction current = transaction.observed(open, failedThere);
        final String sql = statement.sql();
        if (ClientTransaction.control(sql) == ClientTransaction.Control.COMMIT) {
            return commit(current, role);
        }
        if (open && current.failed()) {
            return refused(ClientTransaction.ignoredUntilTheEnd(), current, open);
        }
        final Optional<WriteModeMarker> marker = WriteModeMarker.read(sql).marker();
        final StatementAnalysis analysis;
        try {
            analysis = this.grammar.analyze(sql);
        } catch (final StatementTooComplexException tooComplex) {
            final GatewayAnswer.Refused refused = this.checks.tooComplex(tooComplex);
            return refused(new Refusal(refused.sqlState(), refused.message()), current, open);
        }
        final SortedSet<String> schemas = this.router.schemasNamed(analysis, session.schema());
        final RouteDecision decision = this.router.route(analysis, session, this.configurations.find(schemas),
                current.modeOf(marker));
        final List<String> parameters = statement.parameters().orElse(List.of());
        if (decision.route() == Route.REPLICATE && !decision.isRefused()) {
            return replicated(sql, analysis, schemas.first(), decision.reference().orElse(session.reference()),
                    parameters, marker, new Turn(session, role, searchPath, current, open));
        }
        if (decision.route() != Route.BUFFER) {
            return refused(new Refusal(NOT_SUPPORTED, ErrorMessage.error("E-SGC-108")
                    .message("The route of the prepared asynchronous write changed since it was prepared.")
                    .mitigation("Prepare the statement again.").toString()), current, open);
        }
        final String reference = decision.reference().orElse(session.reference());
        if (!parameters.isEmpty()) {
            final Optional<Decided> refused = this.checks.refusal(reference, analysis.bound(parameters), searchPath)
                    .map(refusal -> refused(new Refusal(refusal.sqlState(), refusal.message()), current, open));
            if (refused.isPresent()) {
                return refused.get();
            }
        }
        final Optional<GatewayAnswer.Refused> denied = this.grants.refusal(reference, schemas.first(), role, sql,
                analysis);
        if (denied.isPresent()) {
            return refused(new Refusal(denied.get().sqlState(), denied.get().message()), current, open);
        }
        return taken(reference, schemas.first(), new ClientTransaction.HeldWrite(sql, parameters), marker,
                new Turn(session, role, searchPath, current, open), WriteMode.ASYNCHRONOUS);
    }

    /**
     * Takes a write into an exclusive replicable virtual schema into the schema's transaction log (ADR-154, ADR-214):
     * pinned again with the statement's own parameters, its drawn values drawn once, the acceptance time left to the
     * log; in autocommit as a transaction of its own, else held until its transaction ends.
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private Decided replicated(final String sql, final StatementAnalysis analysis, final String schema,
            final String reference, final List<String> parameters, final Optional<WriteModeMarker> marker,
            final Turn turn) {
        final ClientSession session = turn.session();
        final SessionRole role = turn.role();
        final SessionSearchPath searchPath = turn.searchPath();
        final ClientTransaction current = turn.current();
        final boolean open = turn.open();
        final boolean structure = analysis.kind() == StatementKind.DDL;
        final ClientTransaction.HeldWrite write;
        if (structure) {
            final Optional<Refusal> refusal = this.pins.structureChange(schema, session, role.login());
            if (refusal.isPresent()) {
                return refused(refusal.get(), current, open);
            }
            write = new ClientTransaction.HeldWrite(sql, parameters);
        } else {
            final PinDecision pin = this.pins.decide(sql, analysis, schema, session, role.login(),
                    SessionSettings.none());
            if (pin instanceof final PinDecision.Refused refused) {
                return refused(refused.refusal(), current, open);
            }
            final PinnedWrite pinned = ((PinDecision.Pinned) pin).write();
            write = new ClientTransaction.HeldWrite(pinned.rewritten(),
                    pinned.parameters(parameters, java.util.concurrent.ThreadLocalRandom.current()), pinned.decided());
        }
        final WriteMode mode = current.modeOf(marker);
        if (open) {
            return taken(reference, schema, write, marker, turn, mode);
        }
        if (mode == WriteMode.ASYNCHRONOUS) {
            return taken(reference, schema, write, marker, turn.closed(), mode);
        }
        final Duration deadline = marker.flatMap(WriteModeMarker::deadline).orElse(this.synchronousTimeout);
        final AsynchronousWrites.Appended appended = this.writes.append(new AsynchronousWrites.AsynchronousTransaction(
                reference, schema, List.of(new AsynchronousWrites.Write(write.sql(), write.parameters(),
                        write.decided())), current.keyOf(marker), searchPath, role.login(),
                marker.flatMap(WriteModeMarker::producer).map(StatementForwarderUseCase::producer),
                Optional.of(deadline), true, logIdentity(schema)));
        return Decided.answers(answered(appended, reference, schema, deadline,
                structure ? structureTag(write.sql()) : null, write.sql()), current);
    }

    /**
     * Answers a synchronous transaction of an exclusive schema from the outcome the reference recorded, which every
     * instance reads, never from a clock of its own (A4, H3): its command tag with the rows it changed, or the SQLSTATE
     * that discarded it, naming no value; without an outcome by its deadline and one apply attempt, a retryable
     * "outcome not known yet" that names the transaction.
     *
     * @param appended  the transaction as the log took it, or the log's refusal
     * @param reference its schema's reference
     * @param schema   its schema
     * @param deadline how long after its acceptance it may still be applied
     * @param tag      the command tag of a success; {@code null} for the tag of the write with its changed rows
     * @param sql      the write, for its command tag
     * @return the client's answer
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private GatewayAnswer answered(final AsynchronousWrites.Appended appended, final String reference,
            final String schema, final Duration deadline, final String tag, final String sql) {
        if (!(appended.answer() instanceof GatewayAnswer.Accepted) || appended.transactionId().isEmpty()) {
            return appended.answer();
        }
        final String transactionId = appended.transactionId().get();
        final Optional<AsynchronousWrites.Outcome> outcome = this.writes.awaitOutcome(reference, schema,
                appended.position(), deadline.plus(this.applyAttempt));
        if (outcome.isEmpty()) {
            return new GatewayAnswer.Refused(COMPLETION_UNKNOWN, ErrorMessage.error("E-SGC-169")
                    .message("The outcome of transaction {{transaction}} in the transaction log of schema {{schema}} "
                            + "is not known yet; it may still be applied.", transactionId, schema)
                    .mitigation("Ask for the transaction's outcome by its ID before sending it again, or send it again "
                            + "with an idempotency key.").toString());
        }
        final Optional<String> discarded = outcome.get().sqlState();
        if (discarded.isPresent()) {
            return new GatewayAnswer.Refused(discarded.get(), ErrorMessage.error("E-SGC-170")
                    .message("The reference database discarded transaction {{transaction}} of schema {{schema}} with "
                            + "SQLSTATE {{sqlState}}; no database keeps its rows.", transactionId, schema,
                            discarded.get())
                    .mitigation("Correct the write and send it again; the reference database's log names the cause.")
                    .toString());
        }
        return new GatewayAnswer.Completed(tag != null ? tag : completedTag(sql,
                outcome.get().rowCounts().stream().mapToLong(Long::longValue).sum()), "");
    }

    /**
     * @param sql a structure change
     * @return the command tag PostgreSQL answers it with, such as {@code CREATE TABLE} or {@code DROP INDEX}
     */
    static String structureTag(final String sql) {
        final List<String> words = new ArrayList<>(List.of(withoutComments(sql).strip().toUpperCase(Locale.ROOT)
                .split("[\\s(;]+")));
        if (words.isEmpty() || words.getFirst().isEmpty()) {
            return "";
        }
        final String verb = words.removeFirst();
        if (!STRUCTURE_VERBS.contains(verb)) {
            return verb;
        }
        words.removeIf(STRUCTURE_MODIFIERS::contains);
        if (words.isEmpty()) {
            return verb;
        }
        final String object = words.getFirst();
        return words.size() > 1 && TWO_WORD_OBJECTS.contains(object) ? verb + " " + object + " " + words.get(1)
                : verb + " " + object;
    }

    private static String withoutComments(final String sql) {
        return sql.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", " ");
    }

    /** @return the command tag PostgreSQL answers a write with, with the rows it changed */
    static String completedTag(final String sql, final long rows) {
        final String tag = AsynchronousWrites.commandTag(sql);
        return tag.substring(0, tag.lastIndexOf(' ') + 1) + rows;
    }

    /**
     * The session a statement runs in, as the statement found it: its login, role, search path, and transaction, and
     * whether a transaction block is open.
     */
    private record Turn(ClientSession session, SessionRole role, SessionSearchPath searchPath,
            ClientTransaction current, boolean open) {
        /** @return the same session in autocommit */
        Turn closed() {
            return new Turn(this.session, this.role, this.searchPath, this.current, false);
        }
    }

    /** Takes an asynchronous write into its schema's write log in autocommit, or holds it until its transaction ends. */
    private Decided taken(final String reference, final String schema, final ClientTransaction.HeldWrite write,
            final Optional<WriteModeMarker> marker, final Turn turn, final WriteMode mode) {
        final SessionRole role = turn.role();
        final SessionSearchPath searchPath = turn.searchPath();
        final ClientTransaction current = turn.current();
        final boolean open = turn.open();
        if (!open) {
            final AsynchronousWrites.Appended appended = this.writes.append(
                    new AsynchronousWrites.AsynchronousTransaction(reference, schema,
                            List.of(new AsynchronousWrites.Write(write.sql(), write.parameters(), write.decided())),
                            current.keyOf(marker), searchPath, role.login(),
                            marker.flatMap(WriteModeMarker::producer).map(StatementForwarderUseCase::producer),
                            marker.flatMap(WriteModeMarker::deadline), false, logIdentity(schema)));
            return Decided.appended(appended, appended.answer(), current,
                    new OwnAsynchronousWrites.Awaited.Log(reference, schema));
        }
        final ClientTransaction.Step chosen = current.choose(mode);
        final Optional<Refusal> notChosen = chosen.refusal();
        if (notChosen.isPresent()) {
            return refused(notChosen.get(), chosen.transaction(), open);
        }
        final ClientTransaction.Step held = chosen.transaction().hold(reference, schema, searchPath,
                current.keyOf(marker), marker, write);
        final Optional<Refusal> notHeld = held.refusal();
        if (notHeld.isPresent()) {
            return refused(notHeld.get(), held.transaction(), open);
        }
        return Decided.answers(new GatewayAnswer.Accepted(AsynchronousWrites.commandTag(write.sql()), ""),
                held.transaction());
    }

    /**
     * Ends a transaction that holds asynchronous writes or failed: its writes go into the write log as one transaction,
     * and the database's transaction commits; a failed one, or one the write log refuses, is rolled back.
     */
    private Decided commit(final ClientTransaction transaction, final SessionRole role) {
        final ClientTransaction ended = transaction.ended();
        final Optional<ClientTransaction.HeldWrites> holding = transaction.held();
        if (transaction.failed() || holding.isEmpty()) {
            return Decided.answers(new GatewayAnswer.EndsTransaction(ROLLBACK, new GatewayAnswer.Completed(ROLLBACK)),
                    ended);
        }
        final ClientTransaction.HeldWrites held = holding.get();
        final boolean synchronous = transaction.chosen().orElse(WriteMode.ASYNCHRONOUS) == WriteMode.SYNCHRONOUS;
        final Optional<Duration> deadline = synchronous
                ? Optional.of(held.deadline().orElse(this.synchronousTimeout)) : held.deadline();
        final AsynchronousWrites.Appended appended = this.writes.append(new AsynchronousWrites.AsynchronousTransaction(
                held.reference(), held.schema(), held.writes().stream()
                        .map(write -> new AsynchronousWrites.Write(write.sql(), write.parameters(), write.decided()))
                        .toList(),
                held.idempotencyKey(), held.searchPath(), role.login(),
                held.producer().map(StatementForwarderUseCase::producer), deadline, synchronous,
                logIdentity(held.schema())));
        if (synchronous) {
            final GatewayAnswer answer = answered(appended, held.reference(), held.schema(), deadline.orElseThrow(),
                    COMMIT_TAG, "");
            return Decided.answers(new GatewayAnswer.EndsTransaction(answer instanceof GatewayAnswer.Completed
                    ? COMMIT_TAG : ROLLBACK, answer), ended);
        }
        if (appended.answer() instanceof final GatewayAnswer.Accepted accepted) {
            return Decided.appended(appended, new GatewayAnswer.EndsTransaction(COMMIT_TAG,
                    new GatewayAnswer.Accepted(COMMIT_TAG, accepted.warning())), ended,
                    new OwnAsynchronousWrites.Awaited.Log(held.reference(), held.schema()));
        }
        return Decided.answers(new GatewayAnswer.EndsTransaction(ROLLBACK, appended.answer()), ended);
    }

    private static AsynchronousWrites.Producer producer(final WriteModeMarker.Producer producer) {
        return new AsynchronousWrites.Producer(producer.name(), producer.epoch(), producer.sequence());
    }

    private static boolean writes(final StatementAnalysis analysis, final RouteDecision decision) {
        return decision.route() == Route.BUFFER || analysis.kind() == StatementKind.WRITE
                || analysis.kind() == StatementKind.DDL;
    }

    private static Decided refused(final Refusal refusal, final ClientTransaction transaction, final boolean open) {
        return Decided.answers(new GatewayAnswer.Refused(refusal.sqlState(), refusal.message()),
                open ? transaction.fail() : transaction);
    }

    /**
     * Registers each schema of an asynchronous write that the gateway has not buffered before, once it may take
     * asynchronous writes; a registration that another instance made first counts as made (ADR-149).
     */
    private Optional<GatewayAnswer.Refused> register(final String reference, final Set<String> schemas,
            final Map<String, SchemaConfiguration> configured) {
        for (final String schema : schemas) {
            if (!configured.containsKey(schema)) {
                final Optional<GatewayAnswer.Refused> refused = this.checks.registrationRefusal(reference, schema);
                if (refused.isPresent()) {
                    return refused;
                }
                this.configurations.declare(new SchemaConfiguration(schema, SchemaMode.BUFFERED, reference), REGISTRAR);
            }
        }
        return Optional.empty();
    }

    /**
     * @param schema a schema the client writes
     * @return the log identity of its declaration as an exclusive replicable virtual schema, which its log refuses once
     *         a DROP ended it; empty for every other schema
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private Optional<String> logIdentity(final String schema) {
        return Optional.ofNullable(this.configurations.find(Set.of(schema)).get(schema))
                .flatMap(SchemaConfiguration::logIdentity);
    }
}
