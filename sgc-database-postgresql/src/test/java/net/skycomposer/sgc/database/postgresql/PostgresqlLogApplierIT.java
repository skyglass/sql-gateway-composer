package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LogApplier.ApplySession;
import net.skycomposer.sgc.database.spi.LogApplier.Batch;
import net.skycomposer.sgc.database.spi.LogApplier.BatchApplied;
import net.skycomposer.sgc.database.spi.LogApplier.Member;
import net.skycomposer.sgc.database.spi.LogApplier.Outcome;
import net.skycomposer.sgc.database.spi.LogApplier.StopKind;
import net.skycomposer.sgc.database.spi.LogApplier.Write;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The PostgreSQL applier of a buffered schema's write log (ADR-149, ADR-210) on the shared PostgreSQL container: each
 * test applies to a buffered schema and an apply schema of its own.
 */
class PostgresqlLogApplierIT {
    private final String suffix = UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
    private final String applySchema = "apply_" + this.suffix;
    private final String transfers = "transfers_" + this.suffix;
    private final LogApplier applier = new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier.Connected(
            connect(), () -> {
                // nothing else to release
            }));
    private ApplySession session;

    @BeforeEach
    void schemasOfItsOwn() throws Exception {
        execute("CREATE SCHEMA " + this.applySchema, "CREATE SCHEMA " + this.transfers,
                "CREATE TABLE " + this.transfers + ".transfer (id int PRIMARY KEY, amount numeric(12,2) NOT NULL, "
                        + "booked date)");
        this.session = this.applier.open(null, new LoginCredentials.Password("apply", new char[0]), this.applySchema);
    }

    @AfterEach
    void dropTheSchemas() throws Exception {
        this.session.close();
        execute("DROP SCHEMA " + this.applySchema + " CASCADE", "DROP SCHEMA " + this.transfers + " CASCADE");
    }

    // [itest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersWhichSchemasTheApplyLoginMayStillUseAndADroppedOneIsNotAmongThem() throws Exception {
        final String dropped = "dropped_" + this.suffix;
        execute("CREATE SCHEMA " + dropped, "DROP SCHEMA " + dropped);

        assertThat(this.session.usable(java.util.Set.of(this.transfers, dropped))).containsExactly(this.transfers);
        assertThat(this.session.usable(java.util.Set.of())).isEmpty();
        assertThat(this.session.position(this.transfers)).as("the session goes on").isZero();
    }

    // [itest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void appliesABatchInOneCommitWithTypedParametersAndTheSessionsSearchPath() throws Exception {
        assertThat(this.session.position(this.transfers)).isZero();

        final BatchApplied done = this.session.apply(batch(1, member(1, deposit(1, "10.50")),
                member(2, new Write("INSERT INTO transfer (id, amount, booked) VALUES ($1, $2, $3)",
                        Arrays.asList("2", "-10.50", null))),
                member(3, new Write("UPDATE transfer SET amount = amount + $2 WHERE id = $1", List.of("1", "1")))));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsOnly(Outcome.APPLIED);
        assertThat(done.members()).extracting(LogApplier.MemberApplied::changedRows).containsExactly(1L, 1L, 1L);
        assertThat(done.stop()).isEmpty();
        assertThat(done.position()).isEqualTo(3);
        assertThat(rows()).isEqualTo("1:11.50,2:-10.50");
        assertThat(this.session.position(this.transfers)).isEqualTo(3);
    }

    // [itest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void keepsAFailingTransactionAsADeadLetterAndAppliesTheRestOfItsBatch() throws Exception {
        this.session.position(this.transfers);
        execute("INSERT INTO " + this.transfers + ".transfer VALUES (20, 1)");

        final BatchApplied done = this.session.apply(batch(1, member(1, deposit(19, "1")), member(2, deposit(20, "1")),
                member(3, deposit(21, "1"))));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(Outcome.APPLIED,
                Outcome.DEAD_LETTER, Outcome.APPLIED);
        assertThat(done.members().get(1).sqlState()).contains("23505");
        assertThat(done.position()).isEqualTo(3);
        assertThat(rows()).isEqualTo("19:1.00,20:1.00,21:1.00");
        assertThat(single("SELECT sqlstate || ' ' || (writes -> 0 ->> 'sql') || ' ' || (writes -> 0 -> 'parameters' "
                + "->> 1) FROM " + this.applySchema + ".dead_letter WHERE position = 2"))
                .isEqualTo("23505 INSERT INTO transfer (id, amount) VALUES ($1, $2) 1");
        assertThat(single("SELECT from_position || ' ' || to_position || ' ' || applied || ' ' || dead_letters || ' ' "
                + "|| changed_rows || ' ' || coalesce(stopped_by, '-') FROM " + this.applySchema + ".apply_batch"))
                .as("the batch's statistics, committed with it").isEqualTo("0 3 2 1 2 -");
        final LogApplier.Member kept = this.session.deadLetter(this.transfers, member(2, deposit(20, "1"))
                .transactionId()).orElseThrow();
        assertThat(kept.position()).isEqualTo(2);
        assertThat(kept.searchPath()).isEqualTo(member(2, deposit(20, "1")).searchPath());
        assertThat(kept.writes()).containsExactlyElementsOf(member(2, deposit(20, "1")).writes());
        assertThat(this.session.deadLetter(this.transfers, "no-such-transaction")).isEmpty();
        final java.time.Instant past = java.time.Instant.now().minusSeconds(3600);
        assertThat(this.session.countDeadLetters(this.transfers, past)).isZero();
        assertThat(this.session.deleteDeadLetters(this.transfers, past)).isEmpty();
        final java.time.Instant later = java.time.Instant.now().plusSeconds(3600);
        assertThat(this.session.countDeadLetters(this.transfers, later)).isOne();
        assertThat(this.session.deleteDeadLetters(this.transfers, later)).containsExactly(2L);
        assertThat(this.session.countDeadLetters(this.transfers, later)).isZero();
    }

    // [itest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void keepsEachTransactionsRowCountsPerStatementWithItsCommitAndReadsThemAfterAPosition() throws Exception {
        this.session.position(this.transfers);
        execute("INSERT INTO " + this.transfers + ".transfer VALUES (30, 1)");

        final BatchApplied first = this.session.apply(batch(1, member(1, deposit(31, "1"),
                new Write("UPDATE transfer SET amount = 2 WHERE id = $1", List.of("99"))), member(2, deposit(30, "1"))));
        this.session.apply(batch(1, member(3, new Write("UPDATE transfer SET amount = 3 WHERE id = $1",
                List.of("31")))));

        assertThat(first.members().getFirst().rowCounts()).containsExactly(1L, 0L);
        assertThat(single("SELECT string_agg(unchanged_writes::text, ' ' ORDER BY to_position) FROM "
                + this.applySchema + ".apply_batch")).isEqualTo("1 0");
        final List<LogApplier.TransactionOutcome> outcomes = this.session.outcomes(this.transfers, 0);
        assertThat(outcomes).extracting(LogApplier.TransactionOutcome::position).containsExactly(1L, 2L, 3L);
        assertThat(outcomes.getFirst().rowCounts()).containsExactly(1L, 0L);
        assertThat(outcomes.get(1).rowCounts()).isEmpty();
        assertThat(outcomes.get(1).sqlState()).contains("23505");
        assertThat(outcomes.get(2).rowCounts()).containsExactly(1L);
        assertThat(this.session.outcomes(this.transfers, 2)).extracting(LogApplier.TransactionOutcome::position)
                .containsExactly(3L);
        assertThat(single("SELECT outcomes::text FROM " + this.applySchema + ".apply_batch WHERE to_position = 2"))
                .as("no bound value and no message of the database").doesNotContain("31", "duplicate", "INSERT");
    }

    // [itest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void aDeadlockCommitsTheMembersBeforeItAndTheNextRunStartsThere() throws Exception {
        this.session.position(this.transfers);
        execute("INSERT INTO " + this.transfers + ".transfer VALUES (10, 0), (20, 0)");
        try (Connection other = connect(); Statement blocker = other.createStatement()) {
            blocker.execute("SET deadlock_timeout = '10s'");
            other.setAutoCommit(false);
            blocker.execute("UPDATE " + this.transfers + ".transfer SET amount = 2 WHERE id = 20");
            final CompletableFuture<BatchApplied> applying = CompletableFuture.supplyAsync(() -> applyQuietly(batch(1,
                    member(1, deposit(1, "1")), member(2, raise(10)), member(3, raise(20)))));
            final CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> {
                try {
                    blocker.execute("UPDATE " + this.transfers + ".transfer SET amount = 2 WHERE id = 10");
                } catch (final SQLException _) {
                    // the applier holds the row until it committed
                }
            }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS));

            final BatchApplied done = applying.get(30, TimeUnit.SECONDS);
            waiting.get(30, TimeUnit.SECONDS);
            other.rollback();

            assertThat(done.stop()).hasValueSatisfying(stop -> {
                assertThat(stop.kind()).isEqualTo(StopKind.CONFLICT);
                assertThat(stop.position()).isEqualTo(3);
                assertThat(stop.detail()).startsWith("40P01");
            });
            assertThat(done.position()).isEqualTo(2);
        }
        assertThat(rows()).isEqualTo("1:1.00,10:1.00,20:0.00");

        final BatchApplied again = this.session.apply(batch(1, member(2, raise(10)), member(3, raise(20))));
        assertThat(again.members()).extracting(LogApplier.MemberApplied::outcome)
                .containsExactly(Outcome.ALREADY_APPLIED, Outcome.APPLIED);
        assertThat(rows()).isEqualTo("1:1.00,10:1.00,20:1.00");
    }

    // [itest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void aFormerLeadersBatchIsFencedAndCommitsNothing() throws Exception {
        this.session.position(this.transfers);
        this.session.apply(batch(5, member(1, deposit(1, "1"))));

        final BatchApplied done = this.session.apply(batch(4, member(2, deposit(2, "1"))));

        assertThat(done.stop()).hasValueSatisfying(stop -> {
            assertThat(stop.kind()).isEqualTo(StopKind.FENCED);
            assertThat(stop.detail()).isEqualTo("term 5");
        });
        assertThat(done.members()).isEmpty();
        assertThat(done.position()).isEqualTo(1);
        assertThat(rows()).isEqualTo("1:1.00");
    }

    @Test
    void refusesAMissingApplySchema() {
        assertThatThrownBy(() -> this.applier.open(null, new LoginCredentials.Password("apply", new char[0]),
                "missing_" + this.suffix)).isInstanceOfSatisfying(ProviderException.class, refused -> {
                    assertThat(refused.sqlState()).isEqualTo("3F000");
                    assertThat(refused.getMessage()).startsWith("E-PG-12");
                });
        assertThatThrownBy(() -> this.applier.open(null, new LoginCredentials.Password("apply", new char[0]),
                "Apply; DROP")).isInstanceOfSatisfying(ProviderException.class,
                        refused -> assertThat(refused.getMessage()).startsWith("E-PG-11"));
    }

    // [itest -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Test
    void createsItsTablesWhileAnotherSessionHoldsTheirLockBrieflyAndGivesUpWhenItKeepsIt() throws Exception {
        this.session.position(this.transfers);
        final LogApplier waitingShortly = new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier
                .Connected(connect(), () -> {
                    // nothing else to release
                }), Duration.ofMillis(200));
        try (Connection other = connect(); Statement locker = other.createStatement()) {
            other.setAutoCommit(false);
            locker.execute("LOCK TABLE " + this.applySchema + ".apply_position IN ACCESS EXCLUSIVE MODE");
            final CompletableFuture<Void> release = CompletableFuture.runAsync(() -> {
                try {
                    other.rollback();
                } catch (final SQLException exception) {
                    throw new IllegalStateException(exception);
                }
            }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS));
            try (ApplySession shortly = waitingShortly.open(null, new LoginCredentials.Password("apply", new char[0]),
                    this.applySchema)) {
                assertThat(shortly.position(this.transfers)).isZero();
            }
            release.get(5, TimeUnit.SECONDS);

            locker.execute("LOCK TABLE " + this.applySchema + ".apply_position IN ACCESS EXCLUSIVE MODE");
            try (ApplySession shortly = waitingShortly.open(null, new LoginCredentials.Password("apply", new char[0]),
                    this.applySchema)) {
                assertThatThrownBy(() -> shortly.position(this.transfers)).isInstanceOfSatisfying(
                        ProviderException.class, refused -> assertThat(refused.sqlState()).isEqualTo("55P03"));
            }
            other.rollback();
        }
    }

    // [itest -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Test
    void aRowLockAClientHoldsStopsTheBatchAsAConflictInsteadOfTheLog() throws Exception {
        execute("INSERT INTO " + this.transfers + ".transfer VALUES (10, 0)");
        final LogApplier waitingShortly = new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier
                .Connected(connect(), () -> {
                    // nothing else to release
                }), Duration.ofMillis(200));
        try (Connection client = connect(); Statement reader = client.createStatement();
                ApplySession shortly = waitingShortly.open(null, new LoginCredentials.Password("apply", new char[0]),
                        this.applySchema)) {
            shortly.position(this.transfers);
            client.setAutoCommit(false);
            reader.execute("SELECT * FROM " + this.transfers + ".transfer WHERE id = 10 FOR UPDATE");

            final BatchApplied done = shortly.apply(batch(1, member(1, deposit(1, "1")), member(2, raise(10))));

            assertThat(done.stop()).hasValueSatisfying(stop -> {
                assertThat(stop.kind()).isEqualTo(StopKind.CONFLICT);
                assertThat(stop.position()).isEqualTo(2);
            });
            assertThat(done.position()).isEqualTo(1);
            client.rollback();
        }
        assertThat(rows()).isEqualTo("1:1.00,10:0.00");
    }

    private BatchApplied applyQuietly(final Batch batch) {
        try {
            return this.session.apply(batch);
        } catch (final ProviderException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private Batch batch(final long term, final Member... members) {
        return new Batch(this.transfers, term, List.of(members));
    }

    private Member member(final long position, final Write... writes) {
        return new Member(position, "tx-" + position, Optional.empty(), "\"" + this.transfers + "\", public",
                List.of(writes));
    }

    private static Write deposit(final int id, final String amount) {
        return new Write("INSERT INTO transfer (id, amount) VALUES ($1, $2)", List.of(String.valueOf(id), amount));
    }

    private static Write raise(final int id) {
        return new Write("UPDATE transfer SET amount = amount + 1 WHERE id = $1", List.of(String.valueOf(id)));
    }

    private String rows() throws SQLException {
        return single("SELECT string_agg(id || ':' || amount, ',' ORDER BY id) FROM " + this.transfers + ".transfer");
    }

    private static String single(final String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getString(1);
        }
    }

    private static void execute(final String... statements) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static Connection connect() {
        final var database = SharedTestDatabase.container();
        try {
            return DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
