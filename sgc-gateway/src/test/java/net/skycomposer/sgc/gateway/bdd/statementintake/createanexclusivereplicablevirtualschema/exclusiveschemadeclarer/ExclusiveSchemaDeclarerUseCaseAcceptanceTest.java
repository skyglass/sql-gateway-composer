package net.skycomposer.sgc.gateway.bdd.statementintake.createanexclusivereplicablevirtualschema.exclusiveschemadeclarer;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.TellerDatabase;
import net.skycomposer.sgc.gateway.intake.application.service.ProtocolSessionKeeperUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ProtocolSessions;
import net.skycomposer.sgc.gateway.intake.internal.adapter.protocol.OwnProtocolInstance;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The glue of {@code exclusive-schema-declarer}: Dana, the shared container's DBA and no superuser, declares the
 * schema {@code bank} through the gateway on reference {@code rewind-bank} and its subscriber {@code rewind-bank-copy},
 * a database of its own on the shared container; the DBA's setup is the user guide's.
 */
public class ExclusiveSchemaDeclarerUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String SCHEMA = "bank";
    private static final String OWNER = "bank_owner";
    private static final String DANA = "Dana";

    private final JdbcClient jdbc;
    private final ApplicationContext application;
    private final TellerDatabase teller = new TellerDatabase();
    private boolean prepared;
    private boolean closedSubscriber;
    private OwnProtocolInstance second;
    private Answer answer;
    private final List<Answer> together = new ArrayList<>();
    private Health readiness;

    ExclusiveSchemaDeclarerUseCaseAcceptanceTest(final JdbcClient jdbc, final ApplicationContext application) {
        this.jdbc = jdbc;
        this.application = application;
    }

    @After
    public void removeTheSchemaAndItsDeclaration() throws SQLException {
        if (this.second != null) {
            this.second.close();
        }
        if (this.closedSubscriber) {
            asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS true");
        }
        if (!this.prepared) {
            return;
        }
        this.jdbc.sql("DELETE FROM sgc.sgc_gateway_schema WHERE schema_name = :schema").param("schema", SCHEMA)
                .update();
        this.jdbc.sql("DELETE FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema").param("schema", SCHEMA)
                .update();
        dropTheSchema();
        this.teller.dropAll();
    }

    @Given("the DBA created the apply login of reference {string} and of its subscriber {string}")
    public void theDbaCreatedTheApplyLogins(final String reference, final String subscriber) {
        assertThat(List.of(reference, subscriber)).containsExactly(REFERENCE, SUBSCRIBER);
        assertThat(this.application.getEnvironment().getProperty("sgc.gateway.references." + subscriber
                + ".apply-user")).isEqualTo(TestProtocolConnector.APPLY_USER);
    }

    @Given("on both databases the DBA created the empty schema {string}, owned by role {string}, whose only member with its privileges is the database's apply login, and granted {string} SELECT on it")
    public void theDbaCreatedTheSchema(final String schema, final String owner, final String reader)
            throws SQLException {
        assertThat(List.of(schema, owner, reader)).containsExactly(SCHEMA, OWNER, TellerDatabase.ROLE);
        this.prepared = true;
        dropTheSchema();
        this.teller.createRole();
        SharedTestDatabase.applySetup("exclusive-schema-owner", Map.of("OWNER", OWNER, "APPLY_ROLE",
                TestProtocolConnector.APPLY_USER, "DBA", SharedTestDatabase.DBA));
        final Map<String, String> values = Map.of("SCHEMA", SCHEMA, "OWNER", OWNER, "DBA", SharedTestDatabase.DBA,
                "READER", TellerDatabase.ROLE);
        SharedTestDatabase.applySetup("exclusive-schema", values);
        SharedTestDatabase.applySetup(TestProtocolConnector.SUBSCRIBER_DATABASE, "exclusive-schema", values);
        SharedTestDatabase.applySetup("exclusive-schema-declarer", Map.of("OWNER", OWNER, "DBA",
                SharedTestDatabase.DBA));
    }

    @Given("Dana, the DBA, is a member of {string} without its privileges, and is logged in through the gateway on database {string}")
    public void danaIsAMember(final String owner, final String database) throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement();
                ResultSet member = statement.executeQuery("SELECT pg_has_role('" + owner + "', 'MEMBER'), "
                        + "bool_or(m.set_option OR m.inherit_option) FROM pg_auth_members m "
                        + "WHERE m.roleid = '" + owner + "'::regrole AND m.member = current_user::regrole")) {
            assertThat(member.next()).isTrue();
            assertThat(List.of(member.getBoolean(1), member.getBoolean(2))).as("member, with its own privileges")
                    .containsExactly(true, false);
        }
        try (Connection session = login(DANA, TestProtocolConnector.jdbcUrl(database, ""))) {
            assertThat(session.isValid(5)).isTrue();
        }
    }

    @Given("the DBA dropped schema {string} on {string}")
    public void theDbaDroppedTheSchema(final String schema, final String database) throws SQLException {
        SharedTestDatabase.dropSchemasIn(databaseOf(database), schema);
    }

    @Given("{string} is logged in through the gateway")
    public void isLoggedIn(final String role) throws SQLException {
        try (Connection session = login(role, TestProtocolConnector.jdbcUrl(REFERENCE, ""))) {
            assertThat(session.isValid(5)).isTrue();
        }
    }

    @Given("schema {string} on {string} holds table {string}")
    public void theSchemaHoldsATable(final String schema, final String database, final String table)
            throws SQLException {
        createTable(database, schema + "." + table);
    }

    @Given("the DBA granted {string} CREATE on schema {string} on {string}")
    public void theDbaGrantedCreate(final String role, final String schema, final String database)
            throws SQLException {
        SharedTestDatabase.applySetup(databaseOf(database), "exclusive-schema-grant", Map.of("OWNER", OWNER, "DBA",
                SharedTestDatabase.DBA, "PRIVILEGES", "CREATE", "OBJECTS", "SCHEMA " + schema, "ROLE", role));
    }

    @Given("{string} may SET ROLE {string} on {string}")
    public void mayTakeTheOwnerRole(final String role, final String owner, final String database)
            throws SQLException {
        SharedTestDatabase.applySetup(databaseOf(database), "exclusive-schema-member", Map.of("OWNER", owner, "ROLE",
                role, "SET", "TRUE"));
    }

    @Given("database {string} does not answer")
    public void theDatabaseDoesNotAnswer(final String database) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        this.closedSubscriber = true;
        asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS false");
    }

    @Given("a second gateway instance serves the same reference")
    public void aSecondInstance() {
        this.second = new OwnProtocolInstance(this.application, new ProtocolSessionKeeperUseCase(
                new ProtocolSessions(100, Duration.ofSeconds(10)), Clock.systemUTC()));
    }

    @Given("schema {string} is declared exclusive replicable on {string} and {string}")
    public void theSchemaIsDeclared(final String schema, final String reference, final String subscriber) {
        this.answer = run(DANA, false, "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA " + schema
                + " USING POSTGRESQL AT \"" + reference + "\", \"" + subscriber + "\"");
        assertThat((Throwable) this.answer.error).isNull();
    }

    @Given("database {string} has no publication for schema {string}")
    public void theDatabaseHasNoPublication(final String database, final String schema) throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(databaseOf(database)); Statement statement = dba.createStatement();
                ResultSet found = statement.executeQuery("SELECT count(*) FROM pg_publication WHERE pubname = '"
                        + schema + "'")) {
            assertThat(found.next()).isTrue();
            assertThat(found.getInt(1)).isZero();
        }
    }

    // [at -> scn~statement-intake.exclusive-schema-declarer-declares-an-empty-schema-on-every-database~1]
    // [at -> scn~statement-intake.exclusive-schema-declarer-refuses-a-schema-it-may-not-declare~1]
    // [at -> scn~statement-intake.exclusive-schema-declarer-refuses-what-it-cannot-replicate-exclusively~1]
    // [at -> scn~statement-intake.exclusive-schema-declarer-refuses-a-statement-it-cannot-take~1]
    // [at -> scn~statement-intake.exclusive-schema-declarer-warns-of-a-capture-problem~1]
    // [at -> scn~statement-intake.exclusive-schema-declarer-ends-a-declaration~1]
    @When("{word} runs {string}")
    public void runs(final String who, final String sql) {
        this.answer = run(who, false, sql);
    }

    // [at -> scn~statement-intake.exclusive-schema-declarer-refuses-a-declaration-inside-a-transaction~1]
    @When("{word} runs {string} inside a transaction")
    public void runsInsideATransaction(final String who, final String sql) {
        this.answer = run(who, true, sql);
    }

    // [at -> scn~statement-intake.exclusive-schema-declarer-declares-a-schema-once~1]
    @When("{word} runs {string} through both instances at the same moment")
    public void runsThroughBothInstances(final String who, final String sql) {
        final CountDownLatch start = new CountDownLatch(1);
        final List<CompletableFuture<Answer>> runs = List.of(
                CompletableFuture.supplyAsync(() -> awaitAndRun(start, who,
                        TestProtocolConnector.jdbcUrl(REFERENCE, ""), sql)),
                CompletableFuture.supplyAsync(() -> awaitAndRun(start, who,
                        TestProtocolConnector.jdbcUrl(this.second.port(), REFERENCE, ""), sql)));
        start.countDown();
        runs.forEach(run -> this.together.add(run.join()));
    }

    // [at -> scn~statement-intake.exclusive-schema-declarer-routes-statements-into-a-declared-schema~1]
    // [at -> scn~statement-intake.exclusive-write-submitter-runs-a-structure-change-as-the-owner-role~1]
    @When("{word} runs {string} through the gateway")
    public void runsThroughTheGateway(final String who, final String sql) {
        this.answer = run(who, false, sql);
    }

    // [at -> scn~statement-intake.exclusive-write-submitter-creates-an-unqualified-table-in-the-sessions-schema~1]
    @When("{word} runs {string} through the gateway with the search path {string}")
    public void runsThroughTheGatewayWithTheSearchPath(final String who, final String sql, final String searchPath) {
        this.answer = run(who, TestProtocolConnector.jdbcUrl(REFERENCE, "&currentSchema=" + searchPath), false, sql);
    }

    /** @return the refusal of the last statement run through the gateway; {@code null} when it was answered */
    public SQLException refusal() {
        return this.answer.error;
    }

    @Then("the structure change is answered, and table {string} exists on {string} and {string}")
    public void theStructureChangeIsAnswered(final String table, final String reference, final String subscriber) {
        assertThat((Throwable) this.answer.error).isNull();
        final String[] name = table.split("\\.");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .pollInterval(java.time.Duration.ofMillis(100)).untilAsserted(() -> {
                    for (final String database : List.of(reference, subscriber)) {
                        try (Connection dba = SharedTestDatabase.asDba(databaseOf(database));
                                Statement statement = dba.createStatement();
                                ResultSet found = statement.executeQuery("SELECT count(*) FROM pg_catalog.pg_tables"
                                        + " WHERE schemaname = '" + name[0] + "' AND tablename = '" + name[1] + "'")) {
                            assertThat(found.next()).isTrue();
                            assertThat(found.getInt(1)).as(database).isEqualTo(1);
                        }
                    }
                });
    }

    // [at -> scn~statement-intake.exclusive-schema-declarer-marks-a-database-deviating-when-another-login-may-write~1]
    @When("the DBA grants {string} UPDATE on a table of schema {string} on {string}")
    public void theDbaGrantsUpdate(final String role, final String schema, final String database)
            throws SQLException {
        createTable(database, schema + ".accounts");
        SharedTestDatabase.applySetup(databaseOf(database), "exclusive-schema-grant", Map.of("OWNER", OWNER, "DBA",
                SharedTestDatabase.DBA, "PRIVILEGES", "UPDATE", "OBJECTS", "ALL TABLES IN SCHEMA " + schema, "ROLE",
                role));
    }

    @When("the readiness checks the declarations")
    public void theReadinessChecks() {
        this.readiness = this.application.getBean("exclusiveSchemasHealthIndicator", HealthIndicator.class).health();
    }

    @Then("the statement completes")
    public void theStatementCompletes() {
        assertThat((Throwable) this.answer.error).isNull();
    }

    @Then("{string} lists schema {string} with mode {string} and databases {string}")
    public void listsTheSchemaWithItsMode(final String show, final String schema, final String mode,
            final String databases) {
        final Map<String, String> row = listed(show, schema);
        assertThat(row).containsEntry("mode", mode).containsEntry("databases", databases)
                .containsEntry("reference", REFERENCE).containsEntry("declared_by", SharedTestDatabase.DBA);
    }

    @Then("{string} lists schema {string} with databases {string}")
    public void listsTheSchema(final String show, final String schema, final String databases) {
        assertThat(listed(show, schema)).containsEntry("databases", databases);
    }

    @Then("the declaration records the empty structure version, with an audit row that names Dana")
    public void theDeclarationRecordsTheEmptyStructure() {
        assertThat(this.jdbc.sql("SELECT structure_version FROM sgc.sgc_gateway_schema WHERE schema_name = :schema")
                .param("schema", SCHEMA).query(Long.class).single()).isZero();
        assertThat(this.jdbc.sql("SELECT changed_by || ' ' || mode_after FROM sgc.sgc_gateway_schema_audit "
                + "WHERE schema_name = :schema").param("schema", SCHEMA).query(String.class).list())
                .containsExactly(SharedTestDatabase.DBA + " EXCLUSIVE_REPLICABLE");
    }

    @Then("the statement is refused with SQLSTATE {string} and error code {string}, whose mitigation names the DBA's step")
    public void theStatementIsRefusedWithTheDbasStep(final String sqlState, final String code) {
        theStatementIsRefused(sqlState, code);
        assertThat(this.answer.error.getMessage()).contains("Ask the DBA");
    }

    @Then("the statement is refused with SQLSTATE {string} and error code {string}, naming database {string}")
    public void theStatementIsRefusedNamingTheDatabase(final String sqlState, final String code,
            final String database) {
        theStatementIsRefused(sqlState, code);
        assertThat(this.answer.error.getMessage()).contains("'" + database + "'");
    }

    @Then("the statement is refused with SQLSTATE {string} and error code {string}")
    public void theStatementIsRefused(final String sqlState, final String code) {
        assertThat((Throwable) this.answer.error).isNotNull();
        assertThat(this.answer.error.getSQLState()).isEqualTo(sqlState);
        assertThat(this.answer.error.getMessage()).contains(code + ":");
    }

    @Then("exactly one statement completes")
    public void exactlyOneCompletes() {
        assertThat(this.together).filteredOn(run -> run.error == null).hasSize(1);
    }

    @Then("the other is refused with SQLSTATE {string} and error code {string}")
    public void theOtherIsRefused(final String sqlState, final String code) {
        assertThat(this.together).filteredOn(run -> run.error != null).singleElement().satisfies(run -> {
            assertThat(run.error.getSQLState()).isEqualTo(sqlState);
            assertThat(run.error.getMessage()).contains(code + ":");
        });
    }

    @Then("schema {string} has one declaration and one audit row")
    public void theSchemaHasOneDeclaration(final String schema) {
        assertThat(this.jdbc.sql("SELECT count(*) FROM sgc.sgc_gateway_schema WHERE schema_name = :schema")
                .param("schema", schema).query(Integer.class).single()).isOne();
        assertThat(this.jdbc.sql("SELECT count(*) FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema")
                .param("schema", schema).query(Integer.class).single()).isOne();
    }

    @Then("the statement is refused with error code {string}, naming the route {string} and the issue {string}")
    public void theWriteIsRefused(final String code, final String route, final String issue) {
        assertThat((Throwable) this.answer.error).isNotNull();
        assertThat(this.answer.error.getMessage()).contains(code + ":").contains(route).contains(issue);
    }

    @Then("the read passes to {string} and answers as PostgreSQL does")
    public void theReadPasses(final String database) throws SQLException {
        assertThat(database).isEqualTo(REFERENCE);
        try (Connection direct = this.teller.directly(); Statement statement = direct.createStatement()) {
            statement.execute(this.answer.sql);
        } catch (final SQLException direct) {
            assertThat((Throwable) this.answer.error).isNotNull();
            assertThat(this.answer.error.getSQLState()).isEqualTo(direct.getSQLState());
            return;
        }
        assertThat((Throwable) this.answer.error).isNull();
    }

    @Then("the gateway's readiness is down, naming schema {string} on {string} with error code {string}")
    public void theReadinessIsDown(final String schema, final String database, final String code) {
        assertThat(this.readiness.getStatus()).isEqualTo(Status.DOWN);
        assertThat(String.valueOf(this.readiness.getDetails().get("databases"))).contains(code + ":")
                .contains("'" + schema + "'").contains("'" + database + "'");
    }

    @Then("the statement completes with warning {string}, which names database {string} and error code {string}")
    public void theStatementCompletesWithAWarning(final String warning, final String database, final String code) {
        theStatementCompletes();
        assertThat(this.answer.warnings).anySatisfy(notice -> assertThat(notice).contains(warning + ":")
                .contains("'" + database + "'").contains(code + ":"));
    }

    @Then("{string} no longer lists schema {string}, and an audit row names Dana")
    public void noLongerListsTheSchema(final String show, final String schema) {
        final Answer listing = run(DANA, false, show);
        assertThat(listing.rows).noneMatch(row -> schema.equals(row.get("schema")));
        assertThat(this.jdbc.sql("SELECT changed_by || ' ' || mode_before FROM sgc.sgc_gateway_schema_audit "
                + "WHERE schema_name = :schema AND mode_after IS NULL").param("schema", schema).query(String.class)
                .list()).containsExactly(SharedTestDatabase.DBA + " EXCLUSIVE_REPLICABLE");
    }

    @Then("schema {string} still exists on both databases")
    public void theSchemaStillExists(final String schema) throws SQLException {
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            try (Connection dba = SharedTestDatabase.asDba(databaseOf(database));
                    Statement statement = dba.createStatement();
                    ResultSet found = statement.executeQuery("SELECT count(*) FROM pg_namespace WHERE nspname = '"
                            + schema + "'")) {
                assertThat(found.next()).isTrue();
                assertThat(found.getInt(1)).as(database).isOne();
            }
        }
    }

    private Map<String, String> listed(final String show, final String schema) {
        final Answer listing = run(DANA, false, show);
        assertThat((Throwable) listing.error).isNull();
        return listing.rows.stream().filter(row -> schema.equals(row.get("schema"))).findFirst().orElseThrow(
                () -> new AssertionError(schema + " is not listed: " + listing.rows));
    }

    private Answer run(final String who, final boolean inTransaction, final String sql) {
        return run(who, TestProtocolConnector.jdbcUrl(REFERENCE, ""), inTransaction, sql);
    }

    // [at -> scn~statement-intake.exclusive-write-submitter-creates-an-unqualified-table-after-set-config-sets-the-search-path~1]
    @When("{word} sets the search path {string} with set_config and runs {string} through the gateway")
    public void setsTheSearchPathWithSetConfigAndRuns(final String who, final String searchPath, final String sql)
            throws SQLException {
        try (Connection session = login(who, TestProtocolConnector.jdbcUrl(REFERENCE, ""));
                java.sql.PreparedStatement path = session.prepareStatement(
                        "SELECT set_config('search_path', ?, false)")) {
            path.setString(1, searchPath);
            path.executeQuery().close();
            this.answer = new Answer(sql);
            try (Statement statement = session.createStatement()) {
                statement.execute(sql);
            } catch (final SQLException exception) {
                this.answer.error = exception;
            }
        }
    }

    private Answer awaitAndRun(final CountDownLatch start, final String who, final String url, final String sql) {
        try {
            start.await();
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
        return run(who, url, false, sql);
    }

    private Answer run(final String who, final String url, final boolean inTransaction, final String sql) {
        final Answer ran = new Answer(sql);
        try (Connection session = login(who, url); Statement statement = session.createStatement()) {
            session.setAutoCommit(!inTransaction);
            if (statement.execute(sql)) {
                try (ResultSet result = statement.getResultSet()) {
                    while (result.next()) {
                        final Map<String, String> row = new java.util.HashMap<>();
                        for (int column = 1; column <= result.getMetaData().getColumnCount(); column++) {
                            row.put(result.getMetaData().getColumnName(column), result.getString(column));
                        }
                        ran.rows.add(row);
                    }
                }
            }
            for (SQLWarning warning = statement.getWarnings(); warning != null; warning = warning.getNextWarning()) {
                ran.warnings.add(warning.getMessage());
            }
            if (inTransaction) {
                session.rollback();
            }
        } catch (final SQLException exception) {
            ran.error = exception;
        }
        return ran;
    }

    private Connection login(final String who, final String url) throws SQLException {
        final Properties login = new Properties();
        if (DANA.equals(who)) {
            login.setProperty("user", SharedTestDatabase.DBA);
            login.setProperty("password", SharedTestDatabase.container().getPassword());
        } else {
            login.setProperty("user", who);
            login.setProperty("password", this.teller.password());
        }
        return DriverManager.getConnection(url, login);
    }

    /** The apply login creates a table as the owner role, as the gateway's apply does. */
    private static void createTable(final String database, final String table) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        final Properties login = new Properties();
        login.setProperty("user", TestProtocolConnector.APPLY_USER);
        login.setProperty("password", TestProtocolConnector.APPLY_PASSWORD);
        try (Connection apply = DriverManager.getConnection("jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + databaseOf(database), login);
                Statement statement = apply.createStatement()) {
            statement.execute("SET ROLE " + OWNER);
            statement.execute("CREATE TABLE " + table + " (id integer PRIMARY KEY)");
        }
    }

    private static String databaseOf(final String reference) {
        return SUBSCRIBER.equals(reference) ? TestProtocolConnector.SUBSCRIBER_DATABASE
                : SharedTestDatabase.container().getDatabaseName();
    }

    private static void dropTheSchema() throws SQLException {
        SharedTestDatabase.dropSchemas(SCHEMA);
        SharedTestDatabase.dropSchemasIn(TestProtocolConnector.SUBSCRIBER_DATABASE, SCHEMA);
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement()) {
            statement.execute("DROP ROLE IF EXISTS " + OWNER);
        }
    }

    private static void asSuperuser(final String sql) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        try (Connection superuser = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword()); Statement statement = superuser.createStatement()) {
            statement.execute(sql);
        }
    }

    /** The answer of one statement through the gateway. */
    private static final class Answer {
        private final String sql;
        private final List<Map<String, String>> rows = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        private SQLException error;

        Answer(final String sql) {
            this.sql = sql;
        }
    }
}
