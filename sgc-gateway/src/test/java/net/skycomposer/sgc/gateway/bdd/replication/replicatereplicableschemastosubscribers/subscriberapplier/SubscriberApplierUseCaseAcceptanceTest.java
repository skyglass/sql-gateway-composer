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
    private net.skycomposer.sgc.testsupport.CapturedLog halts;
    /** The transfer the DBA inserted into the copy by hand, which the scenario's end removes again; 0 for none. */
    private int handMade;
    private boolean refusedDuplicate;
    private String backedUp;
    private java.sql.Connection held;
    private ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written;
    private Duration answeredIn;

    SubscriberApplierUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final ExclusiveWriteSubmitterUseCaseAcceptanceTest submitter,
            final org.springframework.context.ApplicationContext application) {
        this.pinner = pinner;
        this.submitter = submitter;
        this.application = application;
    }

    @Given("a session of the DBA holds a lock on {string} of {string}")
    public void theDbaHoldsALock(final String table, final String database) throws SQLException {
        this.held = ReplicatedWritePinnerUseCaseAcceptanceTest.ownerSession(database);
        this.held.setAutoCommit(false);
        try (java.sql.Statement statement = this.held.createStatement()) {
            statement.execute("LOCK TABLE " + table + " IN EXCLUSIVE MODE");
        }
    }

    // [at -> scn~replication.subscriber-applier-answers-the-reference-before-a-lagging-subscriber~1]
    @When("teller writes a transfer synchronously through the gateway")
    public void tellerWritesSynchronously() throws SQLException {
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        final long start = System.nanoTime();
        this.written = this.pinner.run(TELLER, "INSERT INTO bank.transfers (id, amount, booked_at) VALUES "
                + "(gen_random_uuid(), 4242, now())");
        this.answeredIn = Duration.ofNanos(System.nanoTime() - start);
    }

    @Then("the write is answered within its deadline from the outcome of {string}")
    public void theWriteIsAnsweredFromTheReference(final String database) throws SQLException {
        assertThat((Throwable) this.written.error()).isNull();
        assertThat(this.written.updateCount()).isEqualTo(1);
        assertThat(this.answeredIn).isLessThan(this.application.getEnvironment()
                .getProperty("sgc.gateway.journal.synchronous-timeout", Duration.class, Duration.ofSeconds(30)));
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database)).isEqualTo(this.before + 1);
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER)).isEqualTo(this.before);
    }

    @Then("{string} applies the transfer once the lock is released")
    public void itAppliesOnceReleased(final String database) throws SQLException {
        this.held.rollback();
        this.held.close();
        this.held = null;
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(
                () -> ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database) == this.before + 1);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                "SELECT count(*) FROM bank.transfers WHERE amount = 4242")).isEqualTo("1");
    }

    @io.cucumber.java.After(order = 20_000)
    public void releaseTheLock() throws SQLException {
        if (this.held != null) {
            this.held.rollback();
            this.held.close();
            this.held = null;
        }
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
    public void theLogHalts() {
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

    /** The ID of the transfer with the number, the same on every database, so a copy can hold it by hand. */
    private static String transfer(final int number) {
        return String.format("00000000-0000-0000-0000-%012d", number);
    }

    @Given("the DBA inserted the transfer {int} into {string} of {string} by hand")
    public void theDbaInsertedTheTransferByHand(final int number, final String table, final String database)
            throws SQLException {
        this.halts = net.skycomposer.sgc.testsupport.CapturedLog.of("net.skycomposer");
        this.handMade = number;
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "INSERT INTO " + table
                + " (id, amount, booked_at) VALUES ('" + transfer(number) + "', " + number + ", now())",
                "SELECT count(*) FROM " + table);
    }

    // [at -> scn~replication.subscriber-applier-halts-a-database-at-a-failure-the-reference-did-not-have~1]
    @When("teller writes the transfers {int}, {int}, and {int} through the gateway")
    public void tellerWritesTheTransfers(final int first, final int second, final int third) throws SQLException {
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        for (final int number : List.of(first, second, third)) {
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('" + transfer(number) + "', "
                            + number + ", now())");
            assertThat((Throwable) written.error()).isNull();
        }
    }

    @Then("{string} applies all three")
    public void itAppliesAllThree(final String database) throws SQLException {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                        "SELECT string_agg(amount::text, ',' ORDER BY amount) FROM bank.transfers"))
                        .isEqualTo("11,12,13"));
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database)).isEqualTo(this.before + 3);
    }

    @Then("{string} applies the transfer {int}, keeps no dead letter, and stops before the transfer {int}")
    public void itStopsBeforeTheTransfer(final String database, final int applied, final int stoppedAt) {
        assertThat(List.of(applied, stoppedAt)).containsExactly(11, 12);
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database))
                        .isEqualTo(this.before + 1));
        Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
                    assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database))
                            .isEqualTo(this.before + 1);
                    assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                            "SELECT string_agg(amount::text, ',' ORDER BY amount) FROM bank.transfers"))
                            .isEqualTo("11,12");
                    assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                            "SELECT count(*) FROM " + TestProtocolConnector.APPLY_USER
                                    + ".dead_letter WHERE schema_name = 'bank' AND position > " + this.before))
                            .isEqualTo("0");
                });
    }

    @Then("the gateway logs a warning code naming {string}, schema {string}, the position of the transfer {int}, and SQLSTATE {string}, with its mitigation")
    public void theGatewayWarnsOfTheHalt(final String database, final String schema, final int number,
            final String sqlState) {
        assertThat(number).isEqualTo(12);
        final long position = this.before + 2;
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).until(() ->
                haltWarnings(database, schema, position, sqlState) == 1);
        Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .pollInterval(Duration.ofMillis(250)).until(() -> haltWarnings(database, schema, position, sqlState)
                        == 1);
    }

    private long haltWarnings(final String database, final String schema, final long position,
            final String sqlState) {
        return this.halts.messages().stream().filter(message -> message.startsWith("W-SGC-180:"))
                .filter(message -> message.contains("'" + database + "'") && message.contains("'" + schema + "'")
                        && message.contains("position " + position) && message.contains(sqlState)
                        && message.contains("removing a row written there by hand"))
                .count();
    }

    @Given("the DBA backed up {string}, and teller then wrote three transfers through the gateway")
    public void theDbaBackedUpAndTellerWroteThree(final String database) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.backedUp = ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT count(*) FROM bank.transfers");
        for (final int number : List.of(51, 52, 53)) {
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('" + transfer(number) + "', "
                            + number + ", now())");
            assertThat((Throwable) written.error()).isNull();
        }
    }

    @Given("every database applied them, and the write log's retention passed")
    public void everyDatabaseAppliedThemAndTheRetentionPassed() throws Exception {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE))
                        .isEqualTo(this.before + 3));
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied()).isEqualTo(this.before + 3);
        Awaitility.await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(this.application.getBean(net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.class)
                        .appliedPosition(REFERENCE, "bank")).isEqualTo(this.before + 3));
        net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.WriteLogRetentionProbe
                .passTheRetention(this.application);
    }

    // [at -> scn~replication.subscriber-applier-catches-up-a-database-restored-from-an-old-backup~1]
    @When("the DBA restores {string} from its backup")
    public void theDbaRestoresItFromItsBackup(final String database) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        final String apply = TestProtocolConnector.APPLY_USER;
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE", "BEGIN",
                "DELETE FROM bank.transfers WHERE id IN ('" + transfer(51) + "', '" + transfer(52) + "', '"
                        + transfer(53) + "')",
                "UPDATE " + apply + ".apply_position SET position = " + this.before + " WHERE schema_name = 'bank'",
                "DELETE FROM " + apply + ".apply_batch WHERE schema_name = 'bank' AND to_position > " + this.before,
                "DELETE FROM " + apply + ".dead_letter WHERE schema_name = 'bank' AND position > " + this.before,
                "SELECT count(*) FROM bank.transfers", "COMMIT")).as("the rows of the backup").isEqualTo(this.backedUp);
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE usename = '" + apply
                        + "' AND datname = current_database() AND pid <> pg_backend_pid()");
    }

    @Then("{string} applies the three transfers again once, in log order, and holds the same rows as {string}")
    public void itAppliesTheThreeAgain(final String database, final String reference) {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database))
                    .isEqualTo(this.before + 3);
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT string_agg(amount::text, ',' ORDER BY xmin::text::bigint, amount) FROM bank.transfers"
                            + " WHERE amount IN (51, 52, 53)")).isEqualTo("51,52,53");
        });
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(reference, database,
                Integer.parseInt(this.backedUp) + 3);
    }

    @Given("teller wrote five transfers through the gateway, and {string} refused the second as a dead letter")
    public void tellerWroteFiveTransfersAndTheSecondIsRefused(final String reference) throws SQLException {
        assertThat(reference).isEqualTo(REFERENCE);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE);
        for (final int number : List.of(21, 21, 23, 24, 25)) {
            final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                    "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('" + transfer(number) + "', "
                            + number + ", now())");
            if (this.refusedDuplicate) {
                assertThat((Throwable) written.error()).isNull();
            } else if (written.error() != null) {
                assertThat(written.error().getSQLState()).isEqualTo("23505");
                this.refusedDuplicate = true;
            }
        }
        assertThat(this.refusedDuplicate).as("the second transfer is refused").isTrue();
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(REFERENCE))
                        .isEqualTo(this.before + 5));
    }

    // [at -> scn~replication.subscriber-applier-catches-up-past-the-kept-outcomes~1]
    @When("the gateway instances restart from their snapshot, and {string} answers again")
    public void theInstancesRestartFromTheirSnapshot(final String database) throws SQLException {
        final net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.BufferedWriteLogPositions
                positions = this.application.getBean(
                        net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.BufferedWriteLogPositions
                                .class);
        positions.restore(positions.snapshot());
        this.submitter.answersAgain(database);
    }

    @Then("{string} applies the other four transfers once, in log order, and skips the second")
    public void itAppliesTheOtherFour(final String database) {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database))
                    .isEqualTo(this.before + 5);
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT string_agg(amount::text, ',' ORDER BY xmin::text::bigint, amount) FROM bank.transfers"))
                    .isEqualTo("21,23,24,25");
        });
    }

    @Then("{string} holds the same rows as {string}")
    public void itHoldsTheSameRows(final String database, final String reference) {
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(reference, database, 4);
    }

    @Given("{string} halted its apply of schema {string} before the transfer {int}")
    public void itHaltedBeforeTheTransfer(final String database, final String schema, final int number)
            throws SQLException {
        assertThat(List.of(database, schema, number)).containsExactly(SUBSCRIBER, "bank", 12);
        theSchemaIsDeclared(schema, REFERENCE, database, "bank.transfers");
        theDbaInsertedTheTransferByHand(number, "bank.transfers", database);
        tellerWritesTheTransfers(11, 12, 13);
        itAppliesAllThree(REFERENCE);
        itStopsBeforeTheTransfer(database, 11, number);
    }

    // [at -> scn~replication.subscriber-applier-resumes-a-halted-database~1]
    @When("the DBA removes the hand-made transfer {int} from {string}")
    public void theDbaRemovesTheHandMadeTransfer(final int number, final String database) throws SQLException {
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                "DELETE FROM bank.transfers WHERE id = '" + transfer(number) + "'", "SELECT count(*) FROM bank.transfers");
        this.handMade = 0;
    }

    @Then("{string} applies the transfers {int} and {int} once, in log order, and holds the same rows as {string}")
    public void itAppliesOnOnceRepaired(final String database, final int first, final int second,
            final String reference) {
        assertThat(List.of(first, second)).containsExactly(12, 13);
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.sameRows(reference, database, 3);
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(database))
                        .isEqualTo(this.before + 3));
    }

    @io.cucumber.java.After(order = 20_000)
    public void stopCapturing() throws SQLException {
        if (this.handMade != 0) {
            theDbaRemovesTheHandMadeTransfer(this.handMade, SUBSCRIBER);
            ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        }
        if (this.halts != null) {
            this.halts.close();
            this.halts = null;
        }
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
