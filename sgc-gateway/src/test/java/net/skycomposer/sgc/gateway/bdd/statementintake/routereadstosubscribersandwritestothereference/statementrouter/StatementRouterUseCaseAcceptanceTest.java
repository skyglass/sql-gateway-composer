package net.skycomposer.sgc.gateway.bdd.statementintake.routereadstosubscribersandwritestothereference.statementrouter;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;

import org.awaitility.Awaitility;
import org.springframework.context.ApplicationContext;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.access.RecordingLog;
import net.skycomposer.sgc.gateway.access.ScenarioLoginTimer;
import net.skycomposer.sgc.gateway.access.StandInIdentityProvider;
import net.skycomposer.sgc.gateway.access.application.service.TokenLoginAdmitterUseCase;
import net.skycomposer.sgc.gateway.access.domain.PasswordLogins;
import net.skycomposer.sgc.gateway.bdd.statementintake.RecordingProviders;
import net.skycomposer.sgc.gateway.bdd.statementintake.StandInTokenLogins;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter.ExclusiveWriteSubmitterUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.StatementRouterUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ProtocolSessions;
import net.skycomposer.sgc.gateway.intake.internal.adapter.websocket.OwnWebSocketInstance;
import net.skycomposer.sgc.jdbc.RoutedResult;
import net.skycomposer.sgc.testsupport.CapturedLog;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * The glue of {@code statement-router}: the teller reads the exclusive replicable virtual schema {@code bank} on
 * {@code rewind-bank} and {@code rewind-bank-copy} through {@code sgc-jdbc} on a WebSocket instance of the scenario's
 * own, and each read names the database that answered it ({@code current_database()}) and its read boundary. A token
 * login goes through a stand-in realm, and a stand-in of the database's token validation opens it with the teller's
 * password, as the shared PostgreSQL takes no tokens; the real token login is {@code PostgresqlProviderCompatibilityIT}'s.
 */
public class StatementRouterUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String TELLER = "teller";
    private static final String READ = "SELECT current_database(), count(*), max(amount) FROM bank.transfers";
    private static final Duration AT_ONCE = Duration.ofSeconds(15);

    private final ApplicationContext application;
    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private final ScenarioLoginTimer timer = new ScenarioLoginTimer(Instant.now());
    private final StandInIdentityProvider realm = new StandInIdentityProvider(this.timer::now);
    private final List<Connection> locks = new ArrayList<>();
    private RecordingProviders providers;
    private OwnWebSocketInstance instance;
    /** The second gateway instance of a scenario with two, which the driver reconnects to. */
    private OwnWebSocketInstance other;
    private boolean twoInstances;
    private Connection connection;
    private CapturedLog log;
    private String database;
    private long newest;
    /** The position of the last transfer both databases applied. */
    private long last;
    /** The database the scenario restored from a backup, which the cleanup brings back to the last transfer. */
    private String restored;
    private OptionalLong boundary = OptionalLong.empty();
    private SQLException refusal;
    private long waited;

    StatementRouterUseCaseAcceptanceTest(final ApplicationContext application,
            final ReplicatedWritePinnerUseCaseAcceptanceTest pinner) {
        this.application = application;
        this.pinner = pinner;
    }

    @After(order = 20_000)
    public void closeEverything() throws SQLException {
        for (final Connection lock : this.locks) {
            lock.rollback();
            lock.close();
        }
        if (this.restored != null) {
            ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(this.restored, "RESET ROLE",
                    "UPDATE " + TestProtocolConnector.APPLY_USER + ".apply_position SET position = " + this.last
                            + " WHERE schema_name = 'bank'");
        }
        if (this.connection != null) {
            this.connection.close();
        }
        if (this.instance != null) {
            this.instance.close();
        }
        if (this.other != null) {
            this.other.close();
        }
        if (this.log != null) {
            this.log.close();
        }
    }

    @Given("the teller is logged in to the gateway through sgc-jdbc with a token")
    public void tellerLogsInWithAToken() throws SQLException {
        logIn(true, "");
    }

    @Given("the teller is logged in to the gateway through sgc-jdbc with a token and {string} {int}")
    public void tellerLogsInWithATokenAndAnOption(final String option, final int value) throws SQLException {
        logIn(true, option + "=" + value);
    }

    @Given("the teller is logged in to the gateway through sgc-jdbc with a password")
    public void tellerLogsInWithAPassword() throws SQLException {
        logIn(false, "");
    }

    @Given("both databases applied the teller's three transfers")
    public void bothDatabasesAppliedThree() throws SQLException {
        transfers(3);
    }

    /**
     * The teller writes transfers, each with its position in the schema's log as its amount, until both databases
     * applied them all.
     */
    private void transfers(final int count) throws SQLException {
        for (int written = 0; written < count; written++) {
            final long next = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE) + 1;
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer answer = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), " + next
                            + ", now())");
            assertThat((Throwable) answer.error()).isNull();
            assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE)).isEqualTo(next);
        }
        this.last = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        Awaitility.await().atMost(AT_ONCE).until(
                () -> ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER) == this.last);
    }

    @Given("{string} applies nothing more for now")
    public void appliesNothingMore(final String database) throws SQLException {
        hold(database);
    }

    @Given("the DBA revoked the teller's SELECT on {string} of {string}")
    public void theDbaRevoked(final String table, final String database) throws SQLException {
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "REVOKE SELECT ON " + table + " FROM " + TELLER);
        this.log = CapturedLog.of(StatementRouterUseCase.class.getName());
    }

    @Given("the teller's last read named the read boundary of the last of {int} transfers")
    public void theLastReadNamed(final int count) throws SQLException {
        transfers(count);
        read();
        assertThat(this.boundary).hasValue(this.last);
    }

    @Given("the DBA restored {string} to its backup from before the last transfer, before the apply catches it up")
    public void theDbaRestoredBeforeTheLast(final String database) throws SQLException {
        restore(database, 1);
    }

    @Given("the DBA restored {string} to its backup from before the last {int} transfers, before the apply catches it up")
    public void theDbaRestoredBeforeTheLastOnes(final String database, final int count) throws SQLException {
        restore(database, count);
    }

    /**
     * The DBA restores a database to a backup from before the last transfers, rows and applied position, and keeps its
     * apply from catching up while the scenario reads.
     */
    private void restore(final String database, final int count) throws SQLException {
        final long position = this.last - count;
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                "DELETE FROM bank.transfers WHERE amount > " + position, "RESET ROLE",
                "UPDATE " + TestProtocolConnector.APPLY_USER + ".apply_position SET position = " + position
                        + " WHERE schema_name = 'bank'");
        hold(database);
        this.restored = database;
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database)).isEqualTo(position);
    }

    @Given("the apply of both databases is held after an asynchronous transfer")
    public void theApplyIsHeld() throws SQLException {
        hold(REFERENCE);
        hold(SUBSCRIBER);
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                "/* sgc: async */ INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 99, "
                        + "now())");
        assertThat((Throwable) written.error()).isNull();
    }

    @Given("{string} ends the teller's next read before its first row")
    public void endsTheNextRead(final String database) {
        this.providers.failNextStatementOn(database);
        this.log = CapturedLog.of(StatementRouterUseCase.class.getName());
    }

    // [at -> scn~statement-intake.statement-router-sends-a-read-to-a-caught-up-subscriber~1]
    // [at -> scn~statement-intake.statement-router-reads-from-a-caught-up-subscriber-of-an-exclusive-schema~1]
    // [at -> scn~statement-intake.statement-router-reads-a-password-session-from-a-caught-up-subscriber~1]
    // [at -> scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-refuses-the-role~1]
    // [at -> scn~statement-intake.statement-router-takes-a-restored-database-for-what-it-holds~1]
    // [at -> scn~statement-intake.statement-router-never-reads-behind-the-sessions-last-read~1]
    // [at -> scn~statement-intake.statement-router-refuses-a-read-past-its-wait-for-the-accepted-lag~1]
    // [at -> scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-fails-before-the-first-row~1]
    @When("the teller reads the transfers outside a transaction")
    public void tellerReads() throws SQLException {
        final long start = System.nanoTime();
        try {
            read();
        } catch (final SQLException refused) {
            this.refusal = refused;
        }
        this.waited = System.nanoTime() - start;
    }

    // [at -> scn~statement-intake.statement-router-reads-its-own-write~1]
    @When("the teller writes a transfer through sgc-jdbc and reads the transfers")
    public void tellerWritesAndReads() throws SQLException {
        final long next = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE) + 1;
        try (Statement statement = this.connection.createStatement()) {
            assertThat(statement.executeUpdate("INSERT INTO bank.transfers (id, amount, booked_at) VALUES "
                    + "(gen_random_uuid(), " + next + ", now())")).isEqualTo(1);
        }
        read();
    }

    // [at -> scn~statement-intake.statement-router-sends-writes-and-transactions-to-the-reference~1]
    @When("the teller reads the transfers inside an explicit transaction")
    public void tellerReadsInATransaction() throws SQLException {
        this.connection.setAutoCommit(false);
        read();
        this.connection.commit();
    }

    // [at -> scn~statement-intake.statement-router-keeps-the-reads-of-postgresqls-own-driver-on-the-reference~1]
    @When("the teller reads the transfers through PostgreSQL's own driver")
    public void tellerReadsThroughPostgresqlsDriver() {
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer read = this.pinner.run(TELLER,
                "SELECT current_database() AS answering FROM bank.transfers LIMIT 1");
        assertThat((Throwable) read.error()).isNull();
        this.database = read.rows().getFirst().get("answering");
    }

    @Then("the read runs on {string}")
    public void theReadRunsOn(final String expected) {
        assertThat((Throwable) this.refusal).isNull();
        assertThat(this.database).isEqualTo(databaseOf(expected));
    }

    @Then("the read runs on {string} and includes the new transfer")
    public void theReadRunsOnAndIncludesIt(final String expected) throws SQLException {
        theReadRunsOn(expected);
        assertThat(this.newest).isEqualTo(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE));
    }

    @Then("its answer names the read boundary of the last transfer")
    public void itsAnswerNamesTheLastTransfer() {
        assertThat(this.boundary).hasValue(this.last);
    }

    @Then("its answer names the read boundary of the new transfer")
    public void itsAnswerNamesTheNewTransfer() throws SQLException {
        assertThat(this.boundary).hasValue(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE));
        assertThat(this.boundary).hasValue(this.last + 1);
    }

    @Then("the gateway logs one warning {string} with a mitigation that names {string} and the teller's role")
    public void theGatewayLogsOneWarning(final String code, final String database) {
        assertThat(this.log.messages()).filteredOn(message -> message.contains(code)).singleElement()
                .satisfies(message -> assertThat(message).contains(database, TELLER, "Grant"));
    }

    @Then("the read is refused with SQLSTATE {string} and the error code {string} after {string}")
    public void theReadIsRefused(final String sqlState, final String code, final String setting) {
        assertThat((Throwable) this.refusal).isNotNull();
        assertThat(this.refusal.getSQLState()).isEqualTo(sqlState);
        assertThat(this.refusal.getMessage()).contains(code);
        assertThat(Duration.ofNanos(this.waited)).isGreaterThanOrEqualTo(
                this.application.getEnvironment().getRequiredProperty(setting, Duration.class));
    }

    @Given("the teller is logged in to the gateway through sgc-jdbc with a token, on two gateway instances")
    public void tellerLogsInWithATokenOnTwoInstances() throws SQLException {
        this.twoInstances = true;
        logIn(true, "");
    }

    // [at -> scn~statement-intake.statement-router-keeps-the-read-floor-across-a-reconnect~1]
    @When("the teller's gateway instance stops and the teller reads the transfers through the other one")
    public void theInstanceStopsAndTheTellerReadsAgain() throws SQLException {
        this.instance.drain().orTimeout(AT_ONCE.toSeconds(), java.util.concurrent.TimeUnit.SECONDS).join();
        final Connection client = this.connection;
        Awaitility.await().atMost(AT_ONCE).until(() -> !client.isValid(1));
        read();
    }

    private OwnWebSocketInstance newInstance() {
        return new OwnWebSocketInstance(this.application, new ProtocolSessionKeeperUseCase(
                new ProtocolSessions(10, Duration.ofSeconds(20)), java.time.Clock.systemUTC()),
                new OwnWebSocketInstance.Options(Set.of(), 1_048_576, new StandInTokenLogins(
                        new TokenLoginAdmitterUseCase(this.realm, this.realm, PasswordLogins.POSTGRESQL, this.timer,
                                new RecordingLog(new ArrayList<>()))), this.providers));
    }

    /** @return the teller's session of sgc-jdbc, once the teller logged in */
    public Connection tellerConnection() {
        return this.connection;
    }

    private void logIn(final boolean token, final String options) throws SQLException {
        this.providers = new RecordingProviders(this.application.getBean(DatabaseProviderLoader.class));
        final Properties login = new Properties();
        login.setProperty("user", TELLER);
        if (token) {
            this.providers.openTokensWithPassword(TELLER, this.pinner.tellerPassword());
            login.setProperty("accessToken", this.realm.accessToken("bank-app",
                    Set.of(StandInIdentityProvider.DATABASE_SCOPE)));
        } else {
            login.setProperty("password", this.pinner.tellerPassword());
        }
        this.instance = newInstance();
        if (this.twoInstances) {
            this.other = newInstance();
        }
        this.connection = DriverManager.getConnection("jdbc:sgc://localhost:" + this.instance.port()
                + (this.other == null ? "" : ",localhost:" + this.other.port()) + "/"
                + REFERENCE + "?sslrootcert=" + TestCertificateAuthority.shared().caCertificate()
                + (token ? "&login=token" : "") + (options.isEmpty() ? "" : "&" + options), login);
    }

    private void read() throws SQLException {
        try (Statement statement = this.connection.createStatement(); ResultSet rows = statement.executeQuery(READ)) {
            assertThat(rows.next()).isTrue();
            this.database = rows.getString(1);
            this.newest = rows.getLong(3);
            this.boundary = rows.unwrap(RoutedResult.class).readBoundary();
        }
    }

    /** The DBA's session locks the table against writes, so the database's apply waits, while reads still run. */
    private void hold(final String database) throws SQLException {
        final Connection lock = ReplicatedWritePinnerUseCaseAcceptanceTest.ownerSession(database);
        lock.setAutoCommit(false);
        try (Statement statement = lock.createStatement()) {
            statement.execute("LOCK TABLE bank.transfers IN EXCLUSIVE MODE");
        }
        this.locks.add(lock);
    }

    private static String databaseOf(final String reference) {
        return SUBSCRIBER.equals(reference) ? TestProtocolConnector.SUBSCRIBER_DATABASE
                : SharedTestDatabase.container().getDatabaseName();
    }
}
