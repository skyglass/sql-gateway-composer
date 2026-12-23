package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.SessionSearchPath;

/**
 * The rules of {@link ClientTransaction} ({@code dom~client-transaction~1}), on domain objects and without Spring.
 */
public class ClientTransactionDomainAcceptanceTest {
    private ClientTransaction transaction = ClientTransaction.none();
    private Optional<Refusal> refusal = Optional.empty();
    private WriteMode mode;
    private Optional<String> key;
    private ClientTransaction.Control control;

    // [at -> scn~domain-client-transaction_the-first-write-chooses-the-mode~1]
    @Given("a client transaction whose first write is {string}")
    public void aTransactionWhoseFirstWriteIs(final String first) {
        this.transaction = this.transaction.choose(WriteMode.valueOf(first)).transaction();
    }

    @When("the client transaction takes a {string} write")
    public void theTransactionTakesAWrite(final String mode) {
        step(this.transaction.choose(WriteMode.valueOf(mode)));
    }

    @Then("the client transaction refuses it with SQLSTATE {string} and error code {string}")
    public void itRefusesIt(final String sqlState, final String code) {
        assertThat(this.refusal).hasValueSatisfying(refused -> {
            assertThat(refused.sqlState()).isEqualTo(sqlState);
            assertThat(refused.message()).startsWith(code + ":");
        });
    }

    @Then("the client transaction refuses its next statements with SQLSTATE {string} and error code {string}")
    public void itRefusesItsNextStatements(final String sqlState, final String code) {
        assertThat(this.transaction.failed()).isTrue();
        assertThat(ClientTransaction.ignoredUntilTheEnd().sqlState()).isEqualTo(sqlState);
        assertThat(ClientTransaction.ignoredUntilTheEnd().message()).startsWith(code + ":");
    }

    // [at -> scn~domain-client-transaction_chooses-the-mode-and-key-of-a-write~1]
    // [at -> scn~domain-client-transaction_keeps-only-the-session-setting-at-its-end~1]
    @Given("a client session that ran {string}")
    public void aSessionThatRan(final String statements) {
        for (final String statement : statements.split(";")) {
            step(this.transaction.set(ClientTransaction.setting(statement.strip()).orElseThrow(), true));
        }
    }

    @When("the client transaction reads the write {string}")
    public void itReadsTheWrite(final String statement) {
        final Optional<WriteModeMarker> marker = WriteModeMarker.read(statement).marker();
        this.mode = this.transaction.modeOf(marker);
        this.key = this.transaction.keyOf(marker);
    }

    @Then("the write is {string} with the idempotency key {string}")
    public void theWriteIs(final String mode, final String key) {
        assertThat(this.mode).isEqualTo(WriteMode.valueOf(mode));
        assertThat(this.key).isEqualTo(Optional.of(key).filter(value -> !value.isEmpty()));
    }

    // [at -> scn~domain-client-transaction_holds-writes-into-one-schema~1]
    @Given("a client transaction holding an asynchronous write into {string}")
    @When("the client transaction holds an asynchronous write into {string}")
    public void itHoldsAWriteInto(final String schema) {
        step(this.transaction.hold("rewind-bank", schema, SessionSearchPath.of(schema), Optional.empty(),
                new ClientTransaction.HeldWrite("INSERT INTO " + schema + ".t VALUES (1)", List.of())));
    }

    // [at -> scn~domain-client-transaction_keeps-log-writes-and-direct-writes-apart~1]
    @Given("a client transaction that holds a write for the log of {string}")
    @When("the client transaction holds a write for the log of {string}")
    public void itHoldsAWriteForTheLogOf(final String schema) {
        itHoldsAWriteInto(schema);
    }

    @Given("a client transaction that wrote straight to its database")
    @When("the client transaction writes straight to its database")
    public void itWritesStraightToItsDatabase() {
        step(this.transaction.writesDirectly());
    }

    @Then("the client transaction holds {int} writes into {string}")
    public void itHoldsWritesInto(final int count, final String schema) {
        assertThat(this.transaction.held()).hasValueSatisfying(held -> {
            assertThat(held.schema()).isEqualTo(schema);
            assertThat(held.writes()).hasSize(count);
        });
    }

    @Then("the client transaction refused the last with SQLSTATE {string} and error code {string}")
    public void itRefusedTheLast(final String sqlState, final String code) {
        itRefusesIt(sqlState, code);
    }

    // [at -> scn~domain-client-transaction_reads-how-a-statement-ends-its-transaction~1]
    @When("the client transaction reads the control of {string}")
    public void itReadsTheControlOf(final String statement) {
        this.control = ClientTransaction.control(statement);
    }

    @Then("the control is {string}")
    public void theControlIs(final String control) {
        assertThat(this.control).isEqualTo(ClientTransaction.Control.valueOf(control));
    }

    // [at -> scn~domain-client-transaction_refuses-an-unknown-write-mode~1]
    @When("the client session runs {string}")
    public void theSessionRuns(final String statement) {
        step(this.transaction.set(ClientTransaction.setting(statement).orElseThrow(), false));
    }

    @When("the client transaction ends")
    public void itEnds() {
        this.transaction = this.transaction.ended();
    }

    @Then("the client transaction holds no writes and no idempotency key")
    public void itHoldsNothing() {
        assertThat(this.transaction.held()).isEmpty();
        assertThat(this.transaction.localKey()).isEmpty();
    }

    @Then("the client transaction reads {string} as {string}")
    public void itReadsAs(final String statement, final String mode) {
        assertThat(this.transaction.modeOf(WriteModeMarker.read(statement).marker())).isEqualTo(WriteMode.valueOf(mode));
    }

    private void step(final ClientTransaction.Step step) {
        this.transaction = step.transaction();
        this.refusal = step.refusal();
    }
}
