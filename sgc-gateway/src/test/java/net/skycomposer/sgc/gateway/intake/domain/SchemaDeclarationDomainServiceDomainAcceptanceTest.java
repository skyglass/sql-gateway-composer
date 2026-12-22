package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

/**
 * The rules of {@link SchemaDeclarationDomainService} ({@code dom~schema-declaration-domain-service~1}), on domain
 * objects and without Spring.
 */
public class SchemaDeclarationDomainServiceDomainAcceptanceTest {
    private final SchemaDeclarationDomainService rules = new SchemaDeclarationDomainService();
    private final List<SchemaDeclaration> declarations = new ArrayList<>();
    private final Set<String> usable = new HashSet<>();
    private String role = "";
    private ClientSession session;
    private boolean inTransaction;
    private Refusal refusal;
    private SchemaListing listing;
    private final Map<String, DatabaseInspection> inspections = new LinkedHashMap<>();
    private final Set<String> declaredExclusive = new HashSet<>();
    private ExclusiveDeclaration declaration;
    private DatabaseState state;

    @Given("the inspection found on {string} and {string} the empty schema {string}, the declarer a member of its owner role, and no other writer")
    public void theInspectionFoundTwoFitDatabases(final String reference, final String subscriber, final String schema) {
        theInspectionFoundAFitDatabase(reference, schema);
        theInspectionFoundAFitDatabase(subscriber, schema);
    }

    @Given("the inspection found on {string} the empty schema {string}, the declarer a member of its owner role, and no other writer")
    public void theInspectionFoundAFitDatabase(final String database, final String schema) {
        found(new DatabaseInspection(database, true, true, true, 0, Set.of(), List.of()));
    }

    @Given("the inspection found on {string} the empty schema {string}, the declarer a member of its owner role, no other writer, and the capture problem {string}")
    public void theInspectionFoundACaptureProblem(final String database, final String schema, final String code) {
        found(new DatabaseInspection(database, true, true, true, 0, Set.of(), List.of(code + ": no publication")));
    }

    @Given("the inspection found on {string} no answer")
    public void theInspectionFoundNoAnswer(final String database) {
        found(DatabaseInspection.unanswered(database));
    }

    @Given("the inspection found on {string} no schema {string}")
    public void theInspectionFoundNoSchema(final String database, final String schema) {
        found(DatabaseInspection.withoutSchema(database));
    }

    @Given("the inspection found on {string} the schema {string}, the declarer no member of its owner role")
    public void theInspectionFoundNoMembership(final String database, final String schema) {
        found(new DatabaseInspection(database, true, true, false, 0, Set.of(), List.of()));
    }

    @Given("the inspection found on {string} the schema {string} with {int} table")
    public void theInspectionFoundATable(final String database, final String schema, final int tables) {
        found(new DatabaseInspection(database, true, true, true, tables, Set.of(), List.of()));
    }

    @Given("the inspection found on {string} the schema {string} and the other writer {string}")
    public void theInspectionFoundAnotherWriter(final String database, final String schema, final String writer) {
        found(new DatabaseInspection(database, true, true, true, 0, Set.of(writer), List.of()));
    }

    @Given("{string} is declared exclusive replicable")
    public void isDeclaredExclusiveReplicable(final String schema) {
        this.declaredExclusive.add(schema);
    }

    @Given("{string} is declared exclusive replicable on {string}")
    public void isDeclaredExclusiveReplicableOn(final String schema, final String database) {
        this.declaredExclusive.add(schema);
    }

    // [at -> scn~domain-schema-declaration-domain-service_declares-an-exclusive-schema-when-every-database-is-fit~1]
    // [at -> scn~domain-schema-declaration-domain-service_refuses-the-first-unfit-database~1]
    @When("the session declares {string} exclusive replicable on {string} and {string}")
    public void theSessionDeclaresOnTwo(final String schema, final String reference, final String subscriber) {
        declare(new GatewayStatement.DeclareExclusive(schema, List.of(reference, subscriber), Optional.empty()));
    }

    // [at -> scn~domain-schema-declaration-domain-service_refuses-a-declaration-before-inspecting~1]
    // [at -> scn~domain-schema-declaration-domain-service_warns-of-each-capture-problem~1]
    @When("the session declares {string} exclusive replicable on {string}")
    public void theSessionDeclaresOnOne(final String schema, final String reference) {
        declare(new GatewayStatement.DeclareExclusive(schema, List.of(reference), Optional.empty()));
    }

    @When("the session declares {string} exclusive replicable on {string}, {string}")
    public void theSessionDeclaresOnAnUnknownDatabase(final String schema, final String reference,
            final String other) {
        declare(new GatewayStatement.DeclareExclusive(schema, List.of(reference, other), Optional.empty()));
    }

    @When("the session declares {string} exclusive replicable on {string} with the transaction log {string}")
    public void theSessionDeclaresWithAnOption(final String schema, final String reference, final String log) {
        declare(new GatewayStatement.DeclareExclusive(schema, List.of(reference),
                Optional.of("TRANSACTION_LOG = '" + log + "'")));
    }

    // [at -> scn~domain-schema-declaration-domain-service_states-each-database-of-a-declared-schema~1]
    @When("the inspection of {string} finds no other writer")
    public void theInspectionFindsNoOtherWriter(final String database) {
        this.state = this.rules.state(new DatabaseInspection(database, true, true, true, 0, Set.of(), List.of()));
    }

    @When("the inspection of {string} finds no answer")
    public void theInspectionFindsNoAnswer(final String database) {
        this.state = this.rules.state(DatabaseInspection.unanswered(database));
    }

    @When("the inspection of {string} finds the other writer {string}")
    public void theInspectionFindsAnotherWriter(final String database, final String writer) {
        final DatabaseInspection inspection = new DatabaseInspection(database, true, true, true, 0, Set.of(writer),
                List.of());
        this.state = this.rules.state(inspection);
        assertThat(this.rules.deviation("bank", inspection)).startsWith("E-SGC-158:").contains(database, writer);
    }

    // [at -> scn~domain-schema-declaration-domain-service_refuses-to-end-an-undeclared-schema~1]
    @When("the session ends the exclusive declaration of {string}, which is not declared")
    public void theSessionEndsAnUndeclaredSchema(final String schema) {
        this.refusal = this.rules.end(new GatewayStatement.EndExclusive(schema), this.inTransaction,
                this.declaredExclusive.contains(schema)).orElse(null);
    }

    @Then("{string} is declared with mode {string}, {string} ready and {string} ready")
    public void isDeclaredWithBothReady(final String schema, final String mode, final String reference,
            final String subscriber) {
        assertThat(SchemaMode.valueOf(mode)).isEqualTo(SchemaMode.EXCLUSIVE_REPLICABLE);
        assertThat(declared().schema()).isEqualTo(schema);
        assertThat(declared().states()).containsExactly(Map.entry(reference, DatabaseState.READY),
                Map.entry(subscriber, DatabaseState.READY));
        assertThat(declared().warnings()).isEmpty();
    }

    @Then("{string} is declared with {string} ready")
    public void isDeclaredWithOneReady(final String schema, final String database) {
        assertThat(declared().schema()).isEqualTo(schema);
        assertThat(declared().states()).containsExactly(Map.entry(database, DatabaseState.READY));
    }

    @Then("the answer carries warning {string}, naming database {string} and error code {string}")
    public void theAnswerCarriesTheWarning(final String warning, final String database, final String code) {
        assertThat(declared().warnings()).singleElement().asString().startsWith(warning + ":").contains(
                "'" + database + "'", code);
    }

    @Then("it is refused with SQLSTATE {string} and error code {string}, naming database {string}")
    public void itIsRefusedNamingTheDatabase(final String sqlState, final String code, final String database) {
        itIsRefused(sqlState, code);
        assertThat(this.refusal.message()).contains("'" + database + "'");
    }

    @Then("nothing is declared")
    public void nothingIsDeclared() {
        assertThat(this.declaration).isNotInstanceOf(ExclusiveDeclaration.Declared.class);
    }

    @Then("{string} is {word}")
    public void theDatabaseIs(final String database, final String expected) {
        assertThat(this.state.label()).isEqualTo(expected);
    }

    private void found(final DatabaseInspection inspection) {
        this.inspections.put(inspection.database(), inspection);
    }

    private void declare(final GatewayStatement.DeclareExclusive statement) {
        final Optional<Refusal> refused = this.rules.admit(statement, this.inTransaction,
                Set.of("rewind-bank", "rewind-bank-copy"), this.declaredExclusive.contains(statement.schema()));
        if (refused.isPresent()) {
            this.refusal = refused.get();
            return;
        }
        this.declaration = this.rules.declare(statement, statement.databases().stream()
                .map(database -> this.inspections.getOrDefault(database,
                        new DatabaseInspection(database, true, true, true, 0, Set.of(), List.of())))
                .toList());
        this.refusal = this.declaration instanceof ExclusiveDeclaration.Refused(final Refusal refused2) ? refused2
                : null;
    }

    private ExclusiveDeclaration.Declared declared() {
        assertThat(this.declaration).isInstanceOf(ExclusiveDeclaration.Declared.class);
        return (ExclusiveDeclaration.Declared) this.declaration;
    }

    @Given("a client session of role {string} on reference {string}")
    public void aClientSession(final String sessionRole, final String reference) {
        this.role = sessionRole;
        this.session = new ClientSession(reference, "public");
    }

    @Given("the session is outside a transaction")
    public void theSessionIsOutsideATransaction() {
        this.inTransaction = false;
    }

    @Given("the session is inside a transaction")
    public void theSessionIsInsideATransaction() {
        this.inTransaction = true;
    }

    @Given("these declarations and registrations:")
    public void theseDeclarations(final DataTable table) {
        table.asMaps().forEach(row -> {
            this.declarations.add(new SchemaDeclaration(new SchemaConfiguration(row.get("schema"),
                    SchemaMode.valueOf(row.get("mode")), row.get("reference")), row.get("declared by"),
                    Instant.EPOCH));
            if ("yes".equals(row.get("the role may use it"))) {
                this.usable.add(row.get("schema"));
            }
        });
    }

    // [at -> scn~domain-schema-declaration-domain-service_refuses-a-removed-declaration-statement~1]
    @When("the session sends the removed statement {string}")
    public void theSessionSendsTheRemovedStatement(final String statement) {
        this.refusal = this.rules.refuse(new GatewayStatement.Removed(statement));
    }

    // [at -> scn~domain-schema-declaration-domain-service_lists-the-sessions-reference-and-what-its-role-may-use~1]
    // [at -> scn~domain-schema-declaration-domain-service_names-the-declarer-only-to-itself~1]
    @When("the session lists them")
    public void theSessionListsThem() {
        final Set<String> candidates = this.rules.candidates(this.declarations, this.session);
        final Set<String> answered = new HashSet<>(this.usable);
        answered.retainAll(candidates);
        this.listing = this.rules.list(this.declarations, this.session,
                new SessionFacts(this.role, this.inTransaction, answered));
    }

    // [at -> scn~domain-schema-declaration-domain-service_refuses-a-listing-inside-a-transaction~1]
    @When("the session lists the declarations and registrations")
    public void theSessionListsTheDeclarations() {
        theSessionListsThem();
        this.refusal = this.listing instanceof SchemaListing.Refused(final Refusal refused) ? refused : null;
    }

    @Then("it is refused with SQLSTATE {string} and error code {string}, whose mitigation says that a schema needs no declaration")
    public void itIsRefusedAsRemoved(final String sqlState, final String code) {
        itIsRefused(sqlState, code);
        assertThat(this.refusal.message()).contains("a schema needs no declaration")
                .contains("Ask the DBA to create the schema");
    }

    @Then("it is refused with SQLSTATE {string} and error code {string}")
    public void itIsRefused(final String sqlState, final String code) {
        assertThat(this.refusal).isNotNull();
        assertThat(this.refusal.sqlState()).isEqualTo(sqlState);
        assertThat(this.refusal.message()).startsWith(code + ":");
    }

    @Then("it sees the schemas {string}")
    public void itSeesTheSchemas(final String schemas) {
        assertThat(listed()).extracting(listed -> listed.configuration().schema())
                .containsExactly(schemas.split(", "));
    }

    @Then("schema {string} is listed as declared by {string}, and schema {string} without its declarer")
    public void theDeclarerIsNamedOnlyToItself(final String own, final String declaredBy, final String other) {
        assertThat(listed()).satisfiesExactly(
                first -> assertThat(first.configuration().schema() + " " + first.declaredBy())
                        .isEqualTo(own + " " + Optional.of(declaredBy)),
                second -> assertThat(second.configuration().schema() + " " + second.declaredBy())
                        .isEqualTo(other + " " + Optional.empty()));
    }

    private List<ListedSchema> listed() {
        assertThat(this.listing).isInstanceOf(SchemaListing.Listed.class);
        return ((SchemaListing.Listed) this.listing).schemas();
    }
}
