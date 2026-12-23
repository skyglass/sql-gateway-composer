package net.skycomposer.sgc.gateway.logapply.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites.Logged;

/**
 * The rules of {@link BufferedApplyBatch} ({@code dom~buffered-apply-batch~1}), on domain objects and without Spring.
 */
public class BufferedApplyBatchDomainAcceptanceTest {
    private BufferedApplyBatch.Limits limits;
    private BufferedApplyBatch batch;
    private Throwable refusal;

    // [at -> scn~domain-buffered-apply-batch_takes-the-longest-run-within-the-limits~1]
    // [at -> scn~domain-buffered-apply-batch_takes-a-larger-transaction-alone~1]
    @Given("the batch limits of {int} transactions, {int} statements, and {long} bytes")
    public void theBatchLimits(final int transactions, final int statements, final long bytes) {
        this.limits = new BufferedApplyBatch.Limits(transactions, statements, bytes);
    }

    @When("a batch is taken from {int} unapplied transactions of {int} statements and {int} bytes each")
    public void aBatchIsTaken(final int count, final int statements, final int bytes) {
        final List<Logged> unapplied = new ArrayList<>();
        final String text = "x".repeat(bytes / statements);
        for (long position = 1; position <= count; ++position) {
            unapplied.add(new Logged(position, "tx-" + position, Optional.empty(), "\"transfers\"",
                    Collections.nCopies(statements, new LogApplier.Write(text, List.of()))));
        }
        this.batch = BufferedApplyBatch.of(unapplied, this.limits);
    }

    @Then("the batch holds the first {int} transactions")
    public void theBatchHolds(final int taken) {
        assertThat(this.batch.members()).extracting(Logged::position)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, taken).boxed().toList());
    }

    // [at -> scn~domain-buffered-apply-batch_refuses-a-limit-below-one~1]
    @When("the batch limits of {int} transactions, {int} statements, and {long} bytes are set")
    public void theBatchLimitsAreSet(final int transactions, final int statements, final long bytes) {
        this.refusal = catchThrowable(() -> new BufferedApplyBatch.Limits(transactions, statements, bytes));
    }

    // [at -> scn~domain-buffered-apply-batch_refuses-a-changed-row-limit-below-one~1]
    @When("the limits of {int} transactions, {int} statements, {long} bytes, and {long} changed rows are set")
    public void theLimitsAreSet(final int transactions, final int statements, final long bytes, final long rows) {
        this.refusal = catchThrowable(() -> new BufferedApplyBatch.Limits(transactions, statements, bytes, rows));
    }

    @Then("the batch limits are refused with error code {string}")
    public void theBatchLimitsAreRefused(final String code) {
        assertThat(this.refusal).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(code + ":");
    }
}
