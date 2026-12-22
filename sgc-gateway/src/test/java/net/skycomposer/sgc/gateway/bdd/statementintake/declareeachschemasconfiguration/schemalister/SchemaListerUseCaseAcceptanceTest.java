package net.skycomposer.sgc.gateway.bdd.statementintake.declareeachschemasconfiguration.schemalister;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;

import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.bdd.statementintake.TellerDatabase;
import net.skycomposer.sgc.gateway.bdd.statementintake.declareeachschemasconfiguration.DeclaredSchemasSteps;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.service.StatementRouteResolverUseCase;
import net.skycomposer.sgc.gateway.intake.domain.Route;
import net.skycomposer.sgc.gateway.intake.domain.RouteDecision;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

/**
 * The glue of {@code schema-lister}: Rewind Bank's teller lists the declarations and registrations with SQL through the
 * gateway, and sees only those of its reference that its role may use.
 */
public class SchemaListerUseCaseAcceptanceTest {
    private final DeclaredSchemasSteps steps;
    private final SchemaConfigurations configurations;
    private final StatementRouteResolverUseCase resolver;
    private final ApplicationContext context;
    private final String defaultReference;

    SchemaListerUseCaseAcceptanceTest(final DeclaredSchemasSteps steps, final SchemaConfigurations configurations,
            final StatementRouteResolverUseCase resolver, final ApplicationContext context,
            @Value("${sgc.gateway.default-reference}") final String defaultReference) {
        this.steps = steps;
        this.configurations = configurations;
        this.resolver = resolver;
        this.context = context;
        this.defaultReference = defaultReference;
    }

    @Given("these schemas are registered:")
    public void theseSchemasAreRegistered(final DataTable schemas) {
        schemas.asMaps().forEach(row -> {
            final String schema = row.get("schema");
            switch (row.get("teller's role")) {
                case "has USAGE" -> {
                    this.steps.teller().createSchema(schema, true);
                    if ("BUFFERED".equals(row.get("mode"))) {
                        // a registration needs the apply login's writes, or the leader ends it
                        applyLoginMayWrite(schema);
                    }
                }
                case "has no privilege" -> this.steps.teller().createSchema(schema, false);
                default -> {
                    // the teller owns accounts already, warehouse is on another reference, and gone was dropped
                }
            }
            this.steps.jdbc().sql("INSERT INTO sgc.sgc_gateway_schema (schema_name, mode, reference, declared_by, "
                    + "declared_at) VALUES (:schema, :mode, :reference, :declaredBy, now())").param("schema", schema)
                    .param("mode", row.get("mode")).param("reference", row.get("reference"))
                    .param("declaredBy", row.get("declared by")).update();
        });
    }

    private static void applyLoginMayWrite(final String schema) {
        try {
            net.skycomposer.sgc.testsupport.SharedTestDatabase.applySetup("apply-login-grants", java.util.Map.of(
                    "SCHEMA", schema, "ROLE", net.skycomposer.sgc.gateway.TestProtocolConnector.APPLY_USER));
        } catch (final java.sql.SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Given("an instance of the older release declared schema {string} as {string} on reference {string} for {string}")
    public void anOlderReleaseDeclared(final String schema, final String mode, final String reference,
            final String role) {
        this.configurations.save(new SchemaConfiguration(schema, SchemaMode.valueOf(mode), reference), role);
    }

    // [at -> scn~statement-intake.schema-lister-lists-what-the-client-may-use~1]
    // [at -> scn~statement-intake.schema-lister-leaves-out-a-pass-through-row-of-an-older-release~1]
    @When("the teller lists the declarations with {string}")
    public void theTellerLists(final String sql) {
        this.steps.run(TellerDatabase.ROLE, false, sql);
    }

    @Then("the result has the columns {string}, {string}, {string}, {string}, {string}, and {string}")
    public void theResultHasTheColumns(final String first, final String second, final String third,
            final String fourth, final String fifth, final String sixth) {
        assertThat((Throwable) this.steps.error()).isNull();
        assertThat(this.steps.columns()).containsExactly(first, second, third, fourth, fifth, sixth);
    }

    @Then("it lists exactly:")
    public void itListsExactly(final DataTable expected) {
        assertThat(this.steps.rows()).allSatisfy(row -> assertThat(row.get(4)).isNotBlank());
        assertThat(this.steps.rows().stream().map(row -> row.subList(0, 4).stream()
                .map(value -> Objects.toString(value, "")).toList()).toList())
                .isEqualTo(expected.cells().subList(1, expected.height()).stream()
                        .map(row -> row.stream().map(value -> Objects.toString(value, "")).toList()).toList());
    }

    @Then("it does not list schema {string}")
    public void itDoesNotList(final String schema) {
        assertThat((Throwable) this.steps.error()).isNull();
        assertThat(this.steps.rows()).noneMatch(row -> schema.equals(row.getFirst()));
    }

    @Then("the next transaction takes the route {string} to the default reference for schema {string}, as if the row did not exist")
    public void theNextTransactionTakesTheDefaultRoute(final String route, final String schema) {
        final RouteDecision decision = this.resolver.resolve("SELECT 1 FROM " + schema + ".account", "public");
        assertThat(decision.route()).isEqualTo(Route.valueOf(route));
        assertThat(decision.reference()).contains(this.defaultReference);
    }

    @Then("the next start of the gateway removes the declaration of schema {string}, with an audit row {string} by {string}")
    public void theNextStartRemovesIt(final String schema, final String change, final String removedBy)
            throws Exception {
        this.context.getBean("passThroughDeclarationsRemoval", ApplicationRunner.class).run(null);
        assertThat(this.steps.jdbc().sql("SELECT count(*) FROM sgc.sgc_gateway_schema WHERE schema_name = :schema")
                .param("schema", schema).query(Integer.class).single()).isZero();
        final List<String> audit = this.steps.jdbc().sql("SELECT mode_before || ' -> ' || coalesce(mode_after, '-') "
                + "|| ' by ' || changed_by FROM sgc.sgc_gateway_schema_audit WHERE schema_name = :schema ORDER BY id")
                .param("schema", schema).query(String.class).list();
        assertThat(audit).last().isEqualTo(change + " by " + removedBy);
    }
}
