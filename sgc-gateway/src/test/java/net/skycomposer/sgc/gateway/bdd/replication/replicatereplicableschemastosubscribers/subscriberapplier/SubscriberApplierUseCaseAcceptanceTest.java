package net.skycomposer.sgc.gateway.bdd.replication.replicatereplicableschemastosubscribers.subscriberapplier;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import org.awaitility.Awaitility;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter.ExclusiveWriteSubmitterUseCaseAcceptanceTest;

/**
 * The glue of {@code subscriber-applier} for an exclusive replicable virtual schema: Dana declares {@code bank} on
 * {@code rewind-bank} and {@code rewind-bank-copy} and creates its table through the gateway, the teller writes it,
 * and the apply of each database follows the schema's transaction log.
 */
public class SubscriberApplierUseCaseAcceptanceTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String TELLER = "teller";
    private static final int TRANSFERS = 3;

    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private final ExclusiveWriteSubmitterUseCaseAcceptanceTest submitter;
    private long before;

    SubscriberApplierUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final ExclusiveWriteSubmitterUseCaseAcceptanceTest submitter) {
        this.pinner = pinner;
        this.submitter = submitter;
    }

    @Given("schema {string} is declared exclusive replicable on {string} and {string} with table {string}")
    public void theSchemaIsDeclared(final String schema, final String reference, final String subscriber,
            final String table) throws SQLException {
        this.pinner.danaDeclaredTheSchema(schema, reference, subscriber);
        this.submitter.danaCreatedTheTable(table, "id uuid primary key, amount numeric, booked_at timestamptz");
        this.pinner.theWriterRoleHoldsTheWrites("bank_writer", table);
        this.pinner.tellerIsLoggedIn(reference);
    }

    // [at -> scn~replication.subscriber-applier-applies-the-log-to-every-database-of-an-exclusive-schema~1]
    @When("teller writes three transfers through the gateway")
    public void tellerWritesThreeTransfers() throws SQLException {
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        for (int amount = 1; amount <= TRANSFERS; amount++) {
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), " + amount
                            + ", now())");
            assertThat((Throwable) written.error()).isNull();
            assertThat(written.updateCount()).isEqualTo(1);
        }
    }

    // [at -> scn~replication.subscriber-applier-catches-up-a-database-that-was-down~1]
    @When("teller writes two transfers through the gateway, and {string} answers again")
    public void tellerWritesTwoTransfersAndItAnswersAgain(final String database) throws SQLException {
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        for (int amount = 1; amount <= 2; amount++) {
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), " + amount
                            + ", now())");
            assertThat((Throwable) written.error()).isNull();
        }
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE)).isEqualTo(this.before + 2);
        this.submitter.answersAgain(database);
    }

    @Then("{string} applies both transfers once, in log order, and holds the same rows as {string}")
    public void itCatchesUp(final String subscriber, final String reference) throws SQLException {
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(reference, subscriber, 2);
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied()).isEqualTo(this.before + 2);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT string_agg(amount::text, ',' ORDER BY xmin::text::bigint, amount) FROM bank.transfers"))
                .isEqualTo("1,2");
    }

    @Then("{string} and {string} applied them once each, in log order")
    public void bothAppliedThemInLogOrder(final String reference, final String subscriber) throws SQLException {
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(reference, subscriber, TRANSFERS);
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
                assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database)).as(database)
                        .isEqualTo(this.before + TRANSFERS);
            }
        });
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT string_agg(amount::text, ',' ORDER BY xmin::text::bigint, amount) FROM bank.transfers"))
                    .as(database).isEqualTo("1,2,3");
        }
    }

    @Then("each database's applied position moved in the same commit as its rows")
    public void thePositionMovedWithTheRows() throws SQLException {
        for (final String database : List.of(REFERENCE, SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                    "SELECT (SELECT position FROM " + TestProtocolConnector.APPLY_USER + ".apply_position"
                            + " WHERE schema_name = 'bank') - " + this.before + " || ' ' || count(*)"
                            + " FROM bank.transfers")).as(database).isEqualTo(TRANSFERS + " " + TRANSFERS);
        }
    }
}
