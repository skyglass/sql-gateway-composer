package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

/**
 * The rules of {@link LongRead} and {@link LongReadAdmission} ({@code dom~long-read~1}), on domain objects and without
 * Spring: the glue keeps a login's reads and the time, as the runner does.
 */
public class LongReadDomainAcceptanceTest {
    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");
    private static final String INSTANCE = "gw-1";

    private LongReadAdmission admission;
    private Duration timeToLive;
    private final List<LongRead> reads = new ArrayList<>();
    private boolean roleChanged;
    private Duration statementTimeout;
    private LongReadAdmission.KeptLogin login = new LongReadAdmission.KeptLogin.Password();
    private LongRead read;
    private LongReadAdmission.Admission answer;
    private Optional<Refusal> shown = Optional.empty();
    private int submitted;

    private int limit;

    @Given("at most {int} reads run per login")
    public void atMostReadsRunPerLogin(final int limit) {
        this.limit = limit;
    }

    @Given("a read may run {int} minutes")
    public void aReadMayRun(final int minutes) {
        this.statementTimeout = Duration.ofMinutes(minutes);
        this.admission = new LongReadAdmission(this.limit, this.statementTimeout);
    }

    @Given("{string} logged in with a password the gateway only relayed")
    public void loggedInWithARelayedPassword(final String user) {
        this.login = new LongReadAdmission.KeptLogin.Relayed();
    }

    @Given("{string} logged in with a token that expires in {int} minutes")
    public void loggedInWithAToken(final String user, final int minutes) {
        this.login = new LongReadAdmission.KeptLogin.Token(NOW.plus(Duration.ofMinutes(minutes)));
    }

    @Given("a result lives {int} hour(s) after its read completed")
    public void aResultLives(final int hours) {
        this.timeToLive = Duration.ofHours(hours);
    }

    @Given("{string} runs {int} read(s)")
    public void runsReads(final String login, final int count) {
        for (int number = 0; number < count; ++number) {
            this.reads.add(LongRead.submitted(submission(login, "running-" + number, "SELECT " + number))
                    .started(INSTANCE, NOW));
        }
    }

    @Given("the session of {string} changed its role")
    public void theSessionChangedItsRole(final String login) {
        this.roleChanged = true;
    }

    @Given("{string} submitted {string} with the key {string}")
    public void submitted(final String login, final String sql, final String key) {
        submit(login, sql, key);
        this.read = ((LongReadAdmission.Admission.Admitted) this.answer).read();
        this.reads.add(this.read);
    }

    @Given("a read of {string} is {string}")
    public void aReadIs(final String login, final String state) {
        this.read = in(LongRead.submitted(submission(login, "k-1", "SELECT 1")),
                LongReadState.valueOf(state.toUpperCase(Locale.ROOT)));
    }

    @Given("a read of {string} is {string} on instance {string}")
    public void aReadIsOnInstance(final String login, final String state, final String instance) {
        this.read = LongRead.submitted(submission(login, "k-1", "SELECT 1")).started(instance, NOW);
        assertThat(this.read.state().name()).isEqualToIgnoringCase(state);
    }

    @Given("a read of {string} completed {int} hour(s) ago")
    public void aReadCompletedAgo(final String login, final int hours) {
        this.read = LongRead.submitted(submission(login, "k-1", "SELECT 1")).started(INSTANCE, NOW)
                .completed(10, NOW.minus(Duration.ofHours(hours)));
    }

    // [at -> scn~domain-long-read_admits-a-submission-below-the-limit~1]
    // [at -> scn~domain-long-read_refuses-a-submission-at-the-limit~1]
    // [at -> scn~domain-long-read_refuses-a-submission-after-a-role-change~1]
    // [at -> scn~domain-long-read_refuses-a-relayed-password-login~1]
    // [at -> scn~domain-long-read_refuses-a-token-that-expires-before-the-timeout~1]
    // [at -> scn~domain-long-read_admits-a-token-that-outlives-the-timeout~1]
    @When("{string} submits a read with the key {string}")
    public void submitsARead(final String login, final String key) {
        submit(login, "SELECT 1", key);
    }

    // [at -> scn~domain-long-read_refuses-another-statement-under-a-taken-key~1]
    @When("{string} submits {string} with the key {string}")
    public void submitsWithTheKey(final String login, final String sql, final String key) {
        submit(login, sql, key);
    }

    // [at -> scn~domain-long-read_answers-a-resend-with-the-same-read~1]
    @When("{string} submits {string} with the key {string} again")
    public void submitsAgain(final String login, final String sql, final String key) {
        submit(login, sql, key);
    }

    // [at -> scn~domain-long-read_completes-a-running-read~1]
    @When("it ends with {int} rows")
    public void itEndsWithRows(final int rows) {
        this.read = this.read.completed(rows, NOW.plusSeconds(30));
    }

    // [at -> scn~domain-long-read_cancels-a-running-read~1]
    // [at -> scn~domain-long-read_keeps-an-end-state~1]
    @When("{string} cancels it")
    public void cancelsIt(final String login) {
        this.read = this.read.cancelled(NOW.plusSeconds(5));
    }

    // [at -> scn~domain-long-read_expires-after-its-time-to-live~1]
    @When("its expiry is checked")
    public void itsExpiryIsChecked() {
        this.read = this.read.expired(NOW, this.timeToLive);
    }

    // [at -> scn~domain-long-read_fails-a-read-whose-lease-ended~1]
    @When("the lease of {string} ends")
    public void theLeaseEnds(final String instance) {
        this.read = this.read.leaseEnded(instance, NOW.plusSeconds(10));
    }

    // [at -> scn~domain-long-read_fails-a-read-over-the-result-size~1]
    @When("its result grows past the result size limit")
    public void itsResultGrowsPastTheLimit() {
        this.read = this.read.resultGrew(2048, 1024, NOW.plusSeconds(10));
    }

    // [at -> scn~domain-long-read_fails-a-read-the-database-refused~1]
    @When("the database refuses the read with SQLSTATE {string}")
    public void theDatabaseRefusesTheRead(final String sqlState) {
        this.read = this.read.failedBy(new Refusal(sqlState, "permission denied for table transfer"),
                NOW.plusSeconds(10));
    }

    // [at -> scn~domain-long-read_shows-a-read-only-to-its-login~1]
    @When("{string} asks for it")
    public void asksForIt(final String login) {
        this.shown = this.read.refusalFor(login);
    }

    @Then("the read is {string} with a new query ID")
    public void theReadIsSubmittedWithANewQueryId(final String state) {
        final LongRead admitted = ((LongReadAdmission.Admission.Admitted) this.answer).read();
        assertThat(admitted.state().name()).isEqualToIgnoringCase(state);
        assertThat(admitted.submission().queryId()).isNotBlank()
                .isNotIn(this.reads.stream().map(each -> each.submission().queryId()).toList());
    }

    @Then("it is refused with SQLSTATE {string} and a mitigation that names {string}")
    public void itIsRefusedNaming(final String sqlState, final String setting) {
        assertThat(refusal().sqlState()).isEqualTo(sqlState);
        assertThat(refusal().message()).contains(setting);
    }

    @Then("it is refused with SQLSTATE {string} and a mitigation to submit it without the role change")
    public void itIsRefusedForTheRoleChange(final String sqlState) {
        assertThat(refusal().sqlState()).isEqualTo(sqlState);
        assertThat(refusal().message()).contains("RESET ROLE");
    }

    @Then("the answer is the first query ID, and no second read is admitted")
    public void theAnswerIsTheFirstQueryId() {
        assertThat(this.answer).isInstanceOf(LongReadAdmission.Admission.Resent.class);
        assertThat(((LongReadAdmission.Admission.Resent) this.answer).read()).isEqualTo(this.read);
    }

    @Then("it is refused with SQLSTATE {string} and nothing of the first read")
    public void itIsRefusedWithNothingOfTheFirstRead(final String sqlState) {
        assertThat(refusal().sqlState()).isEqualTo(sqlState);
        assertThat(refusal().message()).doesNotContain(this.read.submission().sql())
                .doesNotContain(this.read.submission().queryId());
    }

    @Then("the read is {string} with its start, its end, and {int} rows")
    public void theReadIsCompletedWith(final String state, final int rows) {
        theReadIs(state);
        assertThat(this.read.progress().startedAt()).isEqualTo(NOW);
        assertThat(this.read.progress().endedAt()).isEqualTo(NOW.plusSeconds(30));
        assertThat(this.read.progress().rowCount()).isEqualTo(rows);
    }

    @Then("the read is {string}")
    public void theReadIs(final String state) {
        assertThat(this.read.state().name()).isEqualToIgnoringCase(state);
    }

    @Then("the read stays {string}")
    public void theReadStays(final String state) {
        theReadIs(state);
    }

    @Then("the read is {string} with a mitigation to submit it again")
    public void theReadFailedWithAMitigation(final String state) {
        theReadIs(state);
        assertThat(this.read.progress().failure().message()).containsIgnoringCase("submit the read again");
    }

    @Then("the read is {string} with SQLSTATE {string} and a mitigation that names {string}")
    public void theReadFailedNaming(final String state, final String sqlState, final String setting) {
        theReadIs(state);
        assertThat(this.read.progress().failure().sqlState()).isEqualTo(sqlState);
        assertThat(this.read.progress().failure().message()).contains(setting);
    }

    @Then("it is refused with SQLSTATE {string} and nothing of the read")
    public void itIsRefusedWithNothingOfTheRead(final String sqlState) {
        assertThat(this.shown).map(Refusal::sqlState).contains(sqlState);
        assertThat(this.shown.orElseThrow().message()).doesNotContain(this.read.submission().sql())
                .doesNotContain(this.read.submission().queryId());
    }

    @Then("the read is {string} with SQLSTATE {string}")
    public void theReadFailedWith(final String state, final String sqlState) {
        assertThat(this.read.state().name()).isEqualToIgnoringCase(state);
        assertThat(this.read.progress().failure().sqlState()).isEqualTo(sqlState);
        assertThat(this.read.progress().endedAt()).isEqualTo(NOW.plusSeconds(10));
        assertThat(this.read.failedBy(new Refusal("XX000", "again"), NOW.plusSeconds(20))).isSameAs(this.read);
    }

    private void submit(final String login, final String sql, final String key) {
        this.answer = this.admission.admit(submission(login, key, sql),
                new LongReadAdmission.SubmittingSession(this.roleChanged, this.login),
                this.reads.stream().filter(each -> each.submission().login().equals(login)).toList());
    }

    private Refusal refusal() {
        assertThat(this.answer).isInstanceOf(LongReadAdmission.Admission.Refused.class);
        return ((LongReadAdmission.Admission.Refused) this.answer).refusal();
    }

    private LongRead.Submission submission(final String login, final String key, final String sql) {
        return new LongRead.Submission("q-" + (++this.submitted), key, login, sql, NOW.minusSeconds(60));
    }

    private static LongRead in(final LongRead submitted, final LongReadState state) {
        return switch (state) {
            case SUBMITTED -> submitted;
            case RUNNING -> submitted.started(INSTANCE, NOW);
            case COMPLETED -> submitted.started(INSTANCE, NOW).completed(10, NOW.plusSeconds(30));
            default -> throw new IllegalArgumentException(state.name());
        };
    }
}
