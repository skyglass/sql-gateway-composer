package net.skycomposer.sgc.gateway.bdd.logapply.applybufferedwritesinbatches.bufferedbatchapplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import io.cucumber.java.After;
import io.cucumber.java.PendingException;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.bdd.BufferedWriteSteps;
import net.skycomposer.sgc.gateway.bdd.statementintake.passstatementsthroughunchanged.statementforwarder.StatementForwarderUseCaseAcceptanceTest;
import io.micrometer.core.instrument.MeterRegistry;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The glue of {@code buffered-batch-applier}: the teller's asynchronous deposits through the gateway, which the
 * leader applies to {@code rewind-bank} in batches with the gateway's apply login.
 */
public class BufferedBatchApplierUseCaseAcceptanceTest {
    private static final Duration APPLIED_WITHIN = Duration.ofSeconds(10);
    private static final int FIRST_DEPOSIT = 1_000;
    private static final String TRANSFERS = "transfers.transfer";

    private final BufferedBatchApplierUseCaseFixture fixture;
    private final StatementForwarderUseCaseAcceptanceTest forwarder;
    private final JdbcClient jdbc;
    private SQLException refusal;
    private long auditBefore;

    private final LoggedAsynchronousWrites log;
    private final MeterRegistry registry;
    private double unchangedBefore;

    private final org.springframework.core.env.Environment environment;
    private net.skycomposer.sgc.testsupport.CapturedLog warnings;
    private final List<java.util.Set<Integer>> applySessions = new java.util.ArrayList<>();

    BufferedBatchApplierUseCaseAcceptanceTest(final StatementForwarderUseCaseAcceptanceTest forwarder,
            final MeterRegistry registry, final JdbcClient jdbc, final LoggedAsynchronousWrites log,
            final org.springframework.core.env.Environment environment) {
        this.environment = environment;
        this.log = log;
        this.registry = registry;
        this.fixture = new BufferedBatchApplierUseCaseFixture(forwarder.teller(), registry);
        this.forwarder = forwarder;
        this.jdbc = jdbc;
    }

    @After(order = 2)
    public void closeTheSession() throws SQLException {
        this.fixture.close();
        if (this.warnings != null) {
            this.warnings.close();
        }
    }

    @Given("the DBA inserted the row {int} into {string} directly")
    public void theDbaInsertedTheRowDirectly(final int id, final String table) throws SQLException {
        BufferedBatchApplierUseCaseFixture.insertDirectly(id, table);
    }

    // [at -> scn~log-apply.buffered-batch-applier-records-a-write-that-changed-no-row~1]
    @When("the teller sends the asynchronous updates {string} and {string} of row {int} from amount {int} to {int}")
    public void theTellerSendsTwoUpdates(final String first, final String second, final int id, final int from,
            final int to) throws SQLException {
        this.unchangedBefore = unchangedWrites("transfers");
        for (final String key : List.of(first, second)) {
            this.fixture.send("/* sgc: async key='" + key + "' */ UPDATE " + TRANSFERS + " SET amount = "
                    + to + " WHERE id = " + id + " AND amount = " + from);
        }
    }

    @Then("the instance group's outcome of the key {string} shows {long} changed row(s)( once the gateway applied the log)")
    public void theOutcomeShows(final String key, final long rows) {
        await().atMost(APPLIED_WITHIN).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> assertThat(
                this.log.outcomes("rewind-bank", "transfers")).filteredOn(outcome -> outcome.idempotencyKey()
                        .equals(java.util.Optional.of(key))).singleElement().satisfies(outcome -> assertThat(
                                outcome.rowCounts()).containsExactly(rows)));
    }

    @Then("the metric {string} of schema {string} grew by {int}")
    public void theMetricGrew(final String metric, final String schema, final int growth) {
        assertThat(metric).isEqualTo("sgc.gateway.apply.unchanged-writes");
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(unchangedWrites(schema) - this.unchangedBefore)
                .isEqualTo(growth));
    }

    private double unchangedWrites(final String schema) {
        return this.registry.find("sgc.gateway.apply.unchanged-writes").tag("schema", schema).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    @Given("the applier stops before it applies")
    public void theApplierStops() {
        throw new PendingException("missing boundary: a gateway restart inside a scenario; BufferedWritesApplyOnceIT "
                + "(Slow) proves it on the instance group and PostgreSQL");
    }

    @When("the teller sends {int} asynchronous deposits through the gateway")
    public void theTellerSendsDeposits(final int count) throws SQLException {
        this.fixture.deposit(IntStream.range(FIRST_DEPOSIT, FIRST_DEPOSIT + count).boxed().toList());
    }

    @When("the teller sends asynchronous deposits {int}, {int}, and {int} through the gateway")
    public void theTellerSendsThreeDeposits(final int first, final int second, final int third)
            throws SQLException {
        this.fixture.deposit(List.of(first, second, third));
    }

    @When("the teller sends an asynchronous deposit through the gateway")
    public void theTellerSendsADeposit() throws SQLException {
        BufferedBatchApplierUseCaseFixture.recordWhoWrites(TRANSFERS);
        this.fixture.deposit(List.of(FIRST_DEPOSIT));
    }

    @When("the teller sends an asynchronous deposit through the gateway and the gateway restarts")
    public void theTellerSendsADepositAndTheGatewayRestarts() {
        throw new PendingException("missing boundary: a gateway restart inside a scenario; BufferedWritesApplyOnceIT "
                + "(Slow) proves it on the instance group and PostgreSQL");
    }

    @When("two instances take {int} asynchronous deposits each at the same time")
    public void twoInstancesTakeDeposits(final int each) {
        throw new PendingException("missing boundary: a second gateway instance inside a scenario, for " + each
                + " deposits each; BufferedWritesApplyOnceIT (Slow) proves it on three instance-group peers");
    }

    @Then("every deposit is in {string} once the gateway applied the log")
    public void everyDepositIsIn(final String table) {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> {
            int applied = 0;
            for (final var id : this.fixture.sent()) {
                applied += BufferedWriteSteps.rows(table, id) == 1 ? 1 : 0;
            }
            assertThat(applied).as("deposits in %s of %d sent", table, this.fixture.sent().size())
                    .isEqualTo(this.fixture.sent().size());
        });
    }

    @Then("{string} committed fewer than {int} transactions for them")
    public void theReferenceCommittedFewerTransactions(final String reference, final int transactions) {
        assertThat(reference).isEqualTo("rewind-bank");
        assertThat(this.fixture.batchesSinceSent()).isPositive().isLessThan(transactions);
    }

    @Then("the deposits were applied in the order of the log")
    public void theDepositsWereAppliedInTheOrderOfTheLog() throws SQLException {
        assertThat(BufferedBatchApplierUseCaseFixture.applyingTransactions("transfers.transfer", this.fixture.sent()))
                .isSorted();
    }

    @Then("the deposits {int} and {int} are in {string} once the gateway applied the log")
    public void theDepositsAreIn(final int first, final int second, final String table) {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(List.of(first, second))
                .allSatisfy(id -> assertThat(BufferedWriteSteps.rows(table, id)).isEqualTo(1)));
    }

    @Then("the deposit {int} is a dead letter with SQLSTATE {string}")
    public void theDepositIsADeadLetter(final int id, final String sqlState) {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(BufferedBatchApplierUseCaseFixture
                .deadLetterState(id)).contains(sqlState));
    }

    @Then("the teller's next statement in the session gets a notice of warning code {string} naming it")
    public void theNextStatementGetsANotice(final String code) {
        // the leader announces the dead letter through the instance group after its commit
        final List<String> notices = new ArrayList<>();
        await().atMost(APPLIED_WITHIN).pollInterval(Duration.ofMillis(100)).until(() -> {
            notices.addAll(this.fixture.noticesOfTheNextStatement());
            return !notices.isEmpty();
        });
        assertThat(notices).anySatisfy(notice -> assertThat(notice).contains(code));
    }

    @Given("the teller's asynchronous deposit {int} was applied to {string}")
    public void theDepositWasApplied(final int id, final String table) throws SQLException {
        this.fixture.deposit(List.of(id));
        await().atMost(APPLIED_WITHIN).until(() -> BufferedWriteSteps.rows(table, id) == 1);
    }

    @Given("the apply of every buffered schema is held")
    public void theApplyIsHeld() throws SQLException {
        // the apply creates its tables at its first batch, and the hold locks one of them
        theDepositWasApplied(37, "transfers.transfer");
        this.fixture.holdTheApply();
    }

    @Given("the teller sent the asynchronous deposits {int} and {int} through the gateway")
    public void theTellerSentTwoDeposits(final int first, final int second) throws SQLException {
        this.fixture.deposit(List.of(first, second));
    }

    @Given("the DBA added the table {string} and granted its writes to the teller only")
    public void theDbaAddedATableForTheTellerOnly(final String table) throws SQLException {
        BufferedBatchApplierUseCaseFixture.addTableForTheTellerOnly(table);
    }

    @Given("the gateway ended the registration of schema {string} after the DBA dropped it")
    public void theGatewayEndedTheRegistration(final String schema) throws SQLException {
        theDepositWasApplied(36, schema + ".transfer");
        theDbaDropsTheSchema(schema);
        theGatewayEndsTheRegistration(schema, "BUFFERED -> -", "gateway apply");
    }

    @Given("the DBA created the schema {string} again with its grants to the teller and the apply login")
    public void theDbaCreatedTheSchemaAgain(final String schema) throws SQLException {
        assertThat(schema).isEqualTo("transfers");
        this.forwarder.teller().createTransfers();
        SharedTestDatabase.applySetup("apply-login-grants", java.util.Map.of("SCHEMA", schema, "ROLE",
                TestProtocolConnector.APPLY_USER));
        final Duration minInterval = this.environment.getRequiredProperty(
                "sgc.gateway.authorization.snapshot-min-interval", Duration.class);
        await().pollDelay(minInterval.multipliedBy(2)).until(() -> true);
    }

    // [at -> scn~log-apply.buffered-batch-applier-ends-the-registration-of-a-dropped-schema~1]
    @When("the DBA drops the schema {string}")
    public void theDbaDropsTheSchema(final String schema) throws SQLException {
        SharedTestDatabase.dropSchemas(schema);
    }

    // [at -> scn~log-apply.buffered-batch-applier-dead-letters-what-is-unapplied-before-a-registration-ends~1]
    @When("the DBA drops the schema {string} and the apply resumes")
    public void theDbaDropsTheSchemaAndTheApplyResumes(final String schema) throws SQLException {
        theDbaDropsTheSchema(schema);
        this.fixture.resumeTheApply();
    }

    // [at -> scn~log-apply.buffered-batch-applier-keeps-the-registration-when-one-table-is-refused~1]
    @When("the teller sends the asynchronous fee {int} through the gateway")
    public void theTellerSendsAFee(final int id) throws SQLException {
        this.auditBefore = this.jdbc.sql("SELECT coalesce(max(id), 0) FROM sgc.sgc_gateway_schema_audit")
                .query(Long.class).single();
        this.fixture.sendAsynchronously("INSERT INTO transfers.fee (id, amount) VALUES (" + id + ", 1)");
    }

    // [at -> scn~log-apply.buffered-batch-applier-registers-a-dropped-schema-again-at-its-next-write~1]
    // [at -> scn~log-apply.buffered-batch-applier-warns-of-an-old-unapplied-entry~1]
    @When("the teller sends the asynchronous deposit {int} through the gateway")
    public void theTellerSendsTheDeposit(final int id) throws SQLException {
        this.fixture.deposit(List.of(id));
    }

    @Then("the gateway ends the registration of schema {string} with the audit row {string} by {string}")
    public void theGatewayEndsTheRegistration(final String schema, final String change, final String endedBy) {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> {
            assertThat(registrations(schema)).isZero();
            assertThat(audit(schema)).last().isEqualTo(change + " by " + endedBy);
        });
    }

    @Then("the teller's next asynchronous deposit {int} is refused with SQLSTATE {string}, as on a schema that was never registered")
    public void theNextDepositIsRefused(final int id, final String sqlState) {
        this.refusal = null;
        try {
            this.fixture.deposit(List.of(id));
        } catch (final SQLException refused) {
            this.refusal = refused;
        }
        assertThat((Throwable) this.refusal).isNotNull();
        assertThat(this.refusal.getSQLState()).isEqualTo(sqlState);
        assertThat(this.refusal.getMessage()).contains("E-SGC-98");
        assertThat(registrations("transfers")).isZero();
    }

    @Then("the deposits {int} and {int} are dead letters with SQLSTATE {string}")
    public void theDepositsAreDeadLetters(final int first, final int second, final String sqlState) {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(List.of(first, second)).allSatisfy(id ->
                assertThat(BufferedBatchApplierUseCaseFixture.deadLetterState(id)).contains(sqlState)));
    }

    @Then("the fee {int} is a dead letter with SQLSTATE {string}")
    public void theFeeIsADeadLetter(final int id, final String sqlState) {
        theDepositIsADeadLetter(id, sqlState);
    }

    @Then("schema {string} stays registered, without an audit row by {string}")
    public void theSchemaStaysRegistered(final String schema, final String endedBy) {
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(registrations(schema)).isOne();
            assertThat(this.jdbc.sql("SELECT count(*) FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema "
                    + "AND changed_by = :endedBy AND id > :before").param("schema", schema).param("endedBy", endedBy)
                    .param("before", this.auditBefore).query(Integer.class).single()).isZero();
        });
    }

    @Then("schema {string} is registered again with the audit row {string}")
    public void theSchemaIsRegisteredAgain(final String schema, final String change) {
        assertThat(registrations(schema)).isOne();
        assertThat(audit(schema)).last().satisfies(row -> assertThat(row).startsWith(change + " by "));
    }

    private int registrations(final String schema) {
        return this.jdbc.sql("SELECT count(*) FROM sgc.sgc_gateway_schema WHERE schema_name = :schema "
                + "AND mode = 'BUFFERED'").param("schema", schema).query(Integer.class).single();
    }

    private List<String> audit(final String schema) {
        return this.jdbc.sql("SELECT coalesce(mode_before, '-') || ' -> ' || coalesce(mode_after, '-') || ' by ' "
                + "|| changed_by FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema ORDER BY id")
                .param("schema", schema).query(String.class).list();
    }

    @Then("{string} saw it written by the apply login, without SET ROLE")
    public void theReferenceSawItWrittenByTheApplyLogin(final String reference) {
        assertThat(reference).isEqualTo("rewind-bank");
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(BufferedBatchApplierUseCaseFixture.writerOf(
                TRANSFERS, FIRST_DEPOSIT)).as("the acting role and the session's login").containsExactly(
                        TestProtocolConnector.APPLY_USER, TestProtocolConnector.APPLY_USER));
    }

    @Then("the deposit is in {string} once, after the gateway applied the log")
    public void theDepositIsInOnceAfterTheRestart(final String table) {
        throw new PendingException("missing boundary: a restart of the gateway inside a scenario (Slow), for "
                + table);
    }

    @Then("all {int} deposits are in {string} once the gateway applied the log, each once")
    public void allDepositsAreIn(final int count, final String table) {
        throw new PendingException("missing boundary: a second gateway instance inside a scenario (Slow), for "
                + count + " deposits in " + table);
    }

    @Given("the changed-row limit of the apply is {long}")
    public void theChangedRowLimitIs(final long limit) {
        assertThat(this.environment.getRequiredProperty("sgc.gateway.buffer.apply.max-changed-rows", Long.class))
                .isEqualTo(limit);
    }

    @Given("the DBA inserted the rows {int} to {int} into {string} directly")
    public void theDbaInsertedTheRows(final int first, final int last, final String table) throws SQLException {
        try (java.sql.Connection dba = SharedTestDatabase.asDba();
                java.sql.Statement insert = dba.createStatement()) {
            insert.execute("DELETE FROM " + table + " WHERE id BETWEEN " + first + " AND " + last);
            insert.execute("INSERT INTO " + table + " (id, amount) SELECT id, 10 FROM generate_series(" + first + ", "
                    + last + ") AS id");
        }
    }

    // [at -> scn~log-apply.buffered-batch-applier-refuses-a-transaction-over-the-changed-row-limit~1]
    @When("the teller sends an asynchronous deposit {int}, an update of the rows {int} to {int}, and a deposit {int} "
            + "through the gateway")
    public void theTellerSendsADepositAnUpdateAndADeposit(final int before, final int first, final int last,
            final int after) throws SQLException {
        this.fixture.deposit(List.of(before));
        this.fixture.sendAsynchronously("UPDATE " + TRANSFERS + " SET amount = 99 WHERE id BETWEEN " + first + " AND "
                + last);
        this.fixture.deposit(List.of(after));
    }

    @Then("the update is a dead letter with SQLSTATE {string} whose reason names the changed-row limit, and the rows "
            + "{int} to {int} are unchanged")
    public void theUpdateIsADeadLetter(final String sqlState, final int first, final int last) throws SQLException {
        await().atMost(APPLIED_WITHIN).untilAsserted(() -> assertThat(deadLetters("%BETWEEN " + first + " AND " + last
                + "%")).anySatisfy(letter -> assertThat(letter).startsWith(sqlState + " ").contains("E-PG-23")
                        .contains("max-changed-rows")));
        try (java.sql.Connection dba = SharedTestDatabase.asDba();
                java.sql.PreparedStatement changed = dba.prepareStatement("SELECT count(*) FROM " + TRANSFERS
                        + " WHERE id BETWEEN ? AND ? AND amount <> 10")) {
            changed.setInt(1, first);
            changed.setInt(2, last);
            try (java.sql.ResultSet result = changed.executeQuery()) {
                result.next();
                assertThat(result.getLong(1)).isZero();
            }
        }
    }

    /** @return each dead letter whose first write matches the pattern, as its SQLSTATE, a space, and its message */
    private static List<String> deadLetters(final String firstWrite) throws SQLException {
        try (java.sql.Connection dba = SharedTestDatabase.asDba();
                java.sql.PreparedStatement letters = dba.prepareStatement("SELECT sqlstate || ' ' || message FROM "
                        + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE writes -> 0 ->> 'sql' LIKE ?")) {
            letters.setString(1, firstWrite);
            final List<String> found = new ArrayList<>();
            try (java.sql.ResultSet result = letters.executeQuery()) {
                while (result.next()) {
                    found.add(result.getString(1));
                }
            }
            return found;
        }
    }

    @Given("the age limit of an unapplied entry is {int} second(s)")
    public void theAgeLimitIs(final int seconds) {
        this.warnings = net.skycomposer.sgc.testsupport.CapturedLog.of("net.skycomposer");
        assertThat(this.environment.getRequiredProperty("sgc.gateway.buffer.apply.unapplied-age-limit",
                Duration.class)).isEqualTo(Duration.ofSeconds(seconds));
    }

    @Then("the age of the oldest unapplied entry of schema {string} passes {int} second(s)")
    public void theAgePasses(final String schema, final int seconds) {
        await().atMost(APPLIED_WITHIN).until(() -> unappliedAge(schema) > seconds);
    }

    @Then("the gateway logs one warning {string} with a mitigation that names schema {string}")
    public void theGatewayLogsOneWarning(final String code, final String schema) {
        await().atMost(APPLIED_WITHIN).until(() -> ageWarnings(code, schema) == 1);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> ageWarnings(code, schema)
                == 1);
    }

    @Then("once the apply goes on and the deposit {int} is applied, the age of schema {string} is 0")
    public void theAgeIsZeroOnceApplied(final int id, final String schema) throws SQLException {
        this.fixture.resumeTheApply();
        await().atMost(APPLIED_WITHIN).until(() -> BufferedWriteSteps.rows(TRANSFERS, id) == 1);
        await().atMost(APPLIED_WITHIN).until(() -> unappliedAge(schema) == 0);
    }

    private double unappliedAge(final String schema) {
        return this.registry.find("sgc.buffer.apply.oldest-unapplied-age").tag("schema", schema).gauges().stream()
                .mapToDouble(io.micrometer.core.instrument.Gauge::value).max().orElse(-1);
    }

    private long ageWarnings(final String code, final String schema) {
        return this.warnings.messages().stream().filter(message -> message.startsWith(code + ":")
                && message.contains(schema) && message.contains("Check that")).count();
    }

    // [at -> scn~log-apply.buffered-batch-applier-keeps-its-session-for-the-leaders-term~1]
    @When("the teller sends the asynchronous deposits {int}, {int}, and {int} through the gateway, one apply run each")
    public void theTellerSendsOneDepositPerApplyRun(final int first, final int second, final int third)
            throws SQLException {
        for (final int id : List.of(first, second, third)) {
            this.fixture.deposit(List.of(id));
            await().atMost(APPLIED_WITHIN).until(() -> BufferedWriteSteps.rows(TRANSFERS, id) == 1);
            this.applySessions.add(applySessions());
        }
    }

    @Then("the apply used one session to {string} for the three runs")
    public void theApplyUsedOneSession(final String reference) {
        assertThat(reference).isEqualTo("rewind-bank");
        assertThat(this.applySessions).hasSize(3);
        assertThat(heldThroughout()).as("the apply login's sessions of each run: %s", this.applySessions)
                .isNotEmpty();
    }

    @Then("after the DBA ends that session, the apply opens a new one and applies the deposit {int}")
    public void afterTheSessionEndsTheApplyOpensANewOne(final int id) throws SQLException {
        final java.util.Set<Integer> held = heldThroughout();
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement()) {
            for (final int pid : held) {
                statement.execute("SELECT pg_terminate_backend(" + pid + ")");
            }
        }
        this.fixture.deposit(List.of(id));
        await().atMost(APPLIED_WITHIN).until(() -> BufferedWriteSteps.rows(TRANSFERS, id) == 1);
        assertThat(applySessions()).isNotEmpty().doesNotContainAnyElementsOf(held);
    }

    private java.util.Set<Integer> heldThroughout() {
        final java.util.Set<Integer> held = new java.util.TreeSet<>(this.applySessions.getFirst());
        this.applySessions.forEach(held::retainAll);
        return held;
    }

    /** @return the process IDs of the apply login's sessions to the reference database */
    private static java.util.Set<Integer> applySessions() throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(); PreparedStatement sessions = dba.prepareStatement(
                "SELECT pid FROM pg_stat_activity WHERE usename = ? AND datname = current_database()")) {
            sessions.setString(1, TestProtocolConnector.APPLY_USER);
            final java.util.Set<Integer> pids = new java.util.TreeSet<>();
            try (ResultSet found = sessions.executeQuery()) {
                while (found.next()) {
                    pids.add(found.getInt(1));
                }
            }
            return pids;
        }
    }
}
