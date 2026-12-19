package net.skycomposer.sgc.gateway.bdd.statementintake.runlongreadsasynchronously.longreadrunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Executor;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.util.unit.DataSize;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.TokenLogins;
import net.skycomposer.sgc.gateway.BackgroundWork;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.RecordingProviders;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.ProtocolSessions;
import net.skycomposer.sgc.gateway.intake.internal.adapter.websocket.OwnWebSocketInstance;
import net.skycomposer.sgc.identity.spi.AccessToken;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * The glue of {@code long-read-runner}: Rewind Bank's analyst submits long reads with the gateway's long-read runner on
 * the shared PostgreSQL, with a session of the analyst's own login, follows and fetches them through this instance or
 * another one, and cancels them; the instances share the table of long reads in the configuration database.
 */
public class LongReadRunnerUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String DEFAULT_READ = "SELECT id, amount FROM transfers.transfer ORDER BY id";
    private static final String SLEEPING_READ = "SELECT now() AS slept FROM pg_sleep(60)";

    private final ApplicationContext application;
    private final LongReadRunnerUseCase acceptance;
    private final JdbcClient configuration;
    private final LongReadDatabase database = new LongReadDatabase();
    private final List<Connection> connections = new ArrayList<>();
    private final List<Runnable> held = new ArrayList<>();
    private LongReadRunnerUseCase runner;
    private Session analyst;
    private GatewayAnswer answer;
    private GatewayAnswer second;
    private String queryId;
    private List<List<String>> rows;
    private Optional<LoginCredentials> kept;
    private SQLException synchronous;
    private OwnWebSocketInstance webSocket;
    private List<List<String>> statusThroughTheDriver;

    LongReadRunnerUseCaseAcceptanceTest(final ApplicationContext application, final LongReadRunnerUseCase runner,
            final JdbcClient configuration) {
        this.application = application;
        this.acceptance = runner;
        this.runner = runner;
        this.configuration = configuration;
    }

    @After
    public void cleanUp() throws SQLException {
        if (this.analyst == null && this.connections.isEmpty() && this.webSocket == null) {
            return;
        }
        for (final Connection connection : this.connections) {
            connection.close();
        }
        if (this.webSocket != null) {
            this.webSocket.close();
        }
        this.configuration.sql("SELECT query_id FROM sgc.sgc_long_read WHERE login IN (:logins) AND state IN "
                + "('SUBMITTED', 'RUNNING')").param("logins", List.of(LongReadDatabase.ANALYST,
                        LongReadDatabase.TELLER)).query(String.class).list()
                .forEach(running -> this.runner.cancel(new GatewayStatement.CancelQuery(running), this.analyst));
        this.configuration.sql("DELETE FROM sgc.sgc_long_read WHERE login IN (:logins)").param("logins",
                List.of(LongReadDatabase.ANALYST, LongReadDatabase.TELLER)).update();
        this.database.drop();
    }

    @Given("the DBA created role {string} with a password and granted it SELECT on {string}")
    public void theDbaCreatedTheRole(final String role, final String table) throws SQLException {
        assertThat(role).isEqualTo("analyst");
        assertThat(table).isEqualTo("transfers.transfer");
        this.database.create();
        this.analyst = session(LongReadDatabase.ANALYST);
    }

    @Given("the table {string} holds {int} rows")
    public void theTableHolds(final String table, final int rows) {
        this.database.fill(rows);
        assertThat(LongReadDatabase.asDba("SELECT count(*)::text FROM " + sql(table)))
                .containsExactly(List.of(Integer.toString(rows)));
    }

    // [at -> scn~statement-intake.long-read-runner-answers-a-submission-with-a-query-id-at-once~1]
    @When("the analyst submits {string} with the key {string}")
    public void theAnalystSubmitsWithTheKey(final String sql, final String key) throws SQLException {
        this.runner = runner("gw-1", settings -> settings, this.held::add);
        this.answer = submit(sql, key);
    }

    @Then("the answer is a query ID, given before the read ends")
    public void theAnswerIsAQueryId() {
        this.queryId = queryId(this.answer);
        assertThat(this.queryId).matches("[0-9a-f-]{36}");
        assertThat(this.held).hasSize(1);
    }

    @Then("the query's state is {string} or {string}")
    public void theQueryStateIsOneOf(final String first, final String second) {
        assertThat(status(this.runner).get(1)).isIn(first, second);
        this.held.forEach(Runnable::run);
        awaitState("completed");
    }

    @Given("the analyst submitted {string} and closed the connection")
    public void theAnalystSubmittedAndClosed(final String sql) throws SQLException {
        this.queryId = queryId(submit(sql, "report-1"));
        this.analyst.connection().close();
    }

    // [at -> scn~statement-intake.long-read-runner-reports-a-completed-read-with-its-row-count~1]
    @When("the analyst asks for the query's status on a new connection after the read ended")
    public void theAnalystAsksOnANewConnection() throws SQLException {
        this.analyst = session(LongReadDatabase.ANALYST);
        awaitState("completed");
    }

    @Then("the state is {string} with its start, its end, and {int} rows")
    public void theStateIs(final String state, final int rows) {
        final List<String> status = status(this.runner);
        assertThat(status.get(1)).isEqualTo(state);
        assertThat(Instant.parse(status.get(3))).isAfterOrEqualTo(Instant.parse(status.get(2)));
        assertThat(Instant.parse(status.get(4))).isAfterOrEqualTo(Instant.parse(status.get(3)));
        assertThat(status.get(5)).isEqualTo(Integer.toString(rows));
        assertThat(status.get(6)).isNull();
    }

    @Given("the analyst's read of {int} rows completed")
    public void theReadOfRowsCompleted(final int rows) throws SQLException {
        theAnalystsReadCompleted();
    }

    @Given("the analyst's read completed")
    public void theAnalystsReadCompleted() throws SQLException {
        this.queryId = queryId(submit(DEFAULT_READ, "report-" + System.nanoTime()));
        awaitState("completed");
    }

    // [at -> scn~statement-intake.long-read-runner-fetches-a-result-in-pages~1]
    @When("the analyst fetches the result with LIMIT {int} OFFSET {int}")
    public void theAnalystFetchesAPage(final int limit, final int offset) {
        this.rows = fetch(this.runner, offset, OptionalLong.of(limit));
    }

    @Then("the answer holds the rows {int} to {int} in the read's order")
    public void theAnswerHoldsTheRows(final int first, final int last) {
        assertThat(this.rows).hasSize(last - first + 1);
        assertThat(this.rows.getFirst()).containsExactly(Integer.toString(first), Integer.toString(first * 10));
        assertThat(this.rows.stream().map(row -> Integer.parseInt(row.getFirst())).toList()).isSorted();
        assertThat(this.rows.getLast().getFirst()).isEqualTo(Integer.toString(last));
    }

    @Then("the same page can be fetched again until the result expires")
    public void theSamePageAgain() {
        assertThat(fetch(this.runner, 800, OptionalLong.of(400))).isEqualTo(this.rows);
    }

    @Given("the analyst submitted a read through instance {string} and it completed")
    public void theAnalystSubmittedThroughAnInstance(final String instance) throws SQLException {
        this.runner = runner(instance, settings -> settings, this.application.getBean(BackgroundWork.class).executor());
        theAnalystsReadCompleted();
    }

    // [at -> scn~statement-intake.long-read-runner-fetches-through-another-instance~1]
    @When("the analyst fetches the result through instance {string}")
    public void theAnalystFetchesThroughAnotherInstance(final String instance) {
        this.rows = fetch(runner(instance, settings -> settings, this.held::add), 0, OptionalLong.empty());
    }

    @Then("the answer holds all {int} rows")
    public void theAnswerHoldsAllRows(final int rows) {
        assertThat(this.rows).hasSize(rows);
    }

    // [at -> scn~statement-intake.long-read-runner-refuses-another-login-the-result~1]
    @When("the teller asks for the query's status and fetches its result")
    public void theTellerAsks() throws SQLException {
        final Session teller = session(LongReadDatabase.TELLER);
        this.answer = this.runner.status(new GatewayStatement.ShowQueryStatus(this.queryId), teller);
        this.second = this.runner.result(new GatewayStatement.FetchQueryResult(this.queryId, 0,
                OptionalLong.empty()), teller);
    }

    @Then("both are refused with SQLSTATE {string} and a message that names nothing of the read")
    public void bothAreRefused(final String sqlState) {
        for (final GatewayAnswer refused : List.of(this.answer, this.second)) {
            assertThat(refused).isInstanceOfSatisfying(GatewayAnswer.Refused.class, refusal -> {
                assertThat(refusal.sqlState()).isEqualTo(sqlState);
                assertThat(refusal.message()).doesNotContain(this.queryId).doesNotContain("transfer");
            });
        }
    }

    @Given("the analyst may not read {string}")
    public void theAnalystMayNotRead(final String table) {
        assertThat(LongReadDatabase.asDba("SELECT has_table_privilege('" + LongReadDatabase.ANALYST + "', '"
                + table(table) + "', 'SELECT')::text")).containsExactly(List.of("false"));
    }

    // [at -> scn~statement-intake.long-read-runner-runs-the-read-with-the-clients-own-login~1]
    @When("the analyst submits {string}")
    public void theAnalystSubmits(final String sql) throws SQLException {
        this.answer = submit(sql, "read-" + System.nanoTime());
        if (this.answer instanceof GatewayAnswer.Rows) {
            this.queryId = queryId(this.answer);
        }
    }

    @Then("the query fails with the database's own refusal, SQLSTATE {string}")
    public void theQueryFailsWithTheDatabasesRefusal(final String sqlState) {
        awaitState("failed");
        final List<String> status = status(this.runner);
        assertThat(status.get(6)).isEqualTo(sqlState);
        assertThat(status.get(7)).contains("permission denied");
    }

    @Given("the analyst submitted a read with the key {string}")
    public void theAnalystSubmittedAReadWithTheKey(final String key) throws SQLException {
        this.queryId = queryId(submit(DEFAULT_READ, key));
    }

    // [at -> scn~statement-intake.long-read-runner-gives-a-resent-submission-the-same-query-id~1]
    @When("the analyst submits the same read with the key {string} again")
    public void theAnalystSubmitsAgain(final String key) throws SQLException {
        this.answer = submit(DEFAULT_READ, key);
    }

    @Then("the answer is the first submission's query ID, and the read runs once")
    public void theAnswerIsTheFirstQueryId() {
        assertThat(queryId(this.answer)).isEqualTo(this.queryId);
        assertThat(this.configuration.sql("SELECT count(*) FROM sgc.sgc_long_read WHERE login = :login")
                .param("login", LongReadDatabase.ANALYST).query(Long.class).single()).isEqualTo(1);
        awaitState("completed");
    }

    @Given("the analyst submitted {string}")
    public void theAnalystSubmitted(final String sql) throws SQLException {
        this.queryId = queryId(submit(sql, "sleep-" + System.nanoTime()));
        awaitState("running");
        awaitRunning(1);
    }

    // [at -> scn~statement-intake.long-read-runner-cancels-a-running-read~1]
    @When("the analyst cancels the query")
    public void theAnalystCancels() {
        this.answer = this.runner.cancel(new GatewayStatement.CancelQuery(this.queryId), this.analyst);
    }

    @Then("its state is {string}, and the database no longer runs it")
    public void itsStateIsAndTheDatabaseNoLongerRunsIt(final String state) {
        assertThat(((GatewayAnswer.Rows) this.answer).rows()).containsExactly(List.of(state));
        assertThat(status(this.runner).get(1)).isEqualTo(state);
        awaitRunning(0);
    }

    @Given("{string} is {string} and the analyst's read completed")
    public void aSettingAndACompletedRead(final String setting, final String value) throws SQLException {
        aSettingIs(setting, value);
        theAnalystsReadCompleted();
    }

    // [at -> scn~statement-intake.long-read-runner-expires-a-result-after-its-time-to-live~1]
    @When("{int} seconds have passed")
    public void secondsHavePassed(final int seconds) {
        final Instant until = Instant.now().plusSeconds(seconds);
        await().atMost(Duration.ofSeconds(seconds + 5L)).until(() -> Instant.now().isAfter(until));
        this.runner.expire();
    }

    @Then("the query's state is {string}, and its result table is gone")
    public void theQueryExpired(final String state) {
        assertThat(status(this.runner).get(1)).isEqualTo(state);
        assertThat(LongReadDatabase.asDba("SELECT to_regclass('" + TestProtocolConnector.RESULTS_SCHEMA + ".q_"
                + this.queryId.replace("-", "") + "')::text")).containsExactly(java.util.Collections.singletonList(null));
    }

    @Given("the analyst submitted {string} through instance {string}")
    public void theAnalystSubmittedThroughAnInstanceThatStops(final String sql, final String instance)
            throws SQLException {
        this.runner = runner(instance, settings -> new LongReadRunnerUseCase.Settings(settings.instance(),
                settings.maxRunningPerLogin(), settings.maxResultSize(), settings.statementTimeout(),
                settings.resultTimeToLive(), Duration.ofSeconds(1), settings.resultsSchema()), this.held::add);
        this.queryId = queryId(submit(sql, "stopped-" + System.nanoTime()));
    }

    // [at -> scn~statement-intake.long-read-runner-reports-a-read-of-a-stopped-instance-as-failed~1]
    @When("instance {string} stops and its lease ends")
    public void theInstanceStops(final String instance) {
        this.held.clear();
        final Instant ended = Instant.now().plusSeconds(2);
        await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(ended));
    }

    @Then("instance {string} reports the query {string} with a mitigation to submit it again")
    public void anotherInstanceReports(final String instance, final String state) {
        final LongReadRunnerUseCase other = runner(instance, settings -> settings, this.held::add);
        other.expire();
        final List<String> status = status(other);
        assertThat(status.get(1)).isEqualTo(state);
        assertThat(status.get(7)).startsWith("E-SGC-144").contains("Submit the read again");
    }

    @Given("{string} is {string}")
    public void aSettingIs(final String setting, final String value) {
        final String name = setting.substring("sgc.gateway.async-queries.".length());
        this.runner = runner("gw-1", settings -> new LongReadRunnerUseCase.Settings(settings.instance(),
                "max-running-per-client".equals(name) ? Integer.parseInt(value) : settings.maxRunningPerLogin(),
                "max-result-size".equals(name) ? DataSize.parse(value).toBytes() : settings.maxResultSize(),
                "statement-timeout".equals(name) ? Duration.parse("PT" + value.toUpperCase()) : settings.statementTimeout(),
                "result-ttl".equals(name) ? Duration.parse("PT" + value.toUpperCase()) : settings.resultTimeToLive(),
                settings.lease(), settings.resultsSchema()), this.application.getBean(BackgroundWork.class).executor());
    }

    // [at -> scn~statement-intake.long-read-runner-refuses-a-submission-over-a-limit~1]
    @When("the analyst submits a second read while the first runs")
    public void theAnalystSubmitsASecondRead() throws SQLException {
        theAnalystSubmitted(SLEEPING_READ);
        this.answer = submit(DEFAULT_READ, "second-" + System.nanoTime());
    }

    @When("the analyst submits a read whose result is larger")
    public void theAnalystSubmitsALargeRead() throws SQLException {
        theAnalystSubmits(DEFAULT_READ);
    }

    @Then("it is refused with SQLSTATE {string} and a mitigation that names {string}")
    public void itIsRefused(final String sqlState, final String named) {
        if (this.answer instanceof GatewayAnswer.Refused(final String refusedState, final String message)) {
            assertThat(refusedState).isEqualTo(sqlState);
            assertThat(message).contains(named);
            return;
        }
        awaitState("failed");
        final List<String> status = status(this.runner);
        assertThat(status.get(6)).isEqualTo(sqlState);
        assertThat(status.get(7)).contains(named);
    }

    @Given("the analyst's session ran {string}")
    public void theSessionRan(final String sql) throws SQLException {
        try (Statement statement = this.analyst.connection().createStatement()) {
            statement.execute(sql.replace("reporting", LongReadDatabase.REPORTING));
        }
    }

    // [at -> scn~statement-intake.long-read-runner-refuses-a-long-read-after-a-role-change~1]
    @When("the analyst submits a read, and runs {string} synchronously")
    public void theAnalystSubmitsAndRunsSynchronously(final String sql) throws SQLException {
        this.answer = submit(DEFAULT_READ, "role-" + System.nanoTime());
        try (Statement statement = this.analyst.connection().createStatement()) {
            statement.executeQuery(sql(sql)).close();
        } catch (final SQLException refused) {
            this.synchronous = refused;
        }
    }

    @Then("the submission is refused with SQLSTATE {string} and a mitigation to submit it without the role change")
    public void theSubmissionIsRefused(final String sqlState) {
        assertThat(this.answer).isInstanceOfSatisfying(GatewayAnswer.Refused.class, refused -> {
            assertThat(refused.sqlState()).isEqualTo(sqlState);
            assertThat(refused.message()).contains("RESET ROLE");
        });
    }

    @Then("the synchronous read is answered by the database as role {string} would be")
    public void theSynchronousReadIsTheDatabases(final String role) {
        assertThat(LongReadDatabase.asDba("SELECT has_table_privilege('" + LongReadDatabase.REPORTING + "', '"
                + LongReadDatabase.SCHEMA + ".transfer', 'SELECT')::text")).containsExactly(List.of("false"));
        assertThat((Throwable) this.synchronous).isNotNull();
        assertThat(this.synchronous.getSQLState()).isEqualTo("42501");
    }

    @Given("the analyst logged in with a password through PostgreSQL's protocol")
    public void theAnalystLoggedInWithARelayedPassword() {
        this.kept = Optional.empty();
    }

    @Given("the analyst logged in with a token that expires before the statement timeout ends it")
    public void theAnalystLoggedInWithAShortToken() {
        final String claims = "{\"sub\":\"analyst\",\"exp\":" + Instant.now().plusSeconds(600).getEpochSecond()
                + "}";
        this.kept = Optional.of(new LoginCredentials.Token(LongReadDatabase.ANALYST, AccessToken.of("header."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(StandardCharsets.UTF_8))
                + ".signature")));
    }

    // [at -> scn~statement-intake.long-read-runner-refuses-a-login-it-cannot-keep~1]
    @When("the analyst submits a read")
    public void theAnalystSubmitsARead() throws SQLException {
        this.answer = submit(DEFAULT_READ, "kept-" + System.nanoTime());
    }

    // [at -> scn~statement-intake.long-read-runner-serves-both-protocols~1]
    @When("the analyst logs in with a password through sgc-jdbc, submits a read of {int} rows, and follows and fetches it")
    public void theAnalystUsesTheDriver(final int rows) throws SQLException {
        this.webSocket = new OwnWebSocketInstance(this.application, new ProtocolSessionKeeperUseCase(
                new ProtocolSessions(10, Duration.ofSeconds(20)), Clock.systemUTC()),
                new OwnWebSocketInstance.Options(Set.of(), 1_048_576, this.application.getBean(TokenLogins.class),
                        new RecordingProviders(this.application.getBean(DatabaseProviderLoader.class))));
        final Connection driver = DriverManager.getConnection("jdbc:sgc://localhost:" + this.webSocket.port() + "/"
                + REFERENCE + "?sslrootcert=" + TestCertificateAuthority.shared().caCertificate(),
                this.database.login(LongReadDatabase.ANALYST));
        this.connections.add(driver);
        try (Statement statement = driver.createStatement()) {
            try (ResultSet submitted = statement.executeQuery("SELECT sgc.submit_query('" + sql(DEFAULT_READ)
                    + "', 'driver-1')")) {
                submitted.next();
                this.queryId = submitted.getString(1);
            }
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                try (ResultSet status = statement.executeQuery("SELECT * FROM sgc.query_status('" + this.queryId
                        + "')")) {
                    this.statusThroughTheDriver = LongReadDatabase.rows(status);
                }
                return "completed".equals(this.statusThroughTheDriver.getFirst().get(1));
            });
            try (ResultSet fetched = statement.executeQuery("SELECT * FROM sgc.query_result('" + this.queryId
                    + "')")) {
                this.rows = LongReadDatabase.rows(fetched);
            }
        }
    }

    @Then("the status and all {int} rows come back as through PostgreSQL's own driver")
    public void theRowsComeBackAsThroughPostgresqlsDriver(final int rows) throws SQLException {
        assertThat(this.statusThroughTheDriver.getFirst().get(5)).isEqualTo(Integer.toString(rows));
        try (Connection direct = this.database.directly(LongReadDatabase.ANALYST);
                Statement statement = direct.createStatement();
                ResultSet expected = statement.executeQuery(sql(DEFAULT_READ))) {
            assertThat(this.rows).hasSize(rows).isEqualTo(LongReadDatabase.rows(expected));
        }
    }

    private GatewayAnswer submit(final String sql, final String key) throws SQLException {
        if (this.analyst == null || this.analyst.connection().isClosed()) {
            this.analyst = session(LongReadDatabase.ANALYST);
        }
        final Session submitting = this.kept == null ? this.analyst
                : new Session(this.analyst.connection(), this.kept);
        return this.runner.submit(new GatewayStatement.SubmitQuery(sql(sql), key),
                new ClientSession(REFERENCE, LongReadDatabase.SCHEMA), submitting);
    }

    private List<String> status(final LongReadRunnerUseCase from) {
        final GatewayAnswer status = from.status(new GatewayStatement.ShowQueryStatus(this.queryId), this.analyst);
        assertThat(status).isInstanceOf(GatewayAnswer.Rows.class);
        return ((GatewayAnswer.Rows) status).rows().getFirst();
    }

    private List<List<String>> fetch(final LongReadRunnerUseCase from, final long offset, final OptionalLong limit) {
        final GatewayAnswer fetched = from.result(new GatewayStatement.FetchQueryResult(this.queryId, offset, limit),
                this.analyst);
        assertThat(fetched).isInstanceOf(GatewayAnswer.Rows.class);
        return ((GatewayAnswer.Rows) fetched).rows();
    }

    private void awaitState(final String state) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100))
                .until(() -> state.equals(status(this.runner).get(1)));
    }

    private static void awaitRunning(final int statements) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(() -> Integer.parseInt(
                LongReadDatabase.asDba("SELECT count(*)::text FROM pg_stat_activity WHERE usename = '"
                        + LongReadDatabase.ANALYST + "' AND state = 'active' AND query LIKE '%pg_sleep%'")
                        .getFirst().getFirst()) == statements);
    }

    private LongReadRunnerUseCase runner(final String instance,
            final java.util.function.UnaryOperator<LongReadRunnerUseCase.Settings> changed, final Executor threads) {
        return new LongReadRunnerUseCase(this.application.getBean(LongReads.class),
                this.application.getBean(LongReadDatabases.class), this.application.getBean(LongReadMetrics.class),
                changed.apply(new LongReadRunnerUseCase.Settings(
                        instance, 4, DataSize.ofGigabytes(1).toBytes(), Duration.ofHours(1), Duration.ofHours(1),
                        Duration.ofSeconds(10), TestProtocolConnector.RESULTS_SCHEMA)), threads, Clock.systemUTC());
    }

    private Session session(final String role) throws SQLException {
        final Connection connection = this.database.directly(role);
        this.connections.add(connection);
        return new Session(connection, Optional.of(new LoginCredentials.Password(role,
                DatabasePassword.of(this.database.password().toCharArray()))));
    }

    private static String queryId(final GatewayAnswer answer) {
        assertThat(answer).isInstanceOf(GatewayAnswer.Rows.class);
        return ((GatewayAnswer.Rows) answer).rows().getFirst().getFirst();
    }

    private static String sql(final String sql) {
        return sql.replace("transfers.transfer", LongReadDatabase.SCHEMA + ".transfer")
                .replace("transfers.account", LongReadDatabase.VAULT + ".account");
    }

    private static String table(final String table) {
        return sql(table);
    }

    /**
     * The client's own session, a connection of its login directly to PostgreSQL, as the protocols give it to the
     * gateway: the database answers its role and reads, and the gateway keeps its login.
     *
     * @param connection the client's connection
     * @param kept       the login the gateway keeps, empty for a password login it only relayed
     */
    private record Session(Connection connection, Optional<LoginCredentials> kept) implements ClientSessionAccess {
        @Override
        public ClientSessionFacts facts(final Set<String> schemas) {
            try (Statement statement = this.connection.createStatement();
                    ResultSet role = statement.executeQuery("SELECT current_user")) {
                role.next();
                return new ClientSessionFacts(role.getString(1), false, Set.of());
            } catch (final SQLException exception) {
                throw new IllegalStateException(exception);
            }
        }

        @Override
        public boolean roleChanged() {
            final List<List<String>> users;
            try {
                users = rows("SELECT session_user::text, current_user::text");
            } catch (final ProviderException exception) {
                throw new IllegalStateException(exception);
            }
            return !users.getFirst().get(0).equals(users.getFirst().get(1));
        }

        @Override
        public Optional<LoginCredentials> keptLogin() {
            return this.kept;
        }

        @Override
        public List<List<String>> rows(final String sql) throws ProviderException {
            try (Statement statement = this.connection.createStatement();
                    ResultSet rows = statement.executeQuery(sql)) {
                return LongReadDatabase.rows(rows);
            } catch (final SQLException refused) {
                throw new ProviderException(refused.getSQLState(), refused.getMessage(), refused);
            }
        }
    }
}
