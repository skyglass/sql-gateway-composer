package net.skycomposer.sgc.gateway.logapply.application.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.gateway.BufferedRegistrations;
import net.skycomposer.sgc.gateway.DeadLetterNotices;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.Logged;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.SchemaLog;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;
import net.skycomposer.sgc.gateway.logapply.application.port.DeadLetterAnnouncements;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedApplyBatch;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedDeadLetter;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedRegistrationEnd;
import net.skycomposer.sgc.gateway.logapply.domain.UnappliedEntryAgeDomainService;
import net.skycomposer.sgc.gateway.logapply.domain.UnchangedWrite;
import net.skycomposer.sgc.gateway.logapply.domain.WriteDeadline;

/**
 * Applies the buffered schemas' write logs on the leader (ADR-149, ADR-210): for each schema behind its log, batch
 * after batch from its applied position, each in one database commit with the leader's term as the fence. A conflict
 * ends the schema's run, which the next run continues at the conflicting transaction; a fence ends the whole run; a
 * reference that cannot be reached is skipped until the next run. After the logs, it ends the registration of each
 * schema the apply login can no longer use once its log is applied; the apply follows the log, never the registration.
 * The log of an exclusive replicable virtual schema is applied to each of its databases, each at its own position
 * (ADR-154).
 */
@ApplicationService
public class BufferedBatchApplierUseCase implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(BufferedBatchApplierUseCase.class.getName());
    /** The default of {@code sgc.gateway.buffer.apply.unapplied-age-limit}. */
    public static final Duration DEFAULT_UNAPPLIED_AGE_LIMIT = Duration.ofHours(1);
    /** How many batches one run applies to a schema at most, so a long log does not hold the run. */
    static final int MAX_BATCHES_PER_RUN = 100;
    /** Who ends a registration, for the audit. */
    static final String ENDED_BY = "gateway apply";

    private final LoggedAsynchronousWrites log;
    private final ReferenceLogAppliers appliers;
    private final LongSupplier term;
    private final BufferedApplyBatch.Limits limits;
    private final ApplyMetrics metrics;
    private final DeadLetterAnnouncements announcements;
    private final BufferedRegistrations registrations;
    private final ExclusiveSchemaDatabases exclusives;
    private final long registrationCheckNanos;
    private final LongSupplier nanoTime;
    private final java.time.Clock clock = java.time.Clock.systemUTC();
    private final UnappliedEntryAgeDomainService ages;
    /** The session to each database held for the leader's term; the fence of every batch still decides. */
    private final Map<String, HeldSession> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    /** The position each database's refusal of a schema was warned of, so it is warned once per position. */
    private final Map<List<String>, Long> warnedRefusals = new java.util.concurrent.ConcurrentHashMap<>();
    private long lastRegistrationCheck;
    private boolean registrationsChecked;

    /**
     * What one run did.
     *
     * @param applied           the log transactions it applied
     * @param deadLetters       the log transactions it kept as dead letters
     * @param conflicts         the batches a conflict stopped
     * @param fenced            whether a newer leader fenced it
     * @param failedReferences  the references it could not apply to
     * @param endedRegistrations the registrations it ended
     */
    public record Run(int applied, int deadLetters, int conflicts, boolean fenced, List<String> failedReferences,
            int endedRegistrations) {
        /** Copies the references. */
        public Run {
            failedReferences = List.copyOf(failedReferences);
        }

        /**
         * A run that ended no registration.
         *
         * @param applied          the log transactions it applied
         * @param deadLetters      the log transactions it kept as dead letters
         * @param conflicts        the batches a conflict stopped
         * @param fenced           whether a newer leader fenced it
         * @param failedReferences the references it could not apply to
         */
        public Run(final int applied, final int deadLetters, final int conflicts, final boolean fenced,
                final List<String> failedReferences) {
            this(applied, deadLetters, conflicts, fenced, failedReferences, 0);
        }
    }

    /**
     * What the apply reads and writes besides the batches' limits.
     *
     * @param log           the buffered schemas' write logs
     * @param appliers      the databases' apply sessions
     * @param metrics       the batch measurements
     * @param announcements where every instance learns of the dead letters
     * @param registrations the buffered schemas' registrations
     * @param exclusives    the databases of each exclusive replicable virtual schema, which all follow its log
     */
    public record Sources(LoggedAsynchronousWrites log, ReferenceLogAppliers appliers, ApplyMetrics metrics,
            DeadLetterAnnouncements announcements, BufferedRegistrations registrations,
            ExclusiveSchemaDatabases exclusives) {
        /** Validates the sources. */
        public Sources {
            Objects.requireNonNull(log, "log must not be null");
            Objects.requireNonNull(appliers, "appliers must not be null");
            Objects.requireNonNull(metrics, "metrics must not be null");
            Objects.requireNonNull(announcements, "announcements must not be null");
            Objects.requireNonNull(registrations, "registrations must not be null");
            Objects.requireNonNull(exclusives, "exclusives must not be null");
        }
    }

    /**
     * @param log      the buffered schemas' write logs
     * @param appliers the reference databases' apply sessions
     * @param term     the leader's term
     * @param limits   the batch limits
     * @param metrics       the batch measurements
     * @param announcements where every instance learns of the dead letters
     * @param registrations the buffered schemas' registrations
     */
    public BufferedBatchApplierUseCase(final LoggedAsynchronousWrites log, final ReferenceLogAppliers appliers,
            final LongSupplier term, final BufferedApplyBatch.Limits limits, final ApplyMetrics metrics,
            final DeadLetterAnnouncements announcements, final BufferedRegistrations registrations) {
        this(new Sources(log, appliers, metrics, announcements, registrations, Map::of), term, limits, Duration.ZERO,
                System::nanoTime);
    }

    /**
     * @param sources                   what the apply reads and writes
     * @param term                      the leader's term
     * @param limits                    the batch limits
     * @param registrationCheckInterval how often at most a run asks whether the registered schemas are still usable
     * @param nanoTime                  the clock of the interval
     */
    public BufferedBatchApplierUseCase(final Sources sources, final LongSupplier term,
            final BufferedApplyBatch.Limits limits, final Duration registrationCheckInterval,
            final LongSupplier nanoTime) {
        this(sources, term, limits, registrationCheckInterval, nanoTime,
                new UnappliedEntryAgeDomainService(DEFAULT_UNAPPLIED_AGE_LIMIT));
    }

    /**
     * @param sources                   what the apply reads and writes
     * @param term                      the leader's term
     * @param limits                    the batch limits
     * @param registrationCheckInterval how often at most a run asks whether the registered schemas are still usable
     * @param nanoTime                  the clock of the interval
     * @param ages                      warns once of a schema whose oldest unapplied transaction waits too long
     */
    public BufferedBatchApplierUseCase(final Sources sources, final LongSupplier term,
            final BufferedApplyBatch.Limits limits, final Duration registrationCheckInterval,
            final LongSupplier nanoTime, final UnappliedEntryAgeDomainService ages) {
        this.ages = Objects.requireNonNull(ages, "ages must not be null");
        this.registrationCheckNanos = registrationCheckInterval.toNanos();
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime must not be null");
        this.log = sources.log();
        this.appliers = sources.appliers();
        this.term = Objects.requireNonNull(term, "term must not be null");
        this.limits = Objects.requireNonNull(limits, "limits must not be null");
        this.metrics = sources.metrics();
        this.announcements = sources.announcements();
        this.registrations = sources.registrations();
        this.exclusives = sources.exclusives();
    }

    /** @return what the run did */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Run applyAll() {
        watchUnappliedAges();
        final Map<String, List<String>> exclusive = this.exclusives.databases();
        final Map<String, List<SchemaLog>> behind = new TreeMap<>(referencesFirst(exclusive));
        for (final SchemaLog schemaLog : this.log.logs()) {
            if (schemaLog.lastPosition() > 0) {
                databasesOf(schemaLog, exclusive).forEach(database -> behind
                        .computeIfAbsent(database, key -> new ArrayList<>()).add(schemaLog));
            }
        }
        final Tally tally = new Tally();
        final java.util.Set<String> references = exclusive.values().stream().map(List::getFirst)
                .collect(java.util.stream.Collectors.toSet());
        boolean reported = false;
        for (final Map.Entry<String, List<SchemaLog>> database : behind.entrySet()) {
            if (!reported && !references.contains(database.getKey())) {
                reported = true;
                reportExclusive(exclusive, tally, true);
            }
            applyDatabase(database.getKey(), database.getValue(), exclusive, tally);
            if (tally.fenced) {
                break;
            }
        }
        if (!tally.fenced) {
            reportExclusive(exclusive, tally, !reported);
        }
        final boolean checkedBefore = this.registrationsChecked;
        if (!tally.fenced && registrationCheckDue()) {
            endRegistrations(tally);
            if (checkedBefore) {
                forgetHeldPositions();
            }
        }
        return new Run(tally.applied, tally.deadLetters, tally.conflicts, tally.fenced, tally.failed, tally.ended);
    }

    /**
     * Measures how long each schema's oldest unapplied transaction has waited, from the log every instance shares, and
     * warns once of a schema that waits longer than the limit, also while its reference does not answer.
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    private void watchUnappliedAges() {
        final java.time.Instant now = this.clock.instant();
        final List<UnappliedEntryAgeDomainService.UnappliedEntryAge> measured = new ArrayList<>();
        for (final SchemaLog schemaLog : this.log.logs()) {
            final Duration age = this.log.oldestUnapplied(schemaLog.reference(), schemaLog.schema())
                    .map(accepted -> Duration.between(accepted, now)).filter(waited -> !waited.isNegative())
                    .orElse(Duration.ZERO);
            this.metrics.unappliedAge(schemaLog.reference(), schemaLog.schema(), age);
            measured.add(new UnappliedEntryAgeDomainService.UnappliedEntryAge(schemaLog.reference(),
                    schemaLog.schema(), age));
        }
        this.ages.warnings(measured).forEach(warning -> LOGGER.log(System.Logger.Level.WARNING, warning));
    }

    /**
     * @return the order of the databases: the reference of an exclusive replicable virtual schema before the other
     *         databases, which follow the outcomes the reference recorded
     */
    private static java.util.Comparator<String> referencesFirst(final Map<String, List<String>> exclusive) {
        final java.util.Set<String> references = exclusive.values().stream().map(List::getFirst)
                .collect(java.util.stream.Collectors.toSet());
        return java.util.Comparator.<String, Boolean>comparing(database -> !references.contains(database))
                .thenComparing(java.util.Comparator.naturalOrder());
    }

    /**
     * @return the databases that follow a schema's log: every database of an exclusive replicable virtual schema whose
     *         log it is, else the log's reference alone
     */
    static List<String> databasesOf(final SchemaLog schemaLog, final Map<String, List<String>> exclusive) {
        return isExclusive(schemaLog, exclusive) ? exclusive.get(schemaLog.schema()) : List.of(schemaLog.reference());
    }

    private static boolean isExclusive(final SchemaLog schemaLog, final Map<String, List<String>> exclusive) {
        final List<String> databases = exclusive.getOrDefault(schemaLog.schema(), List.of());
        return !databases.isEmpty() && databases.getFirst().equals(schemaLog.reference());
    }

    private void applyDatabase(final String database, final List<SchemaLog> logs,
            final Map<String, List<String>> exclusive, final Tally tally) {
        try {
            final Optional<HeldSession> holding = held(database, this.term.getAsLong());
            if (holding.isPresent()) {
                for (final SchemaLog schemaLog : logs) {
                    if (!tally.fenced) {
                        applySchema(holding.get(), database, schemaLog, isExclusive(schemaLog, exclusive), tally);
                    }
                }
                if (tally.fenced) {
                    release(database);
                }
            }
        } catch (final ProviderException | RuntimeException failure) {
            release(database);
            failed(database, failure, tally);
        }
    }

    /**
     * @return the session to the database held for the leader's term, opened and kept when none is held or the held one
     *         is of an earlier term; empty when the database has no apply
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    private Optional<HeldSession> held(final String database, final long currentTerm) throws ProviderException {
        final HeldSession holding = this.sessions.get(database);
        if (holding != null && holding.term() == currentTerm) {
            return Optional.of(holding);
        }
        release(database);
        final Optional<HeldSession> opened = this.appliers.open(database)
                .map(session -> new HeldSession(currentTerm, session, new java.util.HashMap<>()));
        opened.ifPresent(session -> this.sessions.put(database, session));
        return opened;
    }

    /** Closes the session held to the database, so the next run opens a new one and reads the positions again. */
    private void release(final String database) {
        final HeldSession holding = this.sessions.remove(database);
        if (holding != null) {
            closeQuietly(holding.session());
        }
    }

    private static void closeQuietly(final LogApplier.ApplySession session) {
        try {
            session.close();
        } catch (final Exception closing) {
            LOGGER.log(System.Logger.Level.DEBUG, "An apply session did not close cleanly.", closing);
        }
    }

    /** Closes every session held for the leader's term. */
    @Override
    public void close() {
        new ArrayList<>(this.sessions.keySet()).forEach(this::release);
    }

    /**
     * A database's apply session kept for one leader's term, with the applied position of each schema it read in that
     * term and moved on since.
     */
    private record HeldSession(long term, LogApplier.ApplySession session, Map<String, Long> positions) {
    }

    /**
     * Tells the instance group how far every database of each exclusive schema applied its log: the lowest position
     * of them all, so the log keeps what a database still has to apply, with the reference's outcomes at once, so a
     * client is answered without waiting for a subscriber; while a database's position is unknown, the position stays.
     * The run reports the outcomes once its references applied, before any subscriber, and the positions again at its
     * end.
     *
     * @param withOutcomes whether the report carries the references' outcomes, which a run reports once
     */
    private void reportExclusive(final Map<String, List<String>> exclusive, final Tally tally,
            final boolean withOutcomes) {
        for (final Map.Entry<SchemaLog, Map<String, Long>> reached : tally.reached.entrySet()) {
            final SchemaLog schemaLog = reached.getKey();
            final long known = this.log.appliedPosition(schemaLog.reference(), schemaLog.schema());
            final List<String> databases = databasesOf(schemaLog, exclusive);
            final long lowest = reached.getValue().keySet().containsAll(databases)
                    ? reached.getValue().values().stream().mapToLong(Long::longValue).min().orElse(known) : known;
            final List<LogApplier.TransactionOutcome> outcomes = withOutcomes
                    ? tally.outcomes.getOrDefault(schemaLog, List.of()) : List.of();
            if (lowest > known || !outcomes.isEmpty()) {
                this.log.applied(schemaLog.reference(), schemaLog.schema(), Math.max(lowest, known), outcomes);
            }
        }
    }

    /** @return whether a registration check is due: at the first run, and then once per interval at most */
    private boolean registrationCheckDue() {
        final long now = this.nanoTime.getAsLong();
        if (this.registrationsChecked && now - this.lastRegistrationCheck < this.registrationCheckNanos) {
            return false;
        }
        this.registrationsChecked = true;
        this.lastRegistrationCheck = now;
        return true;
    }

    /**
     * Lets the next run read each database's applied positions again, so a database restored from a backup, whose
     * position went back, replays the log from there even when no new transaction arrives.
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    private void forgetHeldPositions() {
        this.sessions.values().forEach(holding -> holding.positions().clear());
    }

    private static void failed(final String reference, final Exception failure, final Tally tally) {
        if (!tally.failed.contains(reference)) {
            tally.failed.add(reference);
        }
        LOGGER.log(System.Logger.Level.WARNING, () -> ErrorMessage.warning("W-SGC-114")
                .message("The gateway could not apply the write log of reference {{reference}}: {{reason}}.",
                        reference, failure.getMessage())
                .mitigation("Check the apply login of the reference and the apply schema; the next run "
                        + "retries from the applied position, and nothing is lost.")
                .toString());
    }

    /**
     * Ends the registration of each schema the apply login can no longer use, once its log is applied; the log's last
     * position is read after the database's answer, so a transaction appended meanwhile keeps the registration.
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    private void endRegistrations(final Tally tally) {
        for (final Map.Entry<String, Set<String>> reference : new TreeMap<>(this.registrations.registered())
                .entrySet()) {
            if (tally.failed.contains(reference.getKey())) {
                continue;
            }
            try {
                final Optional<LogApplier.ApplySession> opened = this.appliers.open(reference.getKey());
                if (opened.isPresent()) {
                    try (LogApplier.ApplySession session = opened.get()) {
                        endUnusable(session, reference.getKey(), reference.getValue(), tally);
                    }
                }
            } catch (final ProviderException | RuntimeException failure) {
                failed(reference.getKey(), failure, tally);
            }
        }
    }

    private void endUnusable(final LogApplier.ApplySession session, final String reference, final Set<String> schemas,
            final Tally tally) throws ProviderException {
        final Set<String> usable = session.usable(schemas);
        for (final String schema : new java.util.TreeSet<>(schemas)) {
            if (!usable.contains(schema)) {
                final long applied = session.position(schema);
                final long last = this.log.logs().stream().filter(schemaLog -> schemaLog.reference().equals(reference)
                        && schemaLog.schema().equals(schema)).mapToLong(SchemaLog::lastPosition).max().orElse(0);
                final Optional<BufferedRegistrationEnd> end = BufferedRegistrationEnd.decide(reference, schema, false,
                        applied, last);
                if (end.isPresent() && this.registrations.end(reference, schema, ENDED_BY)) {
                    tally.ended++;
                    LOGGER.log(System.Logger.Level.WARNING, end.get()::warning);
                }
            }
        }
    }

    private void applySchema(final HeldSession holding, final String database,
            final SchemaLog schemaLog, final boolean exclusive, final Tally tally) throws ProviderException {
        final LogApplier.ApplySession session = holding.session();
        final boolean follows = exclusive && !database.equals(schemaLog.reference());
        final SchemaRun run = new SchemaRun(session, database, schemaLog, exclusive, follows,
                follows ? referenceOutcomes(schemaLog, tally) : Map.of(), tally);
        final Long known = holding.positions().get(schemaLog.schema());
        long position = known != null ? known : session.position(schemaLog.schema());
        int batches = 0;
        List<Logged> unapplied = unapplied(run, position, batches);
        while (!unapplied.isEmpty()) {
            final LogApplier.BatchApplied applied = applyBatch(run, unapplied, position);
            position = Math.max(position, applied.position());
            unapplied = stopped(run, applied, tally) ? List.of() : unapplied(run, position, ++batches);
        }
        holding.positions().put(schemaLog.schema(), position);
        if (exclusive && !tally.fenced) {
            tally.reached.computeIfAbsent(schemaLog, key -> new TreeMap<>()).put(database, position);
            if (database.equals(schemaLog.reference())) {
                tally.outcomes.put(schemaLog, session.outcomes(schemaLog.schema(),
                        this.log.appliedPosition(schemaLog.reference(), schemaLog.schema())));
            }
        }
    }

    /**
     * One schema's apply on one database in a run: the database's session, whether the schema is exclusive and the
     * database follows its reference, the reference's outcomes it follows, and the run's tally.
     */
    private record SchemaRun(LogApplier.ApplySession session, String database, SchemaLog schemaLog, boolean exclusive,
            boolean follows, Map<Long, LogApplier.TransactionOutcome> decided, Tally tally) {
    }

    /**
     * @return the next transactions of the schema's log the database has not applied, up to a batch; none once the
     *         database applied the log or the run applied its batches
     */
    private List<Logged> unapplied(final SchemaRun run, final long position, final int batches) {
        final SchemaLog schemaLog = run.schemaLog();
        if (position >= schemaLog.lastPosition() || batches >= MAX_BATCHES_PER_RUN) {
            return List.of();
        }
        if (!run.follows()) {
            return this.log.after(schemaLog.reference(), schemaLog.schema(), position, this.limits.maxTransactions());
        }
        final List<Logged> read = this.log.afterFromStorage(schemaLog.reference(), schemaLog.schema(), position,
                this.limits.maxTransactions());
        decideByExclusions(schemaLog, read, run.decided());
        return decidedPrefix(read, run.decided());
    }

    /**
     * Decides each transaction the reference applied up to its applied position by the reference's exclusions alone, so
     * a follower however far behind never needs an outcome the instance group no longer keeps: excluded is a dead
     * letter with the reference's SQLSTATE, anything else is applied.
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private void decideByExclusions(final SchemaLog schemaLog, final List<Logged> read,
            final Map<Long, LogApplier.TransactionOutcome> decided) {
        final long referenceApplied = this.log.appliedPosition(schemaLog.reference(), schemaLog.schema());
        final Map<Long, String> exclusions = this.log.exclusions(schemaLog.reference(), schemaLog.schema());
        for (final Logged logged : read) {
            if (logged.position() <= referenceApplied) {
                decided.putIfAbsent(logged.position(), new LogApplier.TransactionOutcome(logged.position(),
                        logged.transactionId(), logged.idempotencyKey(), List.of(),
                        Optional.ofNullable(exclusions.get(logged.position()))));
            }
        }
    }

    /** Applies a batch of the transactions to the database, counts it, and reports a buffered schema's position. */
    private LogApplier.BatchApplied applyBatch(final SchemaRun run, final List<Logged> unapplied, final long position)
            throws ProviderException {
        final SchemaLog schemaLog = run.schemaLog();
        final BufferedApplyBatch batch = BufferedApplyBatch.of(unapplied, this.limits);
        final long started = System.nanoTime();
        final java.time.Instant now = this.clock.instant();
        final LogApplier.BatchApplied applied = run.session().apply(new LogApplier.Batch(schemaLog.schema(),
                this.term.getAsLong(), batch.members().stream()
                        .map(logged -> run.follows() ? following(logged, run.decided().get(logged.position()))
                                : member(logged, now))
                        .toList(), run.exclusive(), this.limits.maxChangedRows(), run.follows()));
        this.metrics.batch(run.database(), schemaLog.schema(), applied, Duration.ofNanos(System.nanoTime() - started));
        count(run.database(), schemaLog, batch, applied, run.tally());
        if (applied.position() > position && !run.exclusive()) {
            this.log.applied(schemaLog.reference(), schemaLog.schema(), applied.position(), run.session().outcomes(
                    schemaLog.schema(), this.log.appliedPosition(schemaLog.reference(), schemaLog.schema())));
        }
        return applied;
    }

    /** @return whether the batch stopped the schema's run, by a fence or a conflict */
    private boolean stopped(final SchemaRun run, final LogApplier.BatchApplied applied, final Tally tally) {
        final Optional<LogApplier.Stop> stop = applied.stop();
        if (stop.isEmpty()) {
            this.warnedRefusals.remove(List.of(run.database(), run.schemaLog().schema()));
            return false;
        }
        final LogApplier.StopKind stopped = stop.get().kind();
        if (stopped == LogApplier.StopKind.FENCED) {
            tally.fenced = true;
        } else if (stopped == LogApplier.StopKind.REFUSED) {
            warnOfARefusal(run, stop.get());
        } else {
            tally.conflicts++;
        }
        return true;
    }

    /**
     * Warns once per position that a database following its reference refused a transaction the reference applied;
     * its apply of the schema stops there and tries it again in every period, so the databases never differ.
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private void warnOfARefusal(final SchemaRun run, final LogApplier.Stop stop) {
        final List<String> key = List.of(run.database(), run.schemaLog().schema());
        if (Long.valueOf(stop.position()).equals(this.warnedRefusals.put(key, stop.position()))) {
            return;
        }
        LOGGER.log(System.Logger.Level.WARNING, ErrorMessage.warning("W-SGC-180")
                .message("The database {{database}} refused the transaction at position {{position}} of schema "
                        + "{{schema}} with SQLSTATE {{state}}, which its reference {{reference}} applied; its apply of "
                        + "the schema stops before it and tries it again in every period.", run.database(),
                        stop.position(), run.schemaLog().schema(), stop.detail(), run.schemaLog().reference())
                .mitigation("Make the rows of schema {{schema}} on {{database}} the same as on {{reference}}, for "
                        + "example by removing a row written there by hand; the apply goes on by itself.",
                        run.schemaLog().schema(), run.database(), run.schemaLog().reference())
                .toString());
    }

    private void count(final String database, final SchemaLog schemaLog, final BufferedApplyBatch batch,
            final LogApplier.BatchApplied applied, final Tally tally) {
        for (final LogApplier.MemberApplied member : applied.members()) {
            if (member.outcome() == LogApplier.Outcome.APPLIED) {
                tally.applied++;
                if (member.unchangedWrites() > 0) {
                    warnUnchanged(schemaLog, batch, member);
                }
            } else if (member.outcome() == LogApplier.Outcome.DEAD_LETTER) {
                final Optional<Logged> logged = batch.members().stream()
                        .filter(each -> each.position() == member.position()).findFirst();
                if (!database.equals(schemaLog.reference()) || logged.map(Logged::answered).orElse(false)) {
                    // a follower repeats the reference's decision, and a waiting client was answered with the failure
                    continue;
                }
                tally.deadLetters++;
                final BufferedDeadLetter deadLetter = new BufferedDeadLetter(database, schemaLog.schema(),
                        member.position(), logged.map(Logged::transactionId).orElse(""), member.sqlState().orElse(""));
                LOGGER.log(System.Logger.Level.WARNING, deadLetter::warning);
                this.announcements.announce(deadLetter);
            }
        }
    }

    /** Logs a transaction whose statements changed no row: a signal of a lost update, never a refusal. */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    private static void warnUnchanged(final SchemaLog schemaLog, final BufferedApplyBatch batch,
            final LogApplier.MemberApplied member) {
        final Optional<Logged> logged = batch.members().stream()
                .filter(candidate -> candidate.position() == member.position()).findFirst();
        UnchangedWrite.of(schemaLog.schema(), logged.map(Logged::transactionId).orElse(""),
                logged.flatMap(Logged::idempotencyKey), true, member.rowCounts())
                .ifPresent(unchanged -> LOGGER.log(System.Logger.Level.WARNING, unchanged::warning));
    }

    /**
     * @return what the reference of an exclusive schema recorded of the log's transactions, by position: from this run
     *         and from the instance group
     */
    private Map<Long, LogApplier.TransactionOutcome> referenceOutcomes(final SchemaLog schemaLog, final Tally tally) {
        final Map<Long, LogApplier.TransactionOutcome> decided = new java.util.HashMap<>();
        this.log.outcomes(schemaLog.reference(), schemaLog.schema())
                .forEach(outcome -> decided.put(outcome.position(), outcome));
        tally.outcomes.getOrDefault(schemaLog, List.of()).forEach(outcome -> decided.put(outcome.position(), outcome));
        return decided;
    }

    /** @return the transactions up to the first one whose outcome on the reference is not known yet */
    static List<Logged> decidedPrefix(final List<Logged> unapplied,
            final Map<Long, LogApplier.TransactionOutcome> decided) {
        final List<Logged> prefix = new ArrayList<>();
        for (final Logged logged : unapplied) {
            if (!decided.containsKey(logged.position())) {
                break;
            }
            prefix.add(logged);
        }
        return prefix;
    }

    /**
     * A transaction on a database that follows the reference of its exclusive schema: applied when the reference
     * applied it, whatever its deadline, and discarded when the reference discarded it, so every database keeps the
     * same rows (ADR-154).
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    static LogApplier.Member following(final Logged logged, final LogApplier.TransactionOutcome outcome) {
        return new LogApplier.Member(logged.position(), logged.transactionId(), logged.idempotencyKey(),
                logged.searchPath(), logged.writes(), outcome.sqlState().map(sqlState -> new LogApplier.DeadLetter(
                        sqlState, "discarded, as the reference database discarded it")));
    }

    private static LogApplier.Member member(final Logged logged, final java.time.Instant started) {
        final WriteDeadline deadline = new WriteDeadline(logged.transactionId(), logged.deadline());
        return new LogApplier.Member(logged.position(), logged.transactionId(), logged.idempotencyKey(),
                logged.searchPath(), logged.writes(), deadline.passed(started).map(message -> new LogApplier.DeadLetter(
                        DeadLetterNotices.DEADLINE_SQLSTATE, message)), logged.deadline().flatMap(last -> deadline
                                .passedBeforeItsTurn().map(message -> new LogApplier.Expiry(last, new LogApplier
                                        .DeadLetter(DeadLetterNotices.DEADLINE_SQLSTATE, message)))));
    }

    private static final class Tally {
        private int applied;
        private int deadLetters;
        private int conflicts;
        private boolean fenced;
        private int ended;
        private final List<String> failed = new ArrayList<>();
        private final Map<SchemaLog, Map<String, Long>> reached = new java.util.LinkedHashMap<>();
        private final Map<SchemaLog, List<LogApplier.TransactionOutcome>> outcomes = new java.util.HashMap<>();
    }
}
