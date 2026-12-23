package net.skycomposer.sgc.gateway.logapply.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

/**
 * The rules of {@link UnappliedEntryAgeDomainService} ({@code dom~unapplied-entry-age-domain-service~1}), on domain
 * objects and without Spring.
 */
public class UnappliedEntryAgeDomainServiceDomainAcceptanceTest {
    private UnappliedEntryAgeDomainService ages;
    private final List<Integer> warnedAt = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private Throwable refusal;

    @Given("the age limit of {int} seconds")
    public void theAgeLimit(final int seconds) {
        this.ages = new UnappliedEntryAgeDomainService(Duration.ofSeconds(seconds));
    }

    // [at -> scn~domain-unapplied-entry-age-domain-service_warns-once-while-the-age-stays-over-the-limit~1]
    // [at -> scn~domain-unapplied-entry-age-domain-service_warns-again-after-the-age-came-back~1]
    @When("schema {string} is measured at {} seconds")
    public void theSchemaIsMeasured(final String schema, final String measurements) {
        for (final int seconds : numbers(measurements)) {
            final List<String> found = this.ages.warnings(List.of(new UnappliedEntryAgeDomainService.UnappliedEntryAge(
                    "rewind-bank", schema, Duration.ofSeconds(seconds))));
            if (!found.isEmpty()) {
                this.warnedAt.add(seconds);
                this.warnings.addAll(found);
            }
        }
    }

    @Then("schema {string} is warned of {int} time(s), at {} seconds")
    public void theSchemaIsWarnedOf(final String schema, final int times, final String at) {
        assertThat(this.warnedAt).containsExactlyElementsOf(numbers(at));
        assertThat(this.warnings).hasSize(times).allSatisfy(warning -> assertThat(warning).startsWith("W-SGC-178:")
                .contains(schema).contains("rewind-bank"));
    }

    // [at -> scn~domain-unapplied-entry-age-domain-service_refuses-a-limit-that-is-not-positive~1]
    @When("the age limit of {int} seconds is set")
    public void theAgeLimitIsSet(final int seconds) {
        this.refusal = catchThrowable(() -> new UnappliedEntryAgeDomainService(Duration.ofSeconds(seconds)));
    }

    @Then("the age limit is refused with error code {string}")
    public void theAgeLimitIsRefused(final String code) {
        assertThat(this.refusal).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(code + ":");
    }

    /** @return the numbers of a list such as {@code 30, 61, and 90} */
    private static List<Integer> numbers(final String list) {
        return Arrays.stream(list.replace("and", " ").split("[,\\s]+")).filter(each -> !each.isBlank())
                .map(Integer::valueOf).toList();
    }
}
