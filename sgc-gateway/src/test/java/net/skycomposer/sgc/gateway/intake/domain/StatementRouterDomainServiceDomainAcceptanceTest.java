package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;

/**
 * The rules of {@link StatementRouterDomainService} ({@code dom~statement-router-domain-service~1}), on domain objects
 * and without Spring.
 */
public class StatementRouterDomainServiceDomainAcceptanceTest {
    private static final Map<String, SchemaMode> MODES = Map.of("pass-through", SchemaMode.PASS_THROUGH, "buffered",
            SchemaMode.BUFFERED, "replicable", SchemaMode.REPLICABLE);

    private final Map<String, SchemaConfiguration> configurations = new HashMap<>();
    private String defaultReference = "";
    private RouteDecision decision;
    private final Map<String, List<String>> databases = new HashMap<>();
    private List<String> tried;

    @Given("schema {string} is {word} on reference {string}")
    public void schemaIsConfigured(final String schema, final String mode, final String reference) {
        this.configurations.put(schema, new SchemaConfiguration(schema, MODES.get(mode), reference));
    }

    @Given("schema {string} is exclusive replicable on reference {string}")
    public void schemaIsExclusiveReplicable(final String schema, final String reference) {
        this.configurations.put(schema, new SchemaConfiguration(schema, SchemaMode.EXCLUSIVE_REPLICABLE, reference));
    }

    @Given("schema {string} is exclusive replicable on reference {string} with subscribers {string} and {string}")
    public void schemaIsExclusiveWithSubscribers(final String schema, final String reference, final String first,
            final String second) {
        schemaIsExclusiveReplicable(schema, reference);
        this.databases.put(schema, List.of(reference, first, second));
    }

    // [at -> scn~domain-statement-router-domain-service_reads-a-repeatable-login-from-the-subscribers-first~1]
    @When("a read of {string} comes from a session of the gateway's protocol whose login can be opened again")
    public void aReadOfARepeatableLogin(final String table) {
        this.tried = StatementRouterDomainService.readOrder(this.databases.get(table.split("\\.")[0]), true);
    }

    // [at -> scn~domain-statement-router-domain-service_reads-any-other-login-from-the-reference~1]
    @When("a read of {string} comes from a session whose login cannot be opened again, or from PostgreSQL's own driver")
    public void aReadOfAnyOtherLogin(final String table) {
        this.tried = StatementRouterDomainService.readOrder(this.databases.get(table.split("\\.")[0]), false);
    }

    @Then("it tries {string}, {string}, and then {string}")
    public void itTriesInOrder(final String first, final String second, final String third) {
        assertThat(this.tried).containsExactly(first, second, third);
    }

    @Then("it tries only {string}")
    public void itTriesOnly(final String reference) {
        assertThat(this.tried).containsExactly(reference);
    }

    @Given("the default reference is {string}")
    public void theDefaultReferenceIs(final String reference) {
        this.defaultReference = reference;
    }

    // [at -> scn~domain-statement-router-domain-service_passes-a-write-on-a-pass-through-schema-to-its-reference~1]
    // [at -> scn~domain-statement-router-domain-service_passes-a-read-through-whatever-the-mode~1]
    // [at -> scn~domain-statement-router-domain-service_refuses-the-route-of-a-mode-without-its-path~1]
    // [at -> scn~domain-statement-router-domain-service_takes-the-mode-of-any-non-pass-through-schema~1]
    // [at -> scn~domain-statement-router-domain-service_resolves-an-unqualified-name-in-the-session-schema~1]
    // [at -> scn~domain-statement-router-domain-service_passes-a-synchronous-write-on-a-buffered-schema-through~1]
    // [at -> scn~domain-statement-router-domain-service_passes-an-unconfigured-schema-to-the-default-reference~1]
    // [at -> scn~domain-statement-router-domain-service_refuses-schemas-on-two-references~1]
    // [at -> scn~domain-statement-router-domain-service_refuses-a-write-to-an-exclusive-schema-until-its-log-is-written~1]
    @When("a(n) {string} naming {string} is routed on session schema {string}")
    public void aStatementNamingRelationsIsRouted(final String kind, final String relations, final String sessionSchema) {
        route(new StatementAnalysis(StatementKind.valueOf(kind), relations(relations)), sessionSchema);
    }

    // [at -> scn~domain-statement-router-domain-service_routes-an-unrecognized-statement-as-a-write-on-the-session-schema~1]
    // [at -> scn~domain-statement-router-domain-service_sends-a-session-statement-to-the-session-schemas-reference~1]
    // [at -> scn~domain-statement-router-domain-service_refuses-a-statement-outside-the-grammar-on-an-exclusive-schema~1]
    @When("a(n) {string} statement is routed on session schema {string}")
    public void aStatementIsRouted(final String kind, final String sessionSchema) {
        route(new StatementAnalysis(StatementKind.valueOf(kind), Set.of()), sessionSchema);
    }

    // [at -> scn~domain-statement-router-domain-service_gives-an-unconfigured-schema-the-sessions-reference~1]
    // [at -> scn~domain-statement-router-domain-service_refuses-a-statement-on-another-reference-than-the-sessions~1]
    @When("a(n) {string} naming {string} is routed in a session on reference {string} and schema {string}")
    public void aSessionsStatementIsRouted(final String kind, final String relations, final String reference,
            final String sessionSchema) {
        this.decision = new StatementRouterDomainService(this.defaultReference).route(
                new StatementAnalysis(StatementKind.valueOf(kind), relations(relations)),
                new ClientSession(reference, sessionSchema), this.configurations, WriteMode.SYNCHRONOUS);
    }

    // [at -> scn~domain-statement-router-domain-service_buffers-an-asynchronous-write-on-a-schema-that-is-not-replicable~1]
    // [at -> scn~domain-statement-router-domain-service_never-buffers-a-replicable-schema~1]
    @When("an asynchronous {string} naming {string} is routed on session schema {string}")
    public void anAsynchronousStatementIsRouted(final String kind, final String relations, final String sessionSchema) {
        route(new StatementAnalysis(StatementKind.valueOf(kind), relations(relations)), sessionSchema,
                WriteMode.ASYNCHRONOUS);
    }

    @Then("it takes the route {string} to reference {string}")
    public void itTakesTheRoute(final String route, final String reference) {
        assertThat(this.decision.isRefused()).as("refused: %s", this.decision.refusal()).isFalse();
        assertThat(this.decision.route()).isEqualTo(Route.valueOf(route));
        assertThat(this.decision.reference()).contains(reference);
    }

    @Then("it is refused with error code {string} naming reference {string} and the session's reference {string}")
    public void itIsRefusedNamingTheSessionsReference(final String code, final String reference,
            final String sessionReference) {
        assertThat(this.decision.route()).isEqualTo(Route.REFUSE);
        assertThat(this.decision.refusal()).hasValueSatisfying(refusal -> assertThat(refusal).startsWith(code + ":")
                .contains("'" + reference + "'").contains("connected to '" + sessionReference + "'"));
    }

    @Then("it passes through to reference {string}")
    public void itPassesThroughTo(final String reference) {
        assertThat(this.decision.isRefused()).as("refused: %s", this.decision.refusal()).isFalse();
        assertThat(this.decision.route()).isEqualTo(Route.PASS_THROUGH);
        assertThat(this.decision.reference()).contains(reference);
    }

    @Then("it is refused with error code {string} naming the route {string} and the issue {string}")
    public void itIsRefusedNamingTheRoute(final String code, final String route, final String issue) {
        assertThat(this.decision.route()).isEqualTo(Route.valueOf(route));
        assertThat(this.decision.refusal()).hasValueSatisfying(
                refusal -> assertThat(refusal).startsWith(code).contains(route).contains(issue));
    }

    @Then("it is refused with error code {string} naming the references {string}")
    public void itIsRefusedNamingTheReferences(final String code, final String references) {
        assertThat(this.decision.route()).isEqualTo(Route.REFUSE);
        assertThat(this.decision.reference()).isEmpty();
        assertThat(this.decision.refusal())
                .hasValueSatisfying(refusal -> assertThat(refusal).startsWith(code).contains(references));
    }

    private void route(final StatementAnalysis analysis, final String sessionSchema) {
        route(analysis, sessionSchema, WriteMode.SYNCHRONOUS);
    }

    private void route(final StatementAnalysis analysis, final String sessionSchema, final WriteMode mode) {
        this.decision = new StatementRouterDomainService(this.defaultReference).route(analysis, sessionSchema,
                this.configurations, mode);
    }

    private static Set<RelationName> relations(final String list) {
        return Arrays.stream(list.split(",")).map(String::trim).map(name -> {
            final int dot = name.indexOf('.');
            return dot < 0 ? RelationName.of(null, name)
                    : RelationName.of(name.substring(0, dot), name.substring(dot + 1));
        }).collect(Collectors.toSet());
    }
}
