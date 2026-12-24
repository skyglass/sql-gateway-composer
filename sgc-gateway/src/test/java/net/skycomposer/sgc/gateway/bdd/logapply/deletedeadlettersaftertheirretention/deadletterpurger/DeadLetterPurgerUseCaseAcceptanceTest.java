package net.skycomposer.sgc.gateway.bdd.logapply.deletedeadlettersaftertheirretention.deadletterpurger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.awaitility.Awaitility;
import org.springframework.context.ApplicationContext;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.micrometer.core.instrument.MeterRegistry;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter.ExclusiveWriteSubmitterUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;
import net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterPurgerUseCase;

/**
 * The glue of {@code dead-letter-purger} on Rewind Bank's exclusive replicable virtual schema {@code bank}: the teller
 * writes a transfer twice under one ID, so the reference keeps the second as a dead letter, and a purger with the
 * scenario's short ages, on the gateway's own ports, deletes or counts it.
 */
public class DeadLetterPurgerUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String TELLER = "teller";

    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private final ApplicationContext application;
    private Duration retention = Duration.ofDays(7);
    private Duration alertAge = Duration.ofDays(3);
    private long deadLetterAt;
    private IllegalStateException refused;

    DeadLetterPurgerUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final ApplicationContext application) {
        this.pinner = pinner;
        this.application = application;
    }

    @Given("the dead-letter retention is {int} seconds")
    public void theRetentionIs(final int seconds) {
        this.retention = Duration.ofSeconds(seconds);
        this.alertAge = Duration.ofSeconds(1);
    }

    @Given("the dead-letter alert age is {int} second and the retention {int} minute")
    public void theAlertAgeIs(final int seconds, final int minutes) {
        this.alertAge = Duration.ofSeconds(seconds);
        this.retention = Duration.ofMinutes(minutes);
    }

    @Given("the transfer {int} became a dead letter of reference {string}")
    public void theTransferBecameADeadLetter(final int number, final String reference) throws SQLException {
        assertThat(reference).isEqualTo(REFERENCE);
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        final String insert = "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('"
                + String.format("00000000-0000-0000-0000-%012d", number) + "', " + number + ", now())";
        assertThat((Throwable) this.pinner.run(TELLER, insert).error()).isNull();
        assertThat(this.pinner.run(TELLER, insert).error().getSQLState()).isEqualTo("23505");
        this.deadLetterAt = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat(deadLetters(REFERENCE)).isEqualTo("1");
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(log()
                .exclusions(REFERENCE, "bank")).containsKey(this.deadLetterAt));
    }

    // [at -> scn~log-apply.dead-letter-purger-deletes-a-dead-letter-older-than-the-retention~1]
    // [at -> scn~log-apply.dead-letter-purger-counts-the-dead-letters-past-the-alert-age~1]
    @When("{int} seconds passed and the gateway purged its dead letters")
    public void theGatewayPurged(final int seconds) {
        Awaitility.await().pollDelay(Duration.ofSeconds(seconds)).atMost(Duration.ofSeconds(seconds + 5L))
                .until(() -> true);
        final DeadLetterPurgerUseCase.Purge purge = purger().purge();
        assertThat(purge.failures()).isEmpty();
    }

    // [at -> scn~log-apply.dead-letter-purger-refuses-an-alert-age-not-shorter-than-the-retention~1]
    @When("the gateway starts with the dead-letter alert age {int} days and the retention {int} days")
    public void theGatewayStartsWith(final int alertDays, final int retentionDays) {
        this.alertAge = Duration.ofDays(alertDays);
        this.retention = Duration.ofDays(retentionDays);
        try {
            purger();
        } catch (final IllegalStateException refusal) {
            this.refused = refusal;
        }
    }

    @Then("the table {string} of the apply schema holds no row of the transfer {int} on any database")
    public void theTableHoldsNoRow(final String table, final int number) throws SQLException {
        assertThat(table).isEqualTo("dead_letter");
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(deadLetters(database)).as(database).isEqualTo("0");
        }
    }

    @Then("the transaction log of schema {string} keeps no exclusion of the transfer {int}")
    public void theLogKeepsNoExclusion(final String schema, final int number) {
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(log()
                .exclusions(REFERENCE, schema)).doesNotContainKey(this.deadLetterAt));
    }

    @Then("the gauge {string} of reference {string} is {int}")
    public void theGaugeIs(final String gauge, final String reference, final int count) {
        assertThat(this.application.getBean(MeterRegistry.class).get(gauge).tag("reference", reference).gauge()
                .value()).isEqualTo(count);
    }

    @Then("the table {string} of the apply schema still holds the dead letter of the transfer {int}")
    public void theTableStillHolds(final String table, final int number) throws SQLException {
        assertThat(table).isEqualTo("dead_letter");
        assertThat(deadLetters(REFERENCE)).isEqualTo("1");
    }

    @Then("the start is refused with an error code that names both settings and its mitigation")
    public void theStartIsRefused() {
        assertThat((Throwable) this.refused).isNotNull();
        assertThat(this.refused.getMessage()).startsWith("E-SGC-183:")
                .contains("sgc.gateway.apply.dead-letter-alert-age", "sgc.gateway.apply.dead-letter-retention",
                        "Set sgc.gateway.apply.dead-letter-alert-age shorter");
        final Duration week = Duration.ofDays(7);
        final Duration longer = Duration.ofDays(8);
        assertThatThrownBy(() -> new DeadLetterPurgerUseCase.Ages(week, longer))
                .isInstanceOf(IllegalStateException.class);
    }

    private DeadLetterPurgerUseCase purger() {
        return new DeadLetterPurgerUseCase(log(), this.application.getBean(ReferenceLogAppliers.class),
                this.application.getBean(ExclusiveSchemaDatabases.class), this.application.getBean(ApplyMetrics.class),
                new DeadLetterPurgerUseCase.Ages(this.retention, this.alertAge), Clock.systemUTC());
    }

    private LoggedAsynchronousWrites log() {
        return this.application.getBean(LoggedAsynchronousWrites.class);
    }

    private String deadLetters(final String database) throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE", "SELECT count(*) FROM "
                + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE schema_name = 'bank' AND position = "
                + this.deadLetterAt);
    }
}
