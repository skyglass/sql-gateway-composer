package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.OptionalLong;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

/** The rules of {@link ReadFloor} ({@code dom~read-floor~1}), on domain objects and without Spring. */
public class ReadFloorDomainAcceptanceTest {
    private ReadFloor floor = ReadFloor.none();
    private OptionalLong acceptedLag = OptionalLong.empty();
    private long head;

    // [at -> scn~domain-read-floor_starts-at-zero~1]
    // [at -> scn~domain-read-floor_rises-with-a-write-and-a-read~1]
    @Given("a new session")
    public void aNewSession() {
        this.floor = ReadFloor.none();
    }

    @Given("a session whose read floor is {long}")
    public void aSessionWhoseReadFloorIs(final long position) {
        this.floor = ReadFloor.none().raisedTo(position);
        assertThat(this.floor.position()).isEqualTo(position);
    }

    @Given("a session whose read floor is {long} and whose accepted lag is {long} transactions")
    public void aSessionWithAnAcceptedLag(final long position, final long lag) {
        aSessionWhoseReadFloorIs(position);
        this.acceptedLag = OptionalLong.of(lag);
    }

    @Given("a session whose read floor is {long} and that has no accepted lag")
    public void aSessionWithoutAnAcceptedLag(final long position) {
        aSessionWhoseReadFloorIs(position);
        this.acceptedLag = OptionalLong.empty();
    }

    @Given("the log head is at position {long}")
    public void theLogHeadIsAt(final long position) {
        this.head = position;
    }

    @When("the session's write is at position {long}")
    public void theSessionsWriteIsAt(final long position) {
        this.floor = this.floor.raisedTo(position);
    }

    // [at -> scn~domain-read-floor_never-falls~1]
    @When("its next read names the read boundary {long}")
    public void itsNextReadNamesTheReadBoundary(final long boundary) {
        this.floor = this.floor.raisedTo(boundary);
    }

    @Then("its read floor is {long}")
    public void itsReadFloorIs(final long position) {
        assertThat(this.floor.position()).isEqualTo(position);
    }

    // [at -> scn~domain-read-floor_admits-a-database-at-or-past-the-floor~1]
    // [at -> scn~domain-read-floor_admits-only-within-the-accepted-lag~1]
    // [at -> scn~domain-read-floor_accepts-any-lag-without-a-limit~1]
    @Then("a database at position {long} admits its read")
    public void aDatabaseAdmitsItsRead(final long applied) {
        assertThat(this.floor.admits(applied, Math.max(this.head, applied), this.acceptedLag)).isTrue();
    }

    @Then("a database at position {long} does not")
    public void aDatabaseDoesNotAdmitItsRead(final long applied) {
        assertThat(this.floor.admits(applied, Math.max(this.head, applied), this.acceptedLag)).isFalse();
    }
}
