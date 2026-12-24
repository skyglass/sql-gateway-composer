package net.skycomposer.sgc.gateway.bdd.logapply.retryadeadletterofthetransactionlog.deadletterretrier;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.awaitility.Awaitility;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter.ExclusiveWriteSubmitterUseCaseAcceptanceTest;

/**
 * The glue of {@code dead-letter-retrier} on Rewind Bank's exclusive replicable virtual schema {@code bank}: the teller
 * writes a transfer twice under one ID, so the reference keeps the second as a dead letter for its key violation; the
 * teller, a writer of the schema, retries it with {@code RETRY GATEWAY DEAD LETTER}, and the auditor, who may not write
 * it, is refused.
 */
public class DeadLetterRetrierUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String TELLER = "teller";
    private static final Duration SOON = Duration.ofSeconds(30);
    private static final Pattern RETRY = Pattern.compile("retried as the transaction '([^']+)', which");

    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private String deadLetter;
    private long deadLetterAt;
    private int transfer;
    private String retry;
    private ReplicatedWritePinnerUseCaseAcceptanceTest.Answer answer;
    private long positionBefore;

    DeadLetterRetrierUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner) {
        this.pinner = pinner;
    }

    @Given("the transfer {int} is a dead letter of reference {string} for a key violation")
    public void theTransferIsADeadLetter(final int number, final String reference) throws SQLException {
        assertThat(reference).isEqualTo(REFERENCE);
        this.transfer = number;
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat((Throwable) this.pinner.run(TELLER, insert(number)).error()).isNull();
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer refused = this.pinner.run(TELLER, insert(number));
        assertThat((Throwable) refused.error()).isNotNull();
        assertThat(refused.error().getSQLState()).isEqualTo("23505");
        this.deadLetterAt = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.deadLetter = deadLetterColumn("transaction_id", this.deadLetterAt);
        assertThat(this.deadLetter).isNotNull();
    }

    @Given("the DBA removed the row that caused the violation on every database")
    public void theDbaRemovedTheRow() throws SQLException {
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "DELETE FROM bank.transfers WHERE id = '" + id(this.transfer) + "'");
        }
    }

    @Given("teller retried the repaired dead letter of the transfer {int} and every database applied it")
    public void tellerRetriedTheRepairedDeadLetter(final int number) throws SQLException {
        theTransferIsADeadLetter(number, REFERENCE);
        theDbaRemovedTheRow();
        tellerRetries(TELLER, number);
        theTransferIsInOnce(number, "bank.transfers", REFERENCE, SUBSCRIBER);
        this.positionBefore = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
    }

    // [at -> scn~log-apply.dead-letter-retrier-applies-a-repaired-dead-letter-once-on-every-database~1]
    // [at -> scn~log-apply.dead-letter-retrier-keeps-a-failed-retry-as-a-dead-letter-of-its-own~1]
    @When("teller, a writer of schema {string}, runs {string} for the transfer {int}")
    public void aWriterRetries(final String schema, final String statement, final int number) throws SQLException {
        assertThat(List.of(schema, statement)).containsExactly("bank", "RETRY GATEWAY DEAD LETTER");
        tellerRetries(TELLER, number);
    }

    // [at -> scn~log-apply.dead-letter-retrier-adds-nothing-on-a-second-retry~1]
    @When("teller runs {string} for the transfer {int} again")
    public void tellerRetriesAgain(final String statement, final int number) {
        assertThat(statement).isEqualTo("RETRY GATEWAY DEAD LETTER");
        this.answer = retryAs(TELLER);
    }

    // [at -> scn~log-apply.dead-letter-retrier-refuses-a-login-that-may-not-write-the-schema~1]
    @When("auditor runs {string} for the transfer {int}")
    public void auditorRetries(final String statement, final int number) throws SQLException {
        assertThat(statement).isEqualTo("RETRY GATEWAY DEAD LETTER");
        this.positionBefore = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.answer = retryAs("auditor");
    }

    @Then("the transfer {int} is in {string} once on {string} and on {string}")
    public void theTransferIsInOnce(final int number, final String table, final String reference,
            final String subscriber) throws SQLException {
        assertThat(List.of(table, reference, subscriber)).containsExactly("bank.transfers", REFERENCE, SUBSCRIBER);
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
                assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                        "SELECT count(*) FROM bank.transfers WHERE id = '" + id(number) + "'")).as(database)
                        .isEqualTo("1");
            }
        });
    }

    @Then("{string} of the dead letter names the retry's transaction ID")
    public void theOutcomeNamesTheRetry(final String statement) {
        assertThat(statement).isEqualTo("SHOW GATEWAY OUTCOME");
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer shown = this.pinner.run(TELLER,
                "SHOW GATEWAY OUTCOME '" + this.deadLetter + "'");
        assertThat((Throwable) shown.error()).isNull();
        assertThat(shown.rows()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("state", "dead letter").containsEntry("retried_as", this.retry);
        });
    }

    @Then("the answer names the first retry's transaction ID")
    public void theAnswerNamesTheFirstRetry() {
        assertThat((Throwable) this.answer.error()).isNull();
        assertThat(retryOf(this.answer)).isEqualTo(this.retry);
    }

    @Then("the transaction log of schema {string} holds no new transaction")
    public void theLogHoldsNoNewTransaction(final String schema) {
        assertThat(schema).isEqualTo("bank");
        Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE))
                                .isEqualTo(this.positionBefore));
    }

    @Then("the retry is a dead letter of its own with SQLSTATE {string}")
    public void theRetryIsADeadLetterOfItsOwn(final String sqlState) throws SQLException {
        final long retried = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat(retried).isEqualTo(this.deadLetterAt + 1);
        assertThat(deadLetterColumn("transaction_id", retried)).isEqualTo(this.retry);
        assertThat(deadLetterColumn("sqlstate", retried)).isEqualTo(sqlState);
    }

    @Then("the dead letter of the transfer {int} is unchanged")
    public void theDeadLetterIsUnchanged(final int number) throws SQLException {
        assertThat(number).isEqualTo(this.transfer);
        assertThat(deadLetterColumn("transaction_id", this.deadLetterAt)).isEqualTo(this.deadLetter);
        assertThat(deadLetterColumn("sqlstate", this.deadLetterAt)).isEqualTo("23505");
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE, "RESET ROLE",
                "SELECT count(*) FROM " + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE schema_name = 'bank' "
                        + "AND transaction_id = '" + this.deadLetter + "'")).isEqualTo("1");
    }

    @Then("the retry is refused with SQLSTATE {string}, and the transaction log of schema {string} holds no new transaction")
    public void theRetryIsRefused(final String sqlState, final String schema) {
        assertThat((Throwable) this.answer.error()).isNotNull();
        assertThat(this.answer.error().getSQLState()).isEqualTo(sqlState);
        theLogHoldsNoNewTransaction(schema);
    }

    private void tellerRetries(final String who, final int number) {
        assertThat(number).isEqualTo(this.transfer);
        this.answer = retryAs(who);
        assertThat((Throwable) this.answer.error()).isNull();
        this.retry = retryOf(this.answer);
    }

    private ReplicatedWritePinnerUseCaseAcceptanceTest.Answer retryAs(final String who) {
        return this.pinner.run(who, "RETRY GATEWAY DEAD LETTER '" + this.deadLetter + "'");
    }

    private static String retryOf(final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer answer) {
        assertThat((Throwable) answer.warning()).as("the retry's warning").isNotNull();
        assertThat(answer.warning().getMessage()).startsWith("W-SGC-182:");
        final Matcher found = RETRY.matcher(answer.warning().getMessage());
        assertThat(found.find()).isTrue();
        return found.group(1);
    }

    private static String insert(final int number) {
        return "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('" + id(number) + "', " + number
                + ", now())";
    }

    private static String id(final int number) {
        return String.format("00000000-0000-0000-0000-%012d", number);
    }

    private static String deadLetterColumn(final String column, final long position) throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE, "RESET ROLE", "SELECT " + column
                + " FROM " + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE schema_name = 'bank' AND position = "
                + position);
    }
}
