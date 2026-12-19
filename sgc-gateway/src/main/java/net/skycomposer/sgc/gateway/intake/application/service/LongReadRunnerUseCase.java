package net.skycomposer.sgc.gateway.intake.application.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultTables;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.LongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;
import net.skycomposer.sgc.gateway.intake.domain.StoredLongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadLease;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;

/**
 * Runs long reads ({@code uc~statement-intake.long-read-runner~1}, ADR-144): it admits a submission, runs the read on a
 * second session of the client's own login into a result table, and answers its status, its result in pages, and its
 * cancellation to the submitting login on any instance; the read's lifecycle is a row of the configuration database,
 * and the sessions it runs on are the only thing an instance holds.
 */
@ApplicationService
public class LongReadRunnerUseCase {
    /** The columns of {@code sgc.query_status}. */
    public static final List<String> STATUS_COLUMNS = List.of("query_id", "state", "submitted_at", "started_at",
            "ended_at", "row_count", "sqlstate", "message");
    private static final Pattern EXPIRY = Pattern.compile("\"exp\"\\s*+:\\s*+(\\d++)");
    private static final String FEATURE_NOT_SUPPORTED = "0A000";
    private static final String ONE_ROW = "SELECT 1";

    private final LongReads reads;
    private final LongReadDatabases databases;
    private final LongReadMetrics metrics;
    private final Settings settings;
    private final Executor threads;
    private final Clock clock;
    private final Map<String, ProviderSession> running = new ConcurrentHashMap<>();

    /**
     * The limits of long reads.
     *
     * @param instance           this instance, the holder of the leases of the reads it runs
     * @param maxRunningPerLogin the most reads one login runs at once
     * @param maxResultSize      the most bytes a result holds
     * @param statementTimeout   how long a read may run
     * @param resultTimeToLive   how long a result lives after its read completed
     * @param lease              how long a running read's lease lasts without renewal
     * @param resultsSchema      the schema of the results, which the apply login owns
     */
    public record Settings(String instance, int maxRunningPerLogin, long maxResultSize, Duration statementTimeout,
            Duration resultTimeToLive, Duration lease, String resultsSchema) {
    }

    /**
     * @param reads     the long reads in the configuration database
     * @param databases the reference databases
     * @param metrics   the measurements of the reads
     * @param settings  the limits
     * @param threads   the gateway's threads, which run the reads
     * @param clock     the clock
     */
    public LongReadRunnerUseCase(final LongReads reads, final LongReadDatabases databases,
            final LongReadMetrics metrics, final Settings settings, final Executor threads, final Clock clock) {
        this.reads = reads;
        this.databases = databases;
        this.metrics = metrics;
        this.settings = settings;
        this.threads = threads;
        this.clock = clock;
    }

    /**
     * @param submitted the submission
     * @param session   the client's session
     * @param access    the client's own session on its reference
     * @return the query ID, or why the submission is refused
     */
    // [impl -> dsn~asynchronous-queries-with-expiring-results~1]
    public GatewayAnswer submit(final GatewayStatement.SubmitQuery submitted, final ClientSession session,
            final ClientSessionAccess access) {
        final Optional<ResultTables> tables = this.databases.tables(session.reference());
        if (tables.isEmpty()) {
            return refused(new Refusal(FEATURE_NOT_SUPPORTED, ErrorMessage.error("E-SGC-151")
                    .message("The reference {{reference}} cannot keep the results of long reads.", session.reference())
                    .mitigation("Run the read synchronously, or connect to a reference whose database plugin keeps "
                            + "results.").toString()));
        }
        final Optional<LoginCredentials> kept = access.keptLogin();
        final String login = login(access);
        final Instant now = this.clock.instant();
        final LongRead.Submission submission = new LongRead.Submission(UUID.randomUUID().toString(),
                submitted.key(), login, fingerprint(submitted.read()), now);
        final LongReadAdmission.SubmittingSession submitting = new LongReadAdmission.SubmittingSession(
                access.roleChanged(), keptLogin(kept));
        final LongReadAdmission admission = new LongReadAdmission(this.settings.maxRunningPerLogin(),
                this.settings.statementTimeout());
        final LongReadAdmission.Admission decided = this.reads.admit(login, session.reference(),
                new LongReadLease(this.settings.instance(), now.plus(this.settings.lease())),
                known -> admission.admit(submission, submitting, known));
        return switch (decided) {
            case LongReadAdmission.Admission.Refused(final Refusal refusal) -> refused(refusal);
            case LongReadAdmission.Admission.Resent(final LongRead read) -> queryId(read);
            case LongReadAdmission.Admission.Admitted(final LongRead read) -> {
                start(read, session.reference(), kept.orElseThrow(), submitted.read(), tables.get());
                yield queryId(read);
            }
        };
    }

    /**
     * @param shown  the statement
     * @param access the client's own session
     * @return the read's status, or the refusal of a login that may not see it
     */
    public GatewayAnswer status(final GatewayStatement.ShowQueryStatus shown, final ClientSessionAccess access) {
        final Optional<StoredLongRead> stored = visible(shown.queryId(), access);
        if (stored.isEmpty()) {
            return refused(notVisible());
        }
        final LongRead read = stored.get().read();
        final LongRead.Progress progress = read.progress();
        return new GatewayAnswer.Rows(STATUS_COLUMNS, List.of(Arrays.asList(read.submission().queryId(),
                read.state().name().toLowerCase(Locale.ROOT), read.submission().submittedAt().toString(),
                text(progress.startedAt()), text(progress.endedAt()),
                read.state() == LongReadState.COMPLETED || read.state() == LongReadState.EXPIRED
                        ? Long.toString(progress.rowCount()) : null,
                progress.failure() == null ? null : progress.failure().sqlState(),
                progress.failure() == null ? null : progress.failure().message())), ONE_ROW);
    }

    /**
     * @param queryId the query ID
     * @return the columns of the read's result, empty when it has none to fetch
     */
    public List<String> resultColumns(final String queryId) {
        return this.reads.find(queryId).filter(stored -> stored.read().state() == LongReadState.COMPLETED)
                .map(StoredLongRead::columns).orElse(List.of());
    }

    /**
     * @param fetched the statement
     * @param access  the client's own session, whose grants decide the fetch
     * @return the page of the result, or why it cannot be fetched
     */
    public GatewayAnswer result(final GatewayStatement.FetchQueryResult fetched, final ClientSessionAccess access) {
        final Optional<StoredLongRead> stored = visible(fetched.queryId(), access);
        if (stored.isEmpty()) {
            return refused(notVisible());
        }
        final LongRead read = stored.get().read();
        if (read.state() != LongReadState.COMPLETED) {
            return refused(new Refusal("55000", ErrorMessage.error("E-SGC-152")
                    .message("The long read {{query}} has no result to fetch: it is {{state}}.",
                            read.submission().queryId(), read.state().name().toLowerCase(Locale.ROOT))
                    .mitigation("Follow it with sgc.query_status until it is completed; a failed, cancelled, or "
                            + "expired read is submitted again with a new key.").toString()));
        }
        final Optional<ResultTables> tables = this.databases.tables(stored.get().reference());
        if (tables.isEmpty()) {
            return refused(notVisible());
        }
        try {
            final List<List<String>> rows = access.rows(tables.get().select(this.settings.resultsSchema(), table(read), stored.get().columns(),
                    fetched.offset(), fetched.limit()));
            return new GatewayAnswer.Rows(stored.get().columns(), rows, "SELECT " + rows.size());
        } catch (final ProviderException refusal) {
            return new GatewayAnswer.Refused(refusal.sqlState(), refusal.getMessage());
        }
    }

    /**
     * @param cancelled the statement
     * @param access    the client's own session
     * @return the read's state after the cancellation, or the refusal of a login that may not see it
     */
    public GatewayAnswer cancel(final GatewayStatement.CancelQuery cancelled, final ClientSessionAccess access) {
        final Optional<StoredLongRead> stored = visible(cancelled.queryId(), access);
        if (stored.isEmpty()) {
            return refused(notVisible());
        }
        final LongRead read = stored.get().read().cancelled(this.clock.instant());
        if (read != stored.get().read()) {
            if (this.reads.save(read, List.of())) {
                measure(read);
            }
            Optional.ofNullable(this.running.get(cancelled.queryId())).ifPresent(ProviderSession::cancel);
        }
        return new GatewayAnswer.Rows(List.of("cancel_query"),
                List.of(List.of(read.state().name().toLowerCase(Locale.ROOT))), ONE_ROW);
    }

    /** Renews the leases of the reads this instance runs, and stops those that ended meanwhile. */
    public void renewLeases() {
        final Set<String> mine = Set.copyOf(this.running.keySet());
        if (mine.isEmpty()) {
            return;
        }
        this.reads.renew(this.settings.instance(), this.clock.instant().plus(this.settings.lease()), mine)
                .forEach(ended -> Optional.ofNullable(this.running.get(ended)).ifPresent(ProviderSession::cancel));
    }

    /**
     * Ends what outlived its time: a read whose instance stopped fails, a result past its time to live expires, and
     * the result tables of ended reads are dropped with the apply login.
     */
    public void expire() {
        final Instant now = this.clock.instant();
        for (final StoredLongRead lapsed : this.reads.lapsed(now)) {
            final String holder = lapsed.read().progress().leaseHolder();
            final LongRead failed = lapsed.read().leaseEnded(holder == null ? "" : holder, now);
            if (failed != lapsed.read() && this.reads.save(failed, List.of())) {
                measure(failed);
            }
        }
        for (final StoredLongRead completed : this.reads.completedBefore(now.minus(this.settings.resultTimeToLive()))) {
            if (this.reads.save(completed.read().expired(now, this.settings.resultTimeToLive()), completed.columns())) {
                this.metrics.expired();
            }
        }
        for (final StoredLongRead ended : this.reads.undropped()) {
            try {
                if (this.databases.drop(ended.reference(), this.settings.resultsSchema(), table(ended.read()))) {
                    this.reads.dropped(ended.read().submission().queryId());
                }
            } catch (final ProviderException _) {
                // the next run drops it again
            }
        }
    }

    private void start(final LongRead submitted, final String reference, final LoginCredentials login,
            final String sql, final ResultTables tables) {
        this.threads.execute(() -> run(submitted, reference, login, sql, tables));
    }

    private void run(final LongRead submitted, final String reference, final LoginCredentials login, final String sql,
            final ResultTables tables) {
        final String queryId = submitted.submission().queryId();
        LongRead read = submitted.started(this.settings.instance(), this.clock.instant());
        try (ProviderSession session = this.databases.open(reference, login)) {
            this.running.put(queryId, session);
            if (!this.reads.save(read, List.of())) {
                return;
            }
            session.execute(tables.timeout(this.settings.statementTimeout()));
            final long rows = count(session.execute(tables.create(this.settings.resultsSchema(), table(read), sql)));
            final List<String> columns = values(session, tables.columns(this.settings.resultsSchema(), table(read)));
            final String measuredSize = values(session, tables.size(this.settings.resultsSchema(), table(read))).getFirst();
            final long size = Long.parseLong(measuredSize);
            this.metrics.resultSize(Double.parseDouble(measuredSize));
            final LongRead measured = read.resultGrew(size, this.settings.maxResultSize(), this.clock.instant());
            if (measured.state() == LongReadState.FAILED) {
                session.execute(tables.drop(this.settings.resultsSchema(), table(read)));
                read = measured;
                saveEnded(read, List.of());
                return;
            }
            read = read.completed(rows, this.clock.instant());
            saveEnded(read, columns);
        } catch (final ProviderException failure) {
            final String sqlState = failure.sqlState() == null ? "XX000" : failure.sqlState();
            final LongRead failed = "57014".equals(sqlState) && read.progress().startedAt() != null
                    ? read.timedOut(this.settings.statementTimeout(),
                            read.progress().startedAt().plus(this.settings.statementTimeout()))
                    : read.failedBy(new Refusal(sqlState, failure.getMessage()), this.clock.instant());
            saveEnded(failed, List.of());
        } catch (final RuntimeException failure) {
            saveEnded(read.failedBy(new Refusal("XX000", ErrorMessage.error("E-SGC-153")
                    .message("The long read {{query}} failed in the gateway: {{reason}}", queryId,
                            failure.getMessage())
                    .mitigation("Submit the read again with a new key; if it fails again, report it to the "
                            + "operator.").toString()), this.clock.instant()), List.of());
        } finally {
            this.running.remove(queryId);
        }
    }

    private void saveEnded(final LongRead read, final List<String> columns) {
        if (this.reads.save(read, columns)) {
            measure(read);
        }
    }

    private void measure(final LongRead ended) {
        final LongRead.Progress progress = ended.progress();
        this.metrics.ended(ended.state(), progress.startedAt() == null || progress.endedAt() == null ? Duration.ZERO
                : Duration.between(progress.startedAt(), progress.endedAt()));
    }

    private static long count(final StatementResult result) {
        return result instanceof StatementResult.UpdateCount(final long count) ? count : 0;
    }

    private static List<String> values(final ProviderSession session, final String query) throws ProviderException {
        final StatementResult result = session.execute(query);
        if (!(result instanceof StatementResult.Rows(final var rows))) {
            return List.of();
        }
        final List<String> values = new ArrayList<>();
        try (rows) {
            for (List<List<Object>> fetched = rows.fetch(1_000); !fetched.isEmpty(); fetched = rows.fetch(1_000)) {
                fetched.forEach(row -> values.add(String.valueOf(row.getFirst())));
            }
        }
        return values;
    }

    private Optional<StoredLongRead> visible(final String queryId, final ClientSessionAccess access) {
        final String login = login(access);
        return this.reads.find(queryId).filter(stored -> stored.read().refusalFor(login).isEmpty());
    }

    private static Refusal notVisible() {
        return LongRead.invisible();
    }

    private static String login(final ClientSessionAccess access) {
        return access.keptLogin().map(LoginCredentials::user).orElseGet(() -> access.facts(Set.of()).role());
    }

    /**
     * @param kept the login the gateway holds
     * @return what the admission knows of it: a token with its expiry, a password, or none
     */
    static LongReadAdmission.KeptLogin keptLogin(final Optional<LoginCredentials> kept) {
        if (kept.isEmpty()) {
            return new LongReadAdmission.KeptLogin.Relayed();
        }
        return switch (kept.get()) {
            case LoginCredentials.Password _ -> new LongReadAdmission.KeptLogin.Password();
            case LoginCredentials.Token token -> new LongReadAdmission.KeptLogin.Token(expiry(token.token().value()));
        };
    }

    /** @return the expiry of a JSON web token the gateway admitted, or the epoch, which no read outlives, without one */
    static Instant expiry(final String token) {
        final String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return Instant.EPOCH;
        }
        try {
            final Matcher expiry = EXPIRY.matcher(new String(Base64.getUrlDecoder().decode(parts[1]),
                    StandardCharsets.UTF_8));
            return expiry.find() ? Instant.ofEpochSecond(Long.parseLong(expiry.group(1))) : Instant.EPOCH;
        } catch (final IllegalArgumentException _) {
            return Instant.EPOCH;
        }
    }

    /** @return the fingerprint of a read, which the gateway stores instead of the read */
    static String fingerprint(final String read) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(read.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }

    /** @return the name of a read's result table */
    static String table(final LongRead read) {
        return "q_" + read.submission().queryId().replace("-", "");
    }

    private static GatewayAnswer queryId(final LongRead read) {
        return new GatewayAnswer.Rows(List.of("submit_query"), List.of(List.of(read.submission().queryId())),
                ONE_ROW);
    }

    private static GatewayAnswer refused(final Refusal refusal) {
        return new GatewayAnswer.Refused(refusal.sqlState(), refusal.message());
    }

    private static String text(final Instant time) {
        return time == null ? null : time.toString();
    }
}
