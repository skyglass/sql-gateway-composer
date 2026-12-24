package net.skycomposer.sgc.gateway.bdd.logapply.applyeachtransactionexactlyonce.exactlyonceapplier;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.awaitility.Awaitility;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.bdd.statementintake.keepreplicatedwritesthesameoneverydatabase.replicatedwritepinner.ReplicatedWritePinnerUseCaseAcceptanceTest;
import net.skycomposer.sgc.gateway.bdd.statementintake.writeanexclusivereplicablevirtualschemathroughitstransactionlog.exclusivewritesubmitter.ExclusiveWriteSubmitterUseCaseAcceptanceTest;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The glue of {@code exactly-once-applier} on Rewind Bank's exclusive replicable virtual schema {@code bank}: the
 * teller writes transfers through the gateway, identified by their amounts, and the apply of {@code rewind-bank-copy}
 * applies each of them once, also after a failed commit, a stopped instance, and an apply by a former leader. The
 * instance group's leader of the test context plays both instances: a stopped instance is its apply session ended by
 * the DBA, so the next run reads the applied position from the database, as a new leader does.
 */
public class ExactlyOnceApplierUseCaseAcceptanceTest {
    private static final String SUBSCRIBER = TestProtocolConnector.SUBSCRIBER;
    private static final String TELLER = "teller";
    private static final Duration SOON = Duration.ofSeconds(30);

    private final ReplicatedWritePinnerUseCaseAcceptanceTest pinner;
    private final org.springframework.context.ApplicationContext application;
    /** Whether {@code rewind-bank-copy} refuses connections, which stops the instance applying it. */
    private boolean stopped;
    private long before;
    private long afterThirteen;
    private long term;
    private String batchesBefore;
    private LogApplier.BatchApplied formerApply;
    private String cause = "";
    private long positionAtStop;
    private long deadLetterAt;
    private String repeated;

    ExactlyOnceApplierUseCaseAcceptanceTest(final ReplicatedWritePinnerUseCaseAcceptanceTest pinner,
            final org.springframework.context.ApplicationContext application) {
        this.pinner = pinner;
        this.application = application;
    }

    /** Lets {@code rewind-bank-copy} answer again before the schema's cleanup drops it there. */
    @After(order = 20_000)
    public void releaseTheCopy() throws SQLException {
        release();
    }

    @Given("the teller wrote transfer {int} through the gateway")
    public void theTellerWroteTransfer(final int amount) throws SQLException {
        if (this.before == 0) {
            this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER);
        }
        write(amount);
    }

    /**
     * Writes transfers 11 to 13 and waits until both databases applied them; then {@code rewind-bank-copy} refuses
     * connections and its apply sessions end, which stops the instance applying it right after its commit of 13, so
     * transfers 14 and 15 are applied on {@code rewind-bank} only.
     */
    @Given("the teller wrote transfers {int} to {int} through the gateway")
    public void theTellerWroteTransfers(final int first, final int last) throws SQLException {
        assertThat(List.of(first, last)).containsExactly(11, 15);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER);
        for (int amount = 11; amount <= 13; ++amount) {
            write(amount);
        }
        this.afterThirteen = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.stopped = true;
        asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS false",
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '"
                        + TestProtocolConnector.APPLY_USER + "' AND datname = '"
                        + TestProtocolConnector.SUBSCRIBER_DATABASE + "'");
        write(14);
        write(15);
    }

    @Given("the next commit of the apply on {string} fails transiently once")
    public void theNextCommitFailsOnce(final String database) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER);
        ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "CREATE SEQUENCE bank.commit_attempt",
                "CREATE FUNCTION bank.fail_the_first_commit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                        + "IF nextval('bank.commit_attempt') = 1 THEN RAISE EXCEPTION 'serialization failure' "
                        + "USING ERRCODE = '40001'; END IF; RETURN NULL; END $$",
                "CREATE CONSTRAINT TRIGGER fail_the_first_commit AFTER INSERT ON bank.transfers "
                        + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bank.fail_the_first_commit()");
    }

    @Given("instance {string} stopped right after {string} committed transfers {int} to {int}")
    public void theInstanceStopped(final String instance, final String database, final int first, final int last)
            throws SQLException {
        assertThat(List.of(instance, database)).containsExactly("gw-1", SUBSCRIBER);
        assertThat(List.of(first, last)).containsExactly(11, 13);
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition("rewind-bank"))
                .isEqualTo(this.afterThirteen + 2);
        assertThat(this.stopped).isTrue();
    }

    @Given("instance {string}, the new leader, applied transfer {int}")
    public void theNewLeaderApplied(final String instance, final int amount) throws SQLException {
        assertThat(instance).isEqualTo("gw-2");
        final long applied = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat(applied).isGreaterThan(this.before);
        assertThat(count(amount)).isEqualTo("1");
        this.term = Long.parseLong(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT term FROM " + TestProtocolConnector.APPLY_USER + ".apply_position WHERE schema_name = 'bank'"));
        this.batchesBefore = batches();
    }

    // [at -> scn~log-apply.exactly-once-applier-rolls-back-position-with-failed-commit~1]
    @When("the apply runs twice")
    public void theApplyRunsTwice() {
        Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            assertThat(attempts()).isGreaterThanOrEqualTo(2);
            assertThat(count(11)).isEqualTo("1");
        });
    }

    // [at -> scn~log-apply.exactly-once-applier-takes-over-after-instance-stop~1]
    // [at -> scn~log-apply.exactly-once-applier-records-a-run-after-a-crash~1]
    @When("instance {string}, the new leader, runs the apply")
    public void theNewLeaderRuns(final String instance) throws SQLException {
        assertThat(instance).isEqualTo("gw-2");
        release();
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
    }

    // [at -> scn~log-apply.exactly-once-applier-fences-former-apply-master~1]
    @When("instance {string}, still assuming it leads, applies transfer {int}")
    public void theFormerLeaderApplies(final String instance, final int amount) throws Exception {
        assertThat(instance).isEqualTo("gw-1");
        try (LogApplier.ApplySession session = this.application.getBean(ReferenceLogAppliers.class).open(SUBSCRIBER)
                .orElseThrow()) {
            final long position = session.position("bank");
            this.formerApply = session.apply(new LogApplier.Batch("bank", this.term - 1, List.of(new LogApplier.Member(
                    position, java.util.UUID.randomUUID().toString(), Optional.empty(), "bank, public",
                    List.of(new LogApplier.Write("INSERT INTO bank.transfers (id, amount, booked_at) VALUES "
                            + "(gen_random_uuid(), " + amount + ", now())", List.of())), Optional.empty())), true));
        }
    }

    @Then("{string} holds transfer {int} once")
    public void theCopyHoldsTheTransferOnce(final String database, final int amount) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        assertThat(count(amount)).isEqualTo("1");
    }

    @Then("the applied position of {string} is the position of transfer {int}")
    public void theAppliedPositionIsThatOfTheTransfer(final String database, final int amount) throws SQLException {
        assertThat(List.of(database, amount)).containsExactly(SUBSCRIBER, 11);
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied()).isEqualTo(this.before + 1);
        assertThat(attempts()).as("the commit that failed, then the one that applied").isEqualTo(2);
    }

    @Then("the apply executed transfers {int} and {int} only on {string}")
    public void theApplyExecutedOnly(final int first, final int second, final String database) throws SQLException {
        assertThat(List.of(first, second, database)).containsExactly(14, 15, SUBSCRIBER);
        assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT coalesce(sum(applied), 0) || ' ' || coalesce(min(from_position), 0) FROM "
                        + TestProtocolConnector.APPLY_USER + ".apply_batch WHERE schema_name = 'bank' AND to_position > "
                        + this.afterThirteen)).isEqualTo("2 " + this.afterThirteen);
    }

    @Then("{string} holds each of transfers {int} to {int} once")
    public void theCopyHoldsEachOnce(final String database, final int first, final int last) throws SQLException {
        assertThat(List.of(database, first, last)).containsExactly(SUBSCRIBER, 11, 15);
        assertThat(amounts()).isEqualTo("11,12,13,14,15");
    }

    @Then("the apply of instance {string} is rolled back")
    public void theFormerApplyIsRolledBack(final String instance) throws SQLException {
        assertThat(instance).isEqualTo("gw-1");
        assertThat(this.formerApply.members()).isEmpty();
        assertThat(this.formerApply.stop()).hasValueSatisfying(stop -> assertThat(stop.kind())
                .isEqualTo(LogApplier.StopKind.FENCED));
        assertThat(batches()).isEqualTo(this.batchesBefore);
    }

    @Then("the recorded batches of {string} cover each of transfers {int} to {int} once, with no gap")
    public void theRecordedBatchesCoverEachOnce(final String database, final int first, final int last)
            throws SQLException {
        assertThat(List.of(database, first, last)).containsExactly(SUBSCRIBER, 11, 15);
        final String ranges = ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT string_agg(from_position || '-' || to_position, ',' ORDER BY to_position) FROM "
                        + TestProtocolConnector.APPLY_USER + ".apply_batch WHERE schema_name = 'bank' AND to_position > "
                        + this.before);
        final List<long[]> batches = new ArrayList<>();
        for (final String range : ranges.split(",")) {
            batches.add(new long[] {Long.parseLong(range.split("-")[0]), Long.parseLong(range.split("-")[1])});
        }
        assertThat(batches.getFirst()[0]).as("the first batch of %s", ranges).isEqualTo(this.before);
        for (int next = 1; next < batches.size(); ++next) {
            assertThat(batches.get(next)[0]).as("the batches %s", ranges).isEqualTo(batches.get(next - 1)[1]);
        }
        assertThat(batches.getLast()[1]).as("the last batch of %s", ranges).isEqualTo(this.before + 5);
    }

    // [at -> scn~log-apply.exactly-once-applier-makes-no-dead-letter-of-an-outage~1]
    @Given("the apply on {string} stops because {}")
    public void theApplyStopsBecause(final String database, final String cause) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        this.cause = cause;
        if (cause.equals("the database does not answer")) {
            stopTheCopy();
        } else {
            assertThat(cause).isEqualTo("a former leader applies a transfer the copy would refuse");
            this.term = currentTerm(SUBSCRIBER);
        }
    }

    @When("the teller writes transfer {int} through the gateway")
    public void theTellerWritesTransfer(final int amount) throws Exception {
        write(amount);
        if (this.stopped) {
            return;
        }
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        final String id = ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT id FROM bank.transfers WHERE amount = " + amount);
        try (LogApplier.ApplySession session = this.application.getBean(ReferenceLogAppliers.class).open(SUBSCRIBER)
                .orElseThrow()) {
            this.positionAtStop = session.position("bank");
            this.formerApply = session.apply(new LogApplier.Batch("bank", this.term - 1, List.of(new LogApplier.Member(
                    this.positionAtStop + 1, java.util.UUID.randomUUID().toString(), Optional.empty(),
                    "bank, public", List.of(new LogApplier.Write("INSERT INTO bank.transfers (id, amount, booked_at) "
                            + "VALUES ('" + id + "', " + amount + ", now())", List.of())), Optional.empty())), true));
        }
    }

    @Then("the stopped apply keeps no dead letter on {string} and does not move its applied position")
    public void theStoppedApplyKeepsNoDeadLetter(final String database) throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        if (this.stopped) {
            final net.skycomposer.sgc.gateway.LoggedAsynchronousWrites log = this.application
                    .getBean(net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.class);
            Awaitility.await().atMost(SOON).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                    assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition("rewind-bank"))
                            .isEqualTo(this.before + 1));
            Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                    .pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                            assertThat(log.appliedPosition("rewind-bank", "bank")).isEqualTo(this.before));
            return;
        }
        assertThat(this.formerApply.members()).isEmpty();
        assertThat(this.formerApply.stop()).hasValueSatisfying(stop -> assertThat(stop.kind())
                .isEqualTo(LogApplier.StopKind.FENCED));
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.appliedPosition(SUBSCRIBER))
                .isEqualTo(this.positionAtStop);
        assertThat(deadLetters(SUBSCRIBER, this.before)).isEqualTo("0");
    }

    @Then("once {}, {string} holds transfer {int} once and no dead letter of it")
    public void onceRecoveredItHoldsTheTransferOnce(final String recovery, final String database, final int amount)
            throws SQLException {
        assertThat(database).isEqualTo(SUBSCRIBER);
        assertThat(recovery).isEqualTo(this.cause.equals("the database does not answer")
                ? "the database answers again" : "the leader applies the log");
        release();
        ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat(count(amount)).isEqualTo("1");
        assertThat(deadLetters(SUBSCRIBER, this.before)).isEqualTo("0");
    }

    @Given("teller wrote a transfer that {string} refuses with a key violation")
    public void tellerWroteARefusedTransfer(final String reference) throws SQLException {
        assertThat(reference).isEqualTo("rewind-bank");
        this.before = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        final String insert = "INSERT INTO bank.transfers (id, amount, booked_at) VALUES "
                + "('00000000-0000-0000-0000-000000000031', 31, now())";
        assertThat((Throwable) this.pinner.run(TELLER, insert).error()).isNull();
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer refused = this.pinner.run(TELLER, insert);
        assertThat((Throwable) refused.error()).isNotNull();
        assertThat(refused.error().getSQLState()).isEqualTo("23505");
        this.deadLetterAt = ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied();
        assertThat(this.deadLetterAt).isEqualTo(this.before + 2);
        this.repeated = insert;
    }

    @Given("the gateway instance stopped after the dead letter was committed and before its outcome was recorded")
    public void theInstanceStoppedAfterTheDeadLetter() throws SQLException {
        assertThat(deadLetterAt("rewind-bank", this.deadLetterAt)).isEqualTo("1");
        this.term = currentTerm("rewind-bank");
    }

    // [at -> scn~log-apply.exactly-once-applier-keeps-a-repeated-dead-letter-once~1]
    @When("the next leader applies the log again from before the dead letter")
    public void theNextLeaderAppliesAgain() throws Exception {
        try (LogApplier.ApplySession session = this.application.getBean(ReferenceLogAppliers.class).open("rewind-bank")
                .orElseThrow()) {
            this.formerApply = session.apply(new LogApplier.Batch("bank", this.term, List.of(new LogApplier.Member(
                    this.deadLetterAt, java.util.UUID.randomUUID().toString(), Optional.empty(), "bank, public",
                    List.of(new LogApplier.Write(this.repeated, List.of())), Optional.empty())), true));
        }
        write(32);
    }

    @Then("the transfer has one dead letter on {string}, and the transfers after it are applied once")
    public void theTransferHasOneDeadLetter(final String reference) throws SQLException {
        assertThat(reference).isEqualTo("rewind-bank");
        assertThat(this.formerApply.members()).extracting(LogApplier.MemberApplied::outcome)
                .containsExactly(LogApplier.Outcome.ALREADY_APPLIED);
        assertThat(deadLetterAt("rewind-bank", this.deadLetterAt)).isEqualTo("1");
        assertThat(ExclusiveWriteSubmitterUseCaseAcceptanceTest.awaitBothApplied()).isEqualTo(this.deadLetterAt + 1);
        for (final String database : List.of("rewind-bank", SUBSCRIBER)) {
            assertThat(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database,
                    "SELECT count(*) FILTER (WHERE amount = 31) || ' ' || count(*) FILTER (WHERE amount = 32) "
                            + "FROM bank.transfers")).as("transfers 31 and 32 on %s", database).isEqualTo("1 1");
        }
    }

    private void stopTheCopy() throws SQLException {
        this.stopped = true;
        asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS false",
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '"
                        + TestProtocolConnector.APPLY_USER + "' AND datname = '"
                        + TestProtocolConnector.SUBSCRIBER_DATABASE + "'");
    }

    private static long currentTerm(final String database) throws SQLException {
        return Long.parseLong(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                "SELECT term FROM " + TestProtocolConnector.APPLY_USER + ".apply_position WHERE schema_name = 'bank'"));
    }

    private static String deadLetters(final String database, final long after) throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                "SELECT count(*) FROM " + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE schema_name = 'bank' "
                        + "AND position > " + after);
    }

    private static String deadLetterAt(final String database, final long position) throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(database, "RESET ROLE",
                "SELECT count(*) FROM " + TestProtocolConnector.APPLY_USER + ".dead_letter WHERE schema_name = 'bank' "
                        + "AND position = " + position);
    }

    private void write(final int amount) {
        final ReplicatedWritePinnerUseCaseAcceptanceTest.Answer written = this.pinner.run(TELLER,
                "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), " + amount + ", now())");
        assertThat((Throwable) written.error()).as("transfer %s", amount).isNull();
    }

    private void release() throws SQLException {
        if (this.stopped) {
            asSuperuser("ALTER DATABASE " + TestProtocolConnector.SUBSCRIBER_DATABASE + " WITH ALLOW_CONNECTIONS true");
            this.stopped = false;
        }
    }

    /** Runs statements as the superuser on the reference database, which also reaches {@code rewind-bank-copy}. */
    private static void asSuperuser(final String... statements) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        try (Connection superuser = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword()); Statement statement = superuser.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String count(final int amount) throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT count(*) FROM bank.transfers WHERE amount = " + amount);
    }

    private static String amounts() throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT string_agg(amount::text, ',' ORDER BY amount) FROM bank.transfers WHERE amount BETWEEN 11 AND 15");
    }

    private static long attempts() throws SQLException {
        return Long.parseLong(ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER,
                "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM bank.commit_attempt"));
    }

    private static String batches() throws SQLException {
        return ReplicatedWritePinnerUseCaseAcceptanceTest.asOwner(SUBSCRIBER, "RESET ROLE",
                "SELECT count(*) || ' ' || coalesce(max(to_position), 0) FROM " + TestProtocolConnector.APPLY_USER
                        + ".apply_batch WHERE schema_name = 'bank'");
    }

}
