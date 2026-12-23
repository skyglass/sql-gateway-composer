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
    private final org.springframework.context.ApplicationContext application;
    private long before;
    private long term;
    private String batchesBefore;
    private net.skycomposer.sgc.database.spi.LogApplier.BatchApplied formerApply;
    private String formerTransaction;
    private java.nio.file.Path chunk;
    private byte[] chunkContent;
    private long chunkPosition;
    /** The amount of a transfer of the chunk, unique to the scenario, which finds the chunk's object. */
    private String marker;

    SubscriberApplierUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final ExclusiveWriteSubmitterUseCaseAcceptanceTest submitter,
            final org.springframework.context.ApplicationContext application) {
        this.pinner = pinner;
        this.submitter = submitter;
        this.application = application;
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

    @Given("a new leader applied the log of schema {string} on {string} with a higher term")
    public void aNewLeaderApplied(final String schema, final String database) throws SQLException {
        assertThat(List.of(schema, database)).containsExactly("bank", SUBSCRIBER);
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 1, now())");
        assertThat((Throwable) written.error()).isNull();
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(REFERENCE, SUBSCRIBER, 1);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.term = Long.parseLong(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT term FROM " + TestProtocolConnector.APPLY_USER + ".apply_position WHERE schema_name = 'bank'"));
        assertThat(this.term).as("the leader's term on %s", SUBSCRIBER).isPositive();
        this.batchesBefore = batches();
    }

    // [at -> scn~replication.subscriber-applier-fences-a-former-leaders-apply~1]
    @When("the former leader's apply commits a transaction on {string}")
    public void theFormerLeaderApplies(final String database) throws Exception {
        assertThat(database).isEqualTo(SUBSCRIBER);
        this.formerTransaction = java.util.UUID.randomUUID().toString();
        try (net.skycomposer.sgc.database.spi.LogApplier.ApplySession session = this.application
                .getBean(net.skycomposer.sgc.gateway.ReferenceLogAppliers.class).open(SUBSCRIBER).orElseThrow()) {
            final long position = session.position("bank");
            this.formerApply = session.apply(new net.skycomposer.sgc.database.spi.LogApplier.Batch("bank",
                    this.term - 1, List.of(new net.skycomposer.sgc.database.spi.LogApplier.Member(position + 1,
                            this.formerTransaction, java.util.Optional.empty(), "bank, public",
                            List.of(new net.skycomposer.sgc.database.spi.LogApplier.Write("INSERT INTO bank.transfers"
                                    + " (id, amount, booked_at) VALUES (gen_random_uuid(), 777, now())", List.of())),
                            java.util.Optional.empty())), true));
        }
    }

    @Then("it changes no row and records nothing, and it stops as fenced")
    public void itChangesNothing() throws SQLException {
        assertThat(this.formerApply.members()).isEmpty();
        assertThat(this.formerApply.stop()).hasValueSatisfying(stop -> assertThat(stop.kind())
                .isEqualTo(net.skycomposer.sgc.database.spi.LogApplier.StopKind.FENCED));
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT count(*) || ' ' || count(*) FILTER (WHERE amount = 777) FROM bank.transfers"))
                .isEqualTo("1 0");
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER)).isEqualTo(this.before);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT term FROM " + TestProtocolConnector.APPLY_USER + ".apply_position WHERE schema_name = 'bank'"))
                .isEqualTo(String.valueOf(this.term));
        assertThat(batches()).isEqualTo(this.batchesBefore);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT count(*) FROM " + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE transaction_id = '"
                        + this.formerTransaction + "'")).isEqualTo("0");
    }

    private static String batches() throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT count(*) || ' ' || coalesce(max(to_position), 0) FROM " + TestProtocolConnector.APPLY_USER
                        + ".apply_batch WHERE schema_name = 'bank'");
    }

    @io.cucumber.java.After
    public void restoreTheChunk() throws java.io.IOException {
        if (this.chunk != null && (!java.nio.file.Files.exists(this.chunk)
                || !java.util.Arrays.equals(java.nio.file.Files.readAllBytes(this.chunk), this.chunkContent))) {
            java.nio.file.Files.write(this.chunk, this.chunkContent);
            Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                    .until(() -> logs().halts().isEmpty());
        }
    }

    @Given("teller wrote two transfers that the log holds in one chunk")
    public void tellerWroteTwoTransfersInOneChunk() throws SQLException, java.io.IOException {
        this.submitter.theDatabaseDoesNotAnswer(SUBSCRIBER);
        try (java.sql.Connection teller = this.pinner.login(TELLER)) {
            teller.setAutoCommit(false);
            try (java.sql.Statement statement = teller.createStatement()) {
                this.marker = String.valueOf(100_000 + new java.util.Random().nextInt(800_000));
                for (final String amount : List.of("1", this.marker)) {
                    statement.executeUpdate("INSERT INTO bank.transfers (id, amount, booked_at) VALUES "
                            + "(gen_random_uuid(), " + amount + ", now())");
                }
            }
            teller.commit();
        }
        this.chunkPosition = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        final java.nio.file.Path directory = java.nio.file.Path.of(this.application.getEnvironment()
                .getRequiredProperty("sgc.gateway.object-storage.directory"));
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(directory)) {
            this.chunk = files.filter(java.nio.file.Files::isRegularFile).filter(file -> holds(file, this.marker))
                    .findFirst().orElseThrow();
        }
        this.chunkContent = java.nio.file.Files.readAllBytes(this.chunk);
    }

    // [at -> scn~replication.subscriber-applier-halts-at-a-damaged-chunk~1]
    @When("the chunk is {word} in the object storage before {string} applied it")
    public void theChunkIsDamaged(final String damage, final String database) throws SQLException,
            java.io.IOException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        if ("removed".equals(damage)) {
            java.nio.file.Files.delete(this.chunk);
        } else {
            assertThat(damage).isEqualTo("changed");
            final String changed = new String(this.chunkContent, java.nio.charset.StandardCharsets.ISO_8859_1)
                    .replace(this.marker, "9" + this.marker.substring(1));
            java.nio.file.Files.write(this.chunk, changed.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        this.submitter.answersAgain(SUBSCRIBER);
    }

    @Then("the log halts at the chunk's first position, and no database applies an entry at or after it")
    public void theLogHalts() throws SQLException {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(logs().halts()).singleElement().asString().startsWith("E-SGC-177:")
                        .contains("'bank'").contains("position " + this.chunkPosition));
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer later = this.pinner.run(TELLER, "/* sgc: async */ "
                + "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 8103, now())");
        assertThat((Throwable) later.error()).isNull();
        Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
                    assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                            "SELECT count(*) FROM bank.transfers")).isEqualTo("0");
                    assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER))
                            .isLessThan(this.chunkPosition);
                    assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(REFERENCE,
                            "SELECT count(*) FILTER (WHERE amount = 8103) FROM bank.transfers")).isEqualTo("0");
                });
    }

    @Then("the gateway's readiness names schema {string} and the chunk's first position")
    public void theReadinessNamesTheHalt(final String schema) {
        final org.springframework.boot.health.contributor.Health health = this.application.getBean(
                "exclusiveSchemasHealthIndicator", org.springframework.boot.health.contributor.HealthIndicator.class)
                .health();
        assertThat(health.getStatus()).isEqualTo(org.springframework.boot.health.contributor.Status.DOWN);
        assertThat(health.getDetails().toString()).contains("E-SGC-177").contains("'" + schema + "'")
                .contains("position " + this.chunkPosition);
    }

    @Then("once the chunk is restored, the log goes on and {string} catches up")
    public void theLogGoesOn(final String subscriber) throws java.io.IOException {
        java.nio.file.Files.write(this.chunk, this.chunkContent);
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
                .until(() -> logs().halts().isEmpty());
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(REFERENCE, subscriber, 3);
    }

    private net.skycomposer.sgc.gateway.LoggedAsynchronousWrites logs() {
        return this.application.getBean(net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.class);
    }

    private static boolean holds(final java.nio.file.Path file, final String text) {
        try {
            return new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1)
                    .contains(text);
        } catch (final java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }
}
