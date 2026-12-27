package net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.springframework.context.ApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.TellerDatabase;
import net.skycomposer.sgc.testsupport.CapturedLog;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The glue of {@code replicated-write-pinner}: Dana, the shared container's DBA, declares the schema {@code bank} on
 * reference {@code rewind-bank} and its subscriber {@code rewind-bank-copy} by the user guide; the teller writes it
 * through the gateway as a member, without its privileges, of {@code bank_writer}.
 */
public class ReplicatedWritePinnerUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String SCHEMA = "bank";
    private static final String OWNER = "bank_owner";
    private static final String WRITER = "bank_writer";
    private static final String TABLE = "bank.transfers";
    private static final String REFUSED = "sgc.intake.refused";
    private static final String PIN_REFUSALS =
            "net.skycomposer.sgc.gateway.intake.internal.adapter.micrometer.MicrometerPinRefusals";

    private final ApplicationContext application;
    private final TellerDatabase teller = new TellerDatabase();
    private CapturedLog log;
    private boolean prepared;
    private double refusedBefore;
    private final Map<String, Double> refusedBeforeByRule = new HashMap<>();
    private Answer answer;

    ReplicatedWritePinnerUseCaseAcceptanceTest(final ApplicationContext application) {
        this.application = application;
    }

    @After
    public void removeTheSchemaAndItsDeclaration() throws SQLException {
        if (this.log != null) {
            this.log.close();
        }
        if (!this.prepared) {
            return;
        }
        final org.springframework.jdbc.core.simple.JdbcClient jdbc = this.application
                .getBean(org.springframework.jdbc.core.simple.JdbcClient.class);
        jdbc.sql("DELETE FROM sgc.sgc_gateway_schema WHERE schema_name = :schema").param("schema", SCHEMA).update();
        jdbc.sql("DELETE FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema").param("schema", SCHEMA)
                .update();
        dropTheSchema();
        this.teller.dropAll();
    }

    @Given("Dana declared the empty schema {string} exclusive replicable on {string} and {string}, as the user guide shows")
    public void danaDeclaredTheSchema(final String schema, final String reference, final String subscriber)
            throws SQLException {
        assertThat(List.of(schema, reference, subscriber)).containsExactly(SCHEMA, REFERENCE, SUBSCRIBER);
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
        final Answer declared = run(SharedTestDatabase.DBA, "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA " + SCHEMA
                + " USING POSTGRESQL AT \"" + REFERENCE + "\", \"" + SUBSCRIBER + "\"");
        assertThat((Throwable) declared.error).isNull();
    }

    @Given("on both databases table {string} has the columns {string}, and sequence {string} exists")
    public void theTableAndTheSequenceExist(final String table, final String columns, final String sequence)
            throws SQLException {
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            asOwner(database, "CREATE TABLE " + table + " (" + columns + ")", "CREATE SEQUENCE " + sequence);
        }
    }

    @Given("on both databases role {string} holds INSERT, UPDATE, and SELECT on {string}, and teller is its member without its privileges")
    public void theWriterRoleHoldsTheWrites(final String writer, final String table) throws SQLException {
        assertThat(List.of(writer, table)).containsExactly(WRITER, TABLE);
        SharedTestDatabase.applySetup("exclusive-schema-writer", Map.of("WRITER", WRITER, "ROLE",
                TellerDatabase.ROLE));
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            SharedTestDatabase.applySetup(databaseOf(database), "exclusive-schema-grant", Map.of("OWNER", OWNER,
                    "DBA", SharedTestDatabase.DBA, "PRIVILEGES", "INSERT, UPDATE, SELECT", "OBJECTS", "TABLE " + TABLE,
                    "ROLE", WRITER));
        }
    }

    @Given("teller is logged in through the gateway on database {string}")
    public void tellerIsLoggedIn(final String database) throws SQLException {
        try (Connection session = this.teller.throughTheGateway(database, "")) {
            assertThat(session.isValid(5)).isTrue();
        }
    }

    @Given("auditor, who is no member of {string}, is logged in through the gateway on database {string}")
    public void auditorIsLoggedIn(final String writer, final String database) throws SQLException {
        this.teller.createLoginRole("auditor");
        try (Connection session = this.teller.throughTheGateway("auditor", database, "")) {
            assertThat(session.isValid(5)).isTrue();
        }
    }

    // [at -> scn~statement-intake.replicated-write-pinner-previews-the-pinned-values-of-a-write~1]
    // [at -> scn~statement-intake.replicated-write-pinner-gives-every-clock-of-a-transaction-one-instant~1]
    // [at -> scn~statement-intake.replicated-write-pinner-pins-the-sessions-values-and-settings~1]
    // [at -> scn~statement-intake.replicated-write-pinner-refuses-what-it-cannot-keep-the-same~1]
    // [at -> scn~statement-intake.replicated-write-pinner-keeps-a-pinnable-write-the-same-on-every-database~1]
    // [at -> scn~statement-intake.replicated-write-pinner-refuses-a-preview-the-write-would-not-pass~1]
    // [at -> scn~statement-intake.exclusive-write-submitter-answers-a-write-from-its-outcome~1]
    // [at -> scn~statement-intake.exclusive-write-submitter-answers-an-asynchronous-write-once-logged~1]
    // [at -> scn~statement-intake.exclusive-write-submitter-refuses-a-write-whose-outcome-is-not-known-yet~1]
    // [at -> scn~statement-intake.exclusive-write-submitter-refuses-a-write-when-object-storage-is-unreachable~1]
    @When("{word} writes {string}")
    public void writes(final String who, final String sql) {
        this.refusedBefore = refusedCount(null);
        this.application.getBean(MeterRegistry.class).find(REFUSED).counters().forEach(counter -> this.refusedBeforeByRule
                .put(counter.getId().getTag("check"), counter.count()));
        if (this.log == null) {
            this.log = CapturedLog.of(PIN_REFUSALS);
        }
        this.answer = run(who, sql);
    }

    @Then("the preview answers route {string}, no refusal, the rewritten statement {string}, and the pinned values {string}")
    public void thePreviewAnswers(final String route, final String rewritten, final String pinned) {
        final Map<String, String> row = previewRow();
        assertThat(row).containsEntry("route", route).containsEntry("refusal", null)
                .containsEntry("rewritten_statement", rewritten).containsEntry("pinned_values", pinned);
    }

    @Then("nothing was run on either database and no refusal was counted")
    public void nothingWasRunAndNothingCounted() throws SQLException {
        nothingWasRun();
        assertThat(refusedCount(null)).isEqualTo(this.refusedBefore);
    }

    @Then("nothing was run on either database")
    public void nothingWasRun() throws SQLException {
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(asOwner(database, "SELECT count(*) FROM " + TABLE)).as(database).isEqualTo("0");
        }
    }

    @Then("the rewritten statement uses the slot {string} for both clock functions, and the pinned values are {string}")
    public void bothClocksShareOneSlot(final String slot, final String pinned) {
        final Map<String, String> row = previewRow();
        assertThat(row.get("rewritten_statement").split(java.util.regex.Pattern.quote(slot), -1)).hasSize(3);
        assertThat(row).containsEntry("pinned_values", pinned);
    }

    @Then("the pinned values are {string}")
    public void thePinnedValuesAre(final String pinned) {
        assertThat(previewRow()).containsEntry("pinned_values", pinned);
    }

    @Then("the preview lists the session's settings {string}, {string}, and {string} with teller's values")
    public void thePreviewListsTheSettings(final String timeZone, final String dateStyle, final String intervalStyle)
            throws SQLException {
        final String listed = previewRow().get("session_settings");
        try (Connection session = this.teller.throughTheGateway(REFERENCE, "");
                Statement statement = session.createStatement()) {
            for (final String setting : List.of(timeZone, dateStyle, intervalStyle)) {
                try (ResultSet value = statement.executeQuery("SELECT current_setting('" + setting + "')")) {
                    assertThat(value.next()).isTrue();
                    assertThat(listed).contains(setting + "=" + value.getString(1));
                }
            }
        }
    }

    @Then("the statement is refused with SQLSTATE {string} and error code {string}, whose mitigation names what to write instead")
    public void theWriteIsRefusedWithWhatToWrite(final String sqlState, final String code) {
        refused(sqlState, code);
        assertThat(this.answer.error.getMessage()).contains("instead");
    }

    @Then("the statement is refused with SQLSTATE {string} and error code {string}, whose mitigation asks the DBA for the membership")
    public void theWriteIsRefusedWithTheDbasStep(final String sqlState, final String code) {
        refused(sqlState, code);
        assertThat(this.answer.error.getMessage()).contains("Ask the DBA").contains("member");
    }

    @Then("the refusal is counted with the rule {string} and logged with the gateway's version")
    public void theRefusalIsCountedAndLogged(final String rule) {
        assertThat(refusedCount(rule) - this.refusedBeforeByRule.getOrDefault(rule, 0.0)).isEqualTo(1.0);
        assertThat(this.log.messages()).anySatisfy(message -> assertThat(message).contains("rule " + rule)
                .contains("gateway version"));
    }

    @Then("teller is answered with {int} changed row")
    public void tellerIsAnswered(final int rows) {
        assertThat((Throwable) this.answer.error).isNull();
        assertThat(this.answer.updateCount).isEqualTo(rows);
    }

    @Then("{string} and {string} hold the same row, with the same id, booked_at, and booked_by {string}")
    public void bothHoldTheSameRow(final String reference, final String subscriber, final String bookedBy) {
        assertThat(List.of(reference, subscriber)).containsExactly(REFERENCE, SUBSCRIBER);
        final String row = "SELECT id || ' ' || booked_at || ' ' || booked_by FROM " + TABLE;
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .pollInterval(java.time.Duration.ofMillis(100)).untilAsserted(() -> {
                    final String onReference = asOwner(REFERENCE, row);
                    assertThat(onReference).isNotNull().endsWith(" " + bookedBy);
                    assertThat(asOwner(SUBSCRIBER, row)).isEqualTo(onReference);
                });
    }

    @Then("{word}'s write {string} is refused the same way")
    public void theWriteIsRefusedTheSameWay(final String who, final String sql) {
        final Answer preview = this.answer;
        final Answer written = run(who, sql);
        assertThat((Throwable) written.error).isNotNull();
        assertThat(written.error.getSQLState()).isEqualTo(preview.error.getSQLState());
        assertThat(written.error.getMessage()).isEqualTo(preview.error.getMessage());
    }

    private void refused(final String sqlState, final String code) {
        assertThat((Throwable) this.answer.error).isNotNull();
        assertThat(this.answer.error.getSQLState()).isEqualTo(sqlState);
        assertThat(this.answer.error.getMessage()).contains(code + ":");
    }

    private Map<String, String> previewRow() {
        assertThat((Throwable) this.answer.error).isNull();
        assertThat(this.answer.rows).hasSize(1);
        return this.answer.rows.getFirst();
    }

    /** @return the count of the refusals of one rule, or of all when the rule is {@code null} */
    private double refusedCount(final String rule) {
        final MeterRegistry registry = this.application.getBean(MeterRegistry.class);
        return (rule == null ? registry.find(REFUSED).counters() : registry.find(REFUSED).tag("check", rule).counters())
                .stream().mapToDouble(Counter::count).sum();
    }

    /**
     * Runs one statement through the gateway.
     *
     * @param who the login, the DBA's or the teller's
     * @param sql the statement
     * @return its answer
     */
    public Answer run(final String who, final String sql) {
        final Answer ran = new Answer();
        try (Connection session = login(who); Statement statement = session.createStatement()) {
            if (!statement.execute(sql)) {
                ran.updateCount = statement.getUpdateCount();
                ran.warning = statement.getWarnings();
            } else {
                try (ResultSet result = statement.getResultSet()) {
                    while (result.next()) {
                        final Map<String, String> row = new HashMap<>();
                        for (int column = 1; column <= result.getMetaData().getColumnCount(); column++) {
                            row.put(result.getMetaData().getColumnName(column), result.getString(column));
                        }
                        ran.rows.add(row);
                    }
                }
            }
        } catch (final SQLException exception) {
            ran.error = exception;
        }
        return ran;
    }

    /**
     * @param database the reference or the subscriber
     * @return a session of the database's apply login, straight to PostgreSQL, as the schema's owner role
     */
    public static Connection ownerSession(final String database) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        final Properties login = new Properties();
        login.setProperty("user", TestProtocolConnector.APPLY_USER);
        login.setProperty("password", TestProtocolConnector.APPLY_PASSWORD);
        final Connection apply = DriverManager.getConnection("jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + databaseOf(database), login);
        try (Statement statement = apply.createStatement()) {
            statement.execute("SET ROLE " + OWNER);
        } catch (final SQLException exception) {
            apply.close();
            throw exception;
        }
        return apply;
    }

    /** @return the teller's password, which its token's stand-in logs in with */
    public String tellerPassword() {
        return this.teller.password();
    }

    /**
     * Creates a login role with the scenario's password, which holds nothing.
     *
     * @param role the role
     */
    public void createLoginRole(final String role) {
        this.teller.createLoginRole(role);
    }

    /** @param role a login role the scenario created, which is dropped */
    public void dropRole(final String role) {
        this.teller.dropRole(role);
    }

    /**
     * @param who  the role that logs in
     * @param port the port of a gateway instance of the scenario's own
     * @return the role's connection through that instance, on the reference
     * @throws SQLException if the gateway or the database refuses the login
     */
    public Connection login(final String who, final int port) throws SQLException {
        return this.teller.throughTheGateway(who, port, REFERENCE);
    }

    /**
     * @param who the login, the DBA's or the teller's
     * @return a session through the gateway on the reference
     */
    public Connection login(final String who) throws SQLException {
        if (SharedTestDatabase.DBA.equals(who)) {
            final Properties login = new Properties();
            login.setProperty("user", SharedTestDatabase.DBA);
            login.setProperty("password", SharedTestDatabase.container().getPassword());
            return DriverManager.getConnection(TestProtocolConnector.jdbcUrl(REFERENCE, ""), login);
        }
        return this.teller.throughTheGateway(who, REFERENCE, "");
    }

    /**
     * Runs statements as the schema's owner, through the database's apply login, as the gateway's apply does.
     *
     * @return the first value of the last statement's answer, if it answers rows
     */
    public static String asOwner(final String database, final String... statements) throws SQLException {
        String value = null;
        try (Connection apply = ownerSession(database); Statement statement = apply.createStatement()) {
            for (final String sql : statements) {
                if (statement.execute(sql)) {
                    try (ResultSet rows = statement.getResultSet()) {
                        value = rows.next() ? rows.getString(1) : null;
                    }
                }
            }
        }
        return value;
    }

    private static String databaseOf(final String reference) {
        return SUBSCRIBER.equals(reference) ? TestProtocolConnector.SUBSCRIBER_DATABASE
                : SharedTestDatabase.container().getDatabaseName();
    }

    private static void dropTheSchema() throws SQLException {
        SharedTestDatabase.dropSchemas(SCHEMA);
        SharedTestDatabase.dropSchemasIn(TestProtocolConnector.SUBSCRIBER_DATABASE, SCHEMA);
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement()) {
            statement.execute("DROP ROLE IF EXISTS " + WRITER);
            statement.execute("DROP ROLE IF EXISTS " + OWNER);
        }
    }

    /** @return the answer of the last statement the teller or the DBA wrote */
    public Answer answer() {
        return this.answer;
    }

    /** The answer of one statement through the gateway. */
    public static final class Answer {
        private final List<Map<String, String>> rows = new ArrayList<>();
        private SQLException error;
        private int updateCount = -1;
        private java.sql.SQLWarning warning;

        /** @return the refusal; {@code null} when it was answered */
        public SQLException error() {
            return this.error;
        }

        /** @return the rows the statement changed; -1 when it answered rows */
        public int updateCount() {
            return this.updateCount;
        }

        /** @return the rows the statement answered */
        public List<Map<String, String>> rows() {
            return this.rows;
        }

        /** @return the first warning of the answer; {@code null} for none */
        public java.sql.SQLWarning warning() {
            return this.warning;
        }
    }
}
