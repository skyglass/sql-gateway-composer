package net.skycomposer.sgc.gateway.bdd.access.clientauthorization.grantsnapshotrefresher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StructureReferences;
import net.skycomposer.sgc.database.spi.StructureReferences.ScopeItem;
import net.skycomposer.sgc.gateway.BufferedRegistrations;
import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.access.application.port.GrantSnapshots;
import net.skycomposer.sgc.gateway.access.application.service.GrantSnapshotRefresherUseCase;
import net.skycomposer.sgc.gateway.access.domain.GrantRefusal;
import net.skycomposer.sgc.gateway.access.domain.GrantSnapshot;
import net.skycomposer.sgc.gateway.access.domain.GrantedWrite;
import net.skycomposer.sgc.gateway.access.internal.adapter.instancegroup.InstanceGroupGrantSnapshots;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The glue of {@code grant-snapshot-refresher}: the DBA gives the role {@code payments_feed} grants on the buffered
 * schema {@code card_feed}, the leader's refresh reads them through the catalog login, and the instance group's grant
 * snapshot decides the role's inserts.
 */
public class GrantSnapshotRefresherUseCaseAcceptanceTest {
    private static final String MAX_AGE = "sgc.gateway.authorization.snapshot-max-age";

    private final GrantSnapshotRefresherUseCase refresher;
    private final GrantSnapshots snapshots;
    private final SchemaConfigurations configurations;
    private final BufferedRegistrations registrations;
    private final ApplicationContext context;
    private final Environment environment;
    private String reference;
    private String schema;
    private String role;
    private GrantSnapshot before;
    private List<String> failed;
    private boolean passwordRotated;
    private Instant rotated;
    private Optional<GrantRefusal> decided;
    private InstanceGroupGrantSnapshots starting;

    GrantSnapshotRefresherUseCaseAcceptanceTest(final GrantSnapshotRefresherUseCase refresher,
            final GrantSnapshots snapshots, final SchemaConfigurations configurations,
            final BufferedRegistrations registrations, final ApplicationContext context,
            final Environment environment) {
        this.refresher = refresher;
        this.snapshots = snapshots;
        this.configurations = configurations;
        this.registrations = registrations;
        this.context = context;
        this.environment = environment;
    }

    @After
    public void dropTheSchemaAndTheRole() throws SQLException {
        if (this.passwordRotated) {
            SharedTestDatabase.applySetup("rotate-password", Map.of("ROLE", TestProtocolConnector.CATALOG_USER,
                    "PASSWORD", TestProtocolConnector.CATALOG_PASSWORD));
            this.passwordRotated = false;
        }
        if (this.schema != null) {
            if (this.reference != null) {
                this.registrations.end(this.reference, this.schema, "test cleanup");
            }
            asTheDba("DROP SCHEMA IF EXISTS " + this.schema + " CASCADE");
            asTheDba("DROP ROLE IF EXISTS " + this.role);
            this.schema = null;
        }
    }

    @Given("the DBA created the schema {string} with the table {string} and the role {string}")
    public void theDbaCreatedTheSchema(final String schema, final String table, final String role)
            throws SQLException {
        this.schema = schema;
        this.role = role;
        asTheDba("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        asTheDba("DROP ROLE IF EXISTS " + role);
        SharedTestDatabase.applySetup("client-schema", Map.of("SCHEMA", schema));
        asTheDba("CREATE TABLE " + table + " (id bigint PRIMARY KEY, amount numeric NOT NULL)");
        SharedTestDatabase.applySetup("client-login-with-password", Map.of("ROLE", role, "PASSWORD",
                UUID.randomUUID().toString()));
        SharedTestDatabase.applySetup("client-uses-schema", Map.of("SCHEMA", schema, "ROLE", role));
        SharedTestDatabase.applySetup("apply-login-grants", Map.of("SCHEMA", schema, "ROLE",
                TestProtocolConnector.APPLY_USER));
    }

    @Given("the gateway has the catalog login of reference {string}")
    public void theGatewayHasTheCatalogLogin(final String reference) {
        assertThat(this.environment.getProperty("sgc.gateway.references." + reference + ".catalog-user"))
                .isEqualTo(TestProtocolConnector.CATALOG_USER);
        this.reference = reference;
    }

    @Given("the schema {string} is registered as buffered on reference {string}")
    public void theSchemaIsRegistered(final String schema, final String reference) {
        this.configurations.save(new SchemaConfiguration(schema, SchemaMode.BUFFERED, reference), "test setup");
        await().atMost(Duration.ofSeconds(10)).until(() -> this.registrations.registered()
                .getOrDefault(reference, Set.of()).contains(schema));
    }

    @Given("the DBA granted {string} INSERT on {string}")
    public void theDbaGrantedInsert(final String role, final String table) throws SQLException {
        SharedTestDatabase.applySetup("client-inserts-into-table", Map.of("TABLE", table, "ROLE", role));
    }

    @Given("the DBA revoked the INSERT of {string} on {string}")
    public void theDbaRevokedTheInsert(final String role, final String table) throws SQLException {
        SharedTestDatabase.applySetup("client-no-longer-inserts", Map.of("TABLE", table, "ROLE", role));
    }

    @Given("the leader refreshed the grant snapshot")
    public void theLeaderRefreshed() {
        final Instant started = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        theLeaderRefreshes();
        await().atMost(Duration.ofSeconds(10)).until(() -> snapshot()
                .filter(found -> !found.refreshed().isBefore(started)).isPresent());
        this.before = snapshot().orElseThrow();
    }

    @Given("the gateway's catalog login cannot read PostgreSQL's catalog")
    public void theCatalogLoginCannotRead() throws SQLException {
        SharedTestDatabase.applySetup("rotate-password", Map.of("ROLE", TestProtocolConnector.CATALOG_USER,
                "PASSWORD", UUID.randomUUID().toString()));
        this.passwordRotated = true;
        this.rotated = Instant.now();
    }

    // [at -> scn~access.grant-snapshot-refresher-records-the-grants-for-every-instance~1]
    // [at -> scn~access.grant-snapshot-refresher-records-unchanged-grants-once~1]
    // [at -> scn~access.grant-snapshot-refresher-records-a-revoked-grant~1]
    @When("the leader refreshes the grant snapshot")
    public void theLeaderRefreshes() {
        this.failed = this.refresher.refresh();
        assertThat(this.failed).isEmpty();
    }

    // [at -> scn~access.grant-snapshot-refresher-keeps-the-snapshot-when-postgresql-cannot-be-read~1]
    @When("the refresh cannot read the grants from PostgreSQL")
    public void theRefreshCannotRead() throws SQLException {
        theCatalogLoginCannotRead();
        this.failed = this.refresher.refresh();
    }

    // [at -> scn~access.grant-snapshot-refresher-takes-a-write-once-a-fresh-read-shows-the-grant~1]
    // [at -> scn~access.grant-snapshot-refresher-refuses-a-write-the-fresh-grants-refuse~1]
    // [at -> scn~access.grant-snapshot-refresher-keeps-the-refusal-when-the-fresh-read-fails~1]
    @When("an instance decides an insert of {string} into {string}")
    public void anInstanceDecidesAnInsert(final String role, final String table) {
        final String name = table.substring(table.indexOf('.') + 1);
        final ScopeItem target = new ScopeItem(RelationName.of(null, name), Optional.empty());
        final StatementAnalysis analysis = new StatementAnalysis(StatementKind.WRITE, Set.of(target.relation()),
                new StructureReferences(true, Optional.of(target), List.of("id", "amount"), List.of(target), Set.of(),
                        List.of(), List.of()));
        this.decided = this.refresher.refusal(this.reference, this.schema, SessionRole.of(role),
                "INSERT INTO " + name + " (id, amount) VALUES (1, 2)", analysis);
    }

    @Then("the insert is taken, and the instance group's grant snapshot lets {string} insert into {string}")
    public void theInsertIsTaken(final String role, final String table) {
        assertThat(this.decided).isEmpty();
        theSnapshotLetsInsert(role, table);
    }

    @Then("the insert is refused with SQLSTATE {string} and error code {string}")
    public void theInsertIsRefused(final String sqlState, final String code) {
        assertThat(this.decided).hasValueSatisfying(refused -> {
            assertThat(refused.sqlState()).isEqualTo(sqlState);
            assertThat(refused.message()).startsWith(code + ":");
        });
    }

    // [at -> scn~access.grant-snapshot-refresher-follows-the-recorded-grants-on-a-starting-instance~1]
    @When("a starting instance restores the instance group's state")
    public void aStartingInstanceRestores() {
        final InstanceGroupEntryApplier grants = this.context.getBean("instanceGroupGrantSnapshots",
                InstanceGroupEntryApplier.class);
        final InstanceGroupEntryApplier refreshes = this.context.getBean("grantSnapshotRefreshes",
                InstanceGroupEntryApplier.class);
        this.starting = new InstanceGroupGrantSnapshots(() -> null);
        this.starting.restore(grants.snapshot());
        this.starting.refreshes().restore(refreshes.snapshot());
    }

    @Then("the instance group's grant snapshot lets {string} insert into {string}")
    public void theSnapshotLetsInsert(final String role, final String table) {
        await().atMost(Duration.ofSeconds(10)).until(() -> snapshot().flatMap(found -> refusal(found, role, table))
                .isEmpty() && snapshot().isPresent());
    }

    @Then("the instance group's grant snapshot refuses {string} an insert into {string} with error code {string}")
    public void theSnapshotRefusesInsert(final String role, final String table, final String code) {
        await().atMost(Duration.ofSeconds(10)).until(() -> snapshot().flatMap(found -> refusal(found, role, table))
                .filter(refused -> refused.startsWith(code + ":")).isPresent());
    }

    @Then("the instance group's grant snapshot of {string} keeps its grants, with a newer refresh time")
    public void theSnapshotKeepsItsGrants(final String schema) {
        assertThat(schema).isEqualTo(this.schema);
        await().atMost(Duration.ofSeconds(10)).until(() -> snapshot().orElseThrow().refreshed()
                .isAfter(this.before.refreshed()));
        assertThat(snapshot().orElseThrow().grants()).isEqualTo(this.before.grants());
    }

    @Then("the refresh fails, and the grant snapshot keeps its grants and its earlier refresh time")
    public void theRefreshFails() {
        assertThat(this.failed).containsExactly(this.reference);
        final GrantSnapshot kept = snapshot().orElseThrow();
        assertThat(kept.grants()).isEqualTo(this.before.grants());
        assertThat(kept.refreshed()).isBeforeOrEqualTo(this.rotated);
    }

    @Then("the starting instance lets {string} insert into {string}, without reading PostgreSQL")
    public void theStartingInstanceLetsInsert(final String role, final String table) {
        final GrantSnapshot restored = this.starting.snapshot(this.reference, this.schema).orElseThrow();
        assertThat(refusal(restored, role, table)).isEmpty();
    }

    private java.util.Optional<GrantSnapshot> snapshot() {
        return this.snapshots.snapshot(this.reference, this.schema);
    }

    private java.util.Optional<String> refusal(final GrantSnapshot snapshot, final String role, final String table) {
        final String name = table.substring(table.indexOf('.') + 1);
        final GrantedWrite insert = new GrantedWrite(GrantedWrite.Kind.INSERT, this.schema, name,
                List.of("id", "amount"), Set.of(), false, false, Set.of());
        return snapshot.refusal(SessionRole.of(role), insert, Instant.now(),
                this.environment.getRequiredProperty(MAX_AGE, Duration.class)).map(GrantRefusal::message);
    }

    private static void asTheDba(final String sql) throws SQLException {
        try (Connection dba = SharedTestDatabase.asDba(); Statement statement = dba.createStatement()) {
            statement.execute(sql);
        }
    }
}
