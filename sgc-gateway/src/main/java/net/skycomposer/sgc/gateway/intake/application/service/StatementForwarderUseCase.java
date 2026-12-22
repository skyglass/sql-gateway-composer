package net.skycomposer.sgc.gateway.intake.application.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
    private static final String REGISTRAR = "gateway";
    private static final String ROLLBACK = "ROLLBACK";

    private final StatementGrammar grammar;
    private final SchemaConfigurations configurations;
    private final RouteCounter counter;
    private final StatementRouterDomainService router;
    private final IntakeChecks checks;
    private final ClientGrants grants;
    private final AsynchronousWrites writes;
    private final Duration readYourWritesTimeout;
    private final ExclusiveWritePins pins;

    @SuppressWarnings("java:S107") // one setting each, as Spring injects them
    StatementForwarderUseCase(final StatementGrammar grammar, final SchemaConfigurations configurations,
            final RouteCounter counter, final IntakeChecks checks, final ClientGrants grants,
            final AsynchronousWrites writes, final GatewayWriters gatewayWriters, final PinRefusals pinRefusals,
            @Value("${sgc.gateway.default-reference}") final String defaultReference,
            @Value("${sgc.gateway.buffer.read-your-writes-timeout:5s}") final Duration readYourWritesTimeout) {
        this.readYourWritesTimeout = readYourWritesTimeout;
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
            if (this.writes.awaitApplied(awaited.log().reference(), awaited.log().schema(), awaited.position(), left)) {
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
        ClientTransaction next = current;
        if (open && writes(analysis, decision)) {
            final ClientTransaction.Step chosen = current.choose(mode);
            final Optional<Refusal> refusal = chosen.refusal();
            if (refusal.isPresent()) {
                return refused(refusal.get(), chosen.transaction(), open);
            }
            next = chosen.transaction();
        }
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

    /** @return the refusal of a write into an exclusive replicable virtual schema that is not kept the same */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    private Optional<Refusal> unpinned(final String sql, final StatementAnalysis analysis, final RouteDecision decision,
            final Map<String, SchemaConfiguration> configured, final ClientSession session, final SessionRole role,
            final SessionSettings settings) {
        if (analysis.kind() != StatementKind.WRITE || decision.route() != Route.REPLICATE) {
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
                    parameters, marker, session, role, searchPath, current, open);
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
        return taken(reference, schemas.first(), new ClientTransaction.HeldWrite(sql, parameters), marker, role,
                searchPath, current, open);
    }

    /**
     * Takes a write into an exclusive replicable virtual schema into the schema's transaction log (ADR-154, ADR-214):
     * pinned again with the statement's own parameters, its drawn values drawn once, the acceptance time left to the
     * log; in autocommit as a transaction of its own, else held until its transaction ends.
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private Decided replicated(final String sql, final StatementAnalysis analysis, final String schema,
            final String reference, final List<String> parameters, final Optional<WriteModeMarker> marker,
            final ClientSession session, final SessionRole role, final SessionSearchPath searchPath,
            final ClientTransaction current, final boolean open) {
        if (marker.flatMap(WriteModeMarker::deadline).isPresent()) {
            return refused(new Refusal(NOT_SUPPORTED, ErrorMessage.error("E-SGC-168")
                    .message("The asynchronous write into the exclusive replicable virtual schema {{schema}} carries a "
                            + "deadline, which every database would decide at its own apply.", schema)
                    .mitigation("Send the write without a deadline.").toString()), current, open);
        }
        final PinDecision pin = this.pins.decide(sql, analysis, schema, session, role.login(), SessionSettings.none());
        if (pin instanceof final PinDecision.Refused refused) {
            return refused(refused.refusal(), current, open);
        }
        final PinnedWrite pinned = ((PinDecision.Pinned) pin).write();
        return taken(reference, schema, new ClientTransaction.HeldWrite(pinned.rewritten(),
                pinned.parameters(parameters, java.util.concurrent.ThreadLocalRandom.current()), pinned.decided()),
                marker, role, searchPath, current, open);
    }

    /** Takes an asynchronous write into its schema's write log in autocommit, or holds it until its transaction ends. */
    private Decided taken(final String reference, final String schema, final ClientTransaction.HeldWrite write,
            final Optional<WriteModeMarker> marker, final SessionRole role, final SessionSearchPath searchPath,
            final ClientTransaction current, final boolean open) {
        if (!open) {
            final AsynchronousWrites.Appended appended = this.writes.append(
                    new AsynchronousWrites.AsynchronousTransaction(reference, schema,
                            List.of(new AsynchronousWrites.Write(write.sql(), write.parameters(), write.decided())),
                            current.keyOf(marker), searchPath, role.login(),
                            marker.flatMap(WriteModeMarker::producer).map(StatementForwarderUseCase::producer),
                            marker.flatMap(WriteModeMarker::deadline)));
            return Decided.appended(appended, appended.answer(), current,
                    new OwnAsynchronousWrites.Awaited.Log(reference, schema));
        }
        final ClientTransaction.Step chosen = current.choose(WriteMode.ASYNCHRONOUS);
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
        final AsynchronousWrites.Appended appended = this.writes.append(new AsynchronousWrites.AsynchronousTransaction(
                held.reference(), held.schema(), held.writes().stream()
                        .map(write -> new AsynchronousWrites.Write(write.sql(), write.parameters(), write.decided()))
                        .toList(),
                held.idempotencyKey(), held.searchPath(), role.login(),
                held.producer().map(StatementForwarderUseCase::producer), held.deadline()));
        if (appended.answer() instanceof final GatewayAnswer.Accepted accepted) {
            return Decided.appended(appended, new GatewayAnswer.EndsTransaction("COMMIT",
                    new GatewayAnswer.Accepted("COMMIT", accepted.warning())), ended,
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
}
