package net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import org.awaitility.Awaitility;
import org.springframework.context.ApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.micrometer.core.instrument.MeterRegistry;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;
import net.skycomposer.sgc.gateway.bdd.statementintake.createanexclusivereplicablevirtualschema.exclusiveschemadeclarer.ExclusiveSchemaDeclarerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.testsupport.CapturedLog;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest.Answer;

/**
 * The glue of {@code exclusive-write-submitter}: Dana, the shared container's DBA, declares the schema {@code bank} and
 * creates its table through the gateway, which the apply runs as the schema's owner role on both databases; the teller
 * writes it through the gateway. The declaration, the roles, and the teller's writes are the steps of
 * {@code replicated-write-pinner}, which this glue shares.
 */
public class ExclusiveWriteSubmitterUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String SCHEMA = "bank";
    private static final Duration SOON = Duration.ofSeconds(20);

    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private final ExclusiveSchemaDeclarerUseCaseAcceptanceTest declarer;
    private final ApplicationContext application;
    private static final String PLAIN = "a plain statement";
    private static final String PREPARED = "a prepared execution";
    private static final String HELD = "the COMMIT of a transaction that held it";
    private String canary;
    private String sent;
    private SQLException refused;
    private CapturedLog log;
    /** The SQLSTATEs of a refusal a client may retry: a connection failure, a rollback, or insufficient resources. */
    private static final String RETRYABLE = "(08|40|53|57P).*";
    private Path objects;
    private boolean closedSubscriber;
    /** The reference's session whose lock on the table keeps the apply from writing it, while it does not answer. */
    private Connection lock;
    private String transactionId;
    /** When the write was refused: an apply attempt that started before it may still commit the write. */
    private java.time.Instant refusedAt;
    /** The position the reference had applied once the table was created through the log. */
    private long createdAt = -1;

    ExclusiveWriteSubmitterUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final ExclusiveSchemaDeclarerUseCaseAcceptanceTest declarer, final ApplicationContext application) {
        this.pinner = pinner;
        this.declarer = declarer;
        this.application = application;
    }

    @After
    public void restore() throws java.io.IOException, SQLException {
        if (this.log != null) {
            this.log.close();
        }
        if (this.objects != null) {
            Files.setPosixFilePermissions(this.objects, PosixFilePermissions.fromString("rwx------"));
        }
        answersAgain(SUBSCRIBER);
        answersAgain(REFERENCE);
    }

    @Given("Dana created table {string} with the columns {string} through the gateway")
    public void danaCreatedTheTable(final String table, final String columns) throws SQLException {
        final Answer created = this.pinner.run(SharedTestDatabase.DBA, "CREATE TABLE " + table + " (" + columns + ")");
        assertThat((Throwable) created.error()).isNull();
        exists(table);
    }

    @Then("Dana is answered {string} after {string} applied it")
    public void danaIsAnswered(final String tag, final String reference) throws SQLException {
        assertThat(reference).isEqualTo(REFERENCE);
        assertThat((Throwable) this.declarer.refusal()).isNull();
        assertThat(tag).isEqualTo("CREATE TABLE");
        assertThat(owner(REFERENCE, "bank.notes")).isNotNull();
    }

    @Then("on {string} and {string} table {string} exists and belongs to the schema's owner role {string}")
    public void theTableBelongsToTheOwnerRole(final String reference, final String subscriber, final String table,
            final String owner) {
        assertThat(List.of(reference, subscriber)).containsExactly(REFERENCE, SUBSCRIBER);
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            assertThat(owner(REFERENCE, table)).isEqualTo(owner);
            assertThat(owner(SUBSCRIBER, table)).isEqualTo(owner);
        });
    }

    @Then("teller is answered {string} after {string} applied the write")
    public void tellerIsAnsweredAfterTheReferenceApplied(final String tag, final String reference)
            throws SQLException {
        assertThat(reference).isEqualTo(REFERENCE);
        final Answer written = this.pinner.answer();
        assertThat((Throwable) written.error()).isNull();
        assertThat(written.updateCount()).isEqualTo(Integer.parseInt(tag.substring(tag.lastIndexOf(' ') + 1)));
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE,
                "SELECT count(*) FROM bank.transfers")).isEqualTo("1");
    }

    @Then("the schema's transaction log holds the write as one transaction with its pinned values")
    public void theLogHoldsOneTransaction() throws SQLException {
        assertThat(appliedPosition(REFERENCE)).isEqualTo(this.createdAt + 1);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE,
                "SELECT count(*) FROM bank.transfers WHERE id IS NOT NULL AND booked_at IS NOT NULL")).isEqualTo("1");
    }

    @Then("{string} and {string} hold the same row, with the same id and booked_at")
    public void bothHoldTheSameRow(final String reference, final String subscriber) {
        sameRows(reference, subscriber, 1);
    }

    @Then("teller is answered with the transaction's ID once the schema's transaction log holds it")
    public void tellerIsAnsweredWithTheTransactionsId() {
        final Answer written = this.pinner.answer();
        assertThat((Throwable) written.error()).isNull();
        assertThat((Throwable) written.warning()).isNotNull();
        assertThat(written.warning().getMessage()).startsWith("W-SGC-96:").contains(SCHEMA)
                .containsPattern("transaction \\S+ is in the write log");
    }

    @Then("{string} and {string} hold the same row soon after")
    public void bothHoldTheSameRowSoonAfter(final String reference, final String subscriber) {
        sameRows(reference, subscriber, 1);
    }

    @Given("{string} holds a row with id {string}")
    public void theTableHoldsARow(final String table, final String id) throws SQLException {
        final Answer written = this.pinner.run("teller", "INSERT INTO " + table + " (id, amount, booked_at) VALUES ('" + id
                + "', 1, now())");
        assertThat((Throwable) written.error()).isNull();
        sameRows(REFERENCE, SUBSCRIBER, 1);
        this.canary = id;
        this.log = CapturedLog.of("net.skycomposer");
    }

    // [at -> scn~statement-intake.exclusive-write-submitter-answers-a-constraint-violation-as-postgresql-does~1]
    @When("teller sends {string} as {}")
    public void tellerSends(final String sql, final String shape) throws SQLException {
        this.sent = sql;
        try (Connection session = this.pinner.login("teller")) {
            this.refused = send(session, sql, shape, false);
        }
    }

    @Then("teller gets SQLSTATE {string}, as PostgreSQL answers the same statement as {}, with an error code and a mitigation")
    public void tellerGetsTheSqlState(final String sqlState, final String shape) throws SQLException {
        assertThat((Throwable) this.refused).isNotNull();
        assertThat(this.refused.getSQLState()).isEqualTo(sqlState);
        assertThat(this.refused.getMessage()).contains("E-SGC-170:").contains("Correct the write");
        try (Connection plain = ReplicatedWritePinnerUseCaseAcceptanceTest.ownerSession(REFERENCE)) {
            final SQLException direct = send(plain, this.sent, shape, true);
            assertThat((Throwable) direct).isNotNull();
            assertThat(direct.getSQLState()).isEqualTo(this.refused.getSQLState());
        }
    }

    @Then("the answer, the gateway's log, its metrics, and its apply runs do not contain {string}")
    public void nothingContainsTheValue(final String value) throws SQLException {
        assertThat(value).isEqualTo(this.canary);
        for (Throwable answer = this.refused; answer != null; answer = answer.getCause()) {
            assertThat(String.valueOf(answer.getMessage())).doesNotContain(value);
        }
        for (SQLException next = this.refused.getNextException(); next != null; next = next.getNextException()) {
            assertThat(String.valueOf(next.getMessage())).doesNotContain(value);
        }
        awaitBothApplied();
        assertThat(this.log.messages()).noneSatisfy(message -> assertThat(message).contains(value));
        this.application.getBean(MeterRegistry.class).getMeters().forEach(meter ->
                assertThat(meter.getId().toString()).doesNotContain(value));
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                    "SELECT coalesce(string_agg(b::text, ' '), '') FROM " + TestProtocolConnector.APPLY_USER
                            + ".apply_batch b WHERE schema_name = '" + SCHEMA + "'")).as(database)
                    .doesNotContain(value);
        }
    }

    @Then("neither database keeps a row of the write, and the schema's transaction log marks it discarded")
    public void noRowAndTheLogMarksItDiscarded() throws SQLException {
        final long position = awaitBothApplied();
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT count(*) || ' ' || count(*) FILTER (WHERE amount = 5) FROM bank.transfers"))
                    .as(database).isEqualTo("1 0");
        }
        assertThat(this.application.getBean(AsynchronousWrites.class).awaitOutcome(REFERENCE, SCHEMA, position,
                Duration.ofSeconds(5))).hasValueSatisfying(outcome ->
                        assertThat(outcome.sqlState()).contains(this.refused.getSQLState()));
        this.log.close();
    }

    /** @return the position both databases applied, once the subscriber applied what the reference did */
    public static long awaitBothApplied() throws SQLException {
        final long position = appliedPosition(REFERENCE);
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(appliedPosition(SUBSCRIBER)).isEqualTo(position));
        return position;
    }

    /**
     * Sends a statement in one of the shapes a client sends it; straight to PostgreSQL, it runs in a transaction that is
     * rolled back, so the database keeps nothing of it.
     *
     * @return the refusal; {@code null} when it was answered
     */
    private static SQLException send(final Connection session, final String sql, final String shape,
            final boolean rollBack) throws SQLException {
        session.setAutoCommit(!rollBack && !HELD.equals(shape));
        try {
            switch (shape) {
                case PLAIN -> {
                    try (Statement statement = session.createStatement()) {
                        statement.execute(sql);
                    }
                }
                case PREPARED -> {
                    try (PreparedStatement statement = session.prepareStatement(sql)) {
                        statement.executeUpdate();
                    }
                }
                case HELD -> {
                    try (Statement statement = session.createStatement()) {
                        statement.execute(sql);
                    }
                    if (!rollBack) {
                        session.commit();
                    }
                }
                default -> throw new IllegalArgumentException("Unknown shape " + shape);
            }
            return null;
        } catch (final SQLException refused) {
            return refused;
        } finally {
            if (!session.getAutoCommit()) {
                session.rollback();
            }
        }
    }

    @Given("{string} does not answer")
    public void theDatabaseDoesNotAnswer(final String database) throws SQLException {
        if (SUBSCRIBER.equals(database)) {
            this.closedSubscriber = true;
            asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS false",
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                            + TestProtocolConnector.SUBSCRIBER_DATABASE + "' AND pid <> pg_backend_pid()");
        } else {
            assertThat(database).isEqualTo(REFERENCE);
            this.lock = ReplicatedWritePinnerUseCaseAcceptanceTest.ownerSession(REFERENCE);
            this.lock.setAutoCommit(false);
            try (Statement statement = this.lock.createStatement()) {
                statement.execute("LOCK TABLE bank.transfers IN ACCESS EXCLUSIVE MODE");
            }
        }
    }

    /** Lets a database that did not answer answer again. */
    public void answersAgain(final String database) throws SQLException {
        if (SUBSCRIBER.equals(database) && this.closedSubscriber) {
            asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS true");
            this.closedSubscriber = false;
        }
        if (REFERENCE.equals(database) && this.lock != null) {
            this.lock.rollback();
            this.lock.close();
            this.lock = null;
        }
    }

    @Given("the object storage does not answer")
    public void theObjectStorageDoesNotAnswer() throws java.io.IOException {
        this.objects = Path.of(this.application.getEnvironment().getRequiredProperty(
                "sgc.gateway.object-storage.directory"));
        Files.setPosixFilePermissions(this.objects, PosixFilePermissions.fromString("---------"));
    }

    @Then("teller is refused with a retryable error code and a mitigation that names the object storage")
    public void tellerIsRefusedForTheObjectStorage() {
        final SQLException refusal = this.pinner.answer().error();
        assertThat((Throwable) refusal).isNotNull();
        assertThat(refusal.getSQLState()).matches(RETRYABLE);
        assertThat(refusal.getMessage()).containsIgnoringCase("object storage");
    }

    @Then("neither database and no log holds the write")
    public void nothingHoldsTheWrite() throws java.io.IOException, SQLException {
        Files.setPosixFilePermissions(this.objects, PosixFilePermissions.fromString("rwx------"));
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT count(*) FROM bank.transfers WHERE amount = 40")).as(database).isEqualTo("0");
        }
        try (java.util.stream.Stream<Path> stored = Files.walk(this.objects)) {
            assertThat(stored.filter(Files::isRegularFile).filter(file -> contains(file, "VALUES (gen_random_uuid(), 40,")))
                    .isEmpty();
        }
    }

    @Then("after the write's deadline and one apply attempt teller is refused with a retryable error code that names the transaction's ID")
    public void tellerIsRefusedNamingTheTransaction() {
        final SQLException refusal = this.pinner.answer().error();
        assertThat((Throwable) refusal).isNotNull();
        assertThat(refusal.getSQLState()).isEqualTo("40003");
        final java.util.regex.Matcher named = java.util.regex.Pattern.compile("transaction '?([0-9a-f-]{36})")
                .matcher(refusal.getMessage());
        assertThat(named.find()).as(refusal.getMessage()).isTrue();
        this.transactionId = named.group(1);
        this.refusedAt = java.time.Instant.now();
    }

    @Then("once {string} answers again, neither database keeps the write, and SHOW GATEWAY OUTCOME of its transaction ID answers state {string} with SQLSTATE {string}")
    public void theOutcomeSaysDiscarded(final String database, final String state, final String sqlState)
            throws SQLException {
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE, "RESET ROLE",
                        "SELECT count(*) FROM pg_stat_activity WHERE usename = current_user AND wait_event_type = 'Lock'"
                                + " AND query_start < to_timestamp(" + this.refusedAt.toEpochMilli() + " / 1000.0)"))
                        .as("apply attempts that started before the refusal").isEqualTo("0"));
        answersAgain(database);
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
            final Answer outcome = this.pinner.run("teller", "SHOW GATEWAY OUTCOME '" + this.transactionId + "'");
            assertThat((Throwable) outcome.error()).isNull();
            assertThat(outcome.rows()).singleElement().satisfies(row -> {
                assertThat(row).containsEntry("state", state).containsEntry("sqlstate", sqlState);
            });
        });
        awaitBothApplied();
        for (final String each : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(each,
                    "SELECT count(*) FROM bank.transfers WHERE amount = 30")).as(each).isEqualTo("0");
        }
    }

    private static boolean contains(final Path file, final String text) {
        try {
            return new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1).contains(text);
        } catch (final java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static void asSuperuser(final String... statements) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        try (Connection superuser = java.sql.DriverManager.getConnection(container.getJdbcUrl(),
                container.getUsername(), container.getPassword()); Statement statement = superuser.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    /** Waits until both databases hold the same rows of {@code bank.transfers}, as many as given. */
    public static void sameRows(final String reference, final String subscriber, final int rows) {
        assertThat(List.of(reference, subscriber)).containsExactly(REFERENCE, SUBSCRIBER);
        final String all = "SELECT count(*) || ':' || coalesce(string_agg(id || ' ' || amount || ' ' || booked_at, ','"
                + " ORDER BY id), '') FROM bank.transfers";
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            final String onReference = ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE, all);
            assertThat(onReference).startsWith(rows + ":");
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, all)).isEqualTo(onReference);
        });
    }

    /** @return the position of the schema's log the database applied */
    public static long appliedPosition(final String database) throws SQLException {
        final String position = ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                "SELECT coalesce(max(position), 0) FROM " + TestProtocolConnector.APPLY_USER
                        + ".apply_position WHERE schema_name = '" + SCHEMA + "'");
        return Long.parseLong(position);
    }

    private void exists(final String table) throws SQLException {
        this.createdAt = appliedPosition(REFERENCE);
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(owner(SUBSCRIBER, table)).isNotNull());
    }

    private static String owner(final String database, final String table) throws SQLException {
        final String[] parts = table.split("\\.");
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "SELECT tableowner FROM pg_catalog.pg_tables"
                + " WHERE schemaname = '" + parts[0] + "' AND tablename = '" + parts[1] + "'");
    }
}
