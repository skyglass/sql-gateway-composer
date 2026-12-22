package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.WritePinning;

/**
 * The rules of {@link ReplicatedWritePinnerDomainService} ({@code dom~replicated-write-pinner-domain-service~1}), on
 * domain objects and without Spring.
 */
public class ReplicatedWritePinnerDomainServiceDomainAcceptanceTest {
    private final ReplicatedWritePinnerDomainService rules = new ReplicatedWritePinnerDomainService();
    private String schema;
    private String login;
    private String sessionSchema;
    private Optional<WritePinning> pinning = Optional.empty();
    private StatementAnalysis analysis;
    private Optional<Boolean> mayWrite = Optional.of(true);
    private PinDecision decision;
    private List<String> own = List.of();

    @Given("a write into the exclusive schema {string} from a session of login {string} whose schema is {string}")
    public void aWriteIntoTheSchema(final String exclusive, final String client, final String current) {
        this.schema = exclusive;
        this.login = client;
        this.sessionSchema = current;
        this.analysis = new StatementAnalysis(StatementKind.WRITE, Set.of());
    }

    @Given("the provider cannot pin the write")
    public void theProviderCannotPin() {
        this.pinning = Optional.empty();
    }

    @Given("the provider refused the write by rule {string} with SQLSTATE {string}")
    public void theProviderRefused(final String rule, final String sqlState) {
        this.pinning = Optional.of(WritePinning.refused(new WritePinning.Refusal(rule, sqlState, rule + ": refused")));
    }

    @Given("the provider pinned the write of {string}, which names the relations {string}")
    public void theProviderPinnedNaming(final String table, final String relations) {
        pinned(table, List.of());
        this.analysis = new StatementAnalysis(StatementKind.WRITE, Arrays.stream(relations.split(",\\s*"))
                .map(ReplicatedWritePinnerDomainServiceDomainAcceptanceTest::relation).collect(Collectors.toSet()));
    }

    @Given("the provider pinned the write of {string} with the slots {string}")
    public void theProviderPinnedWithSlots(final String table, final String slots) {
        final List<WritePinning.Slot> found = new ArrayList<>();
        for (final String slot : slots.split(",\\s*")) {
            final String[] parts = slot.split(" ", 2);
            found.add(new WritePinning.Slot(Integer.parseInt(parts[0].substring(1)), switch (parts[1]) {
                case "current_user" -> SlotKind.SESSION_LOGIN;
                case "current_schema" -> SlotKind.SESSION_SCHEMA;
                case "gen_random_uuid()" -> SlotKind.DRAWN_UUID;
                case "random()" -> SlotKind.DRAWN_NUMBER;
                default -> SlotKind.ACCEPTANCE_TIME;
            }, parts[1]));
        }
        pinned(table, found);
        this.analysis = new StatementAnalysis(StatementKind.WRITE, Set.of(relation(table)));
    }

    @Given("the write's own parameter {string} is {string}")
    public void theOwnParameterIs(final String slot, final String value) {
        assertThat(slot).isEqualTo("$1");
        this.own = List.of(value);
    }

    @Given("the reference answers that the login may write it")
    public void theLoginMayWrite() {
        this.mayWrite = Optional.of(true);
    }

    @Given("the reference answers that the login may not write it")
    public void theLoginMayNotWrite() {
        this.mayWrite = Optional.of(false);
    }

    @Given("the reference answers that the login could not be asked about")
    public void theReferenceCannotBeAsked() {
        this.mayWrite = Optional.empty();
    }

    // [at -> scn~domain-replicated-write-pinner-domain-service_refuses-a-write-the-provider-cannot-pin~1]
    // [at -> scn~domain-replicated-write-pinner-domain-service_refuses-a-value-by-the-providers-rule~1]
    // [at -> scn~domain-replicated-write-pinner-domain-service_refuses-a-read-outside-the-schema~1]
    // [at -> scn~domain-replicated-write-pinner-domain-service_pins-the-sessions-values-to-the-clients-own~1]
    // [at -> scn~domain-replicated-write-pinner-domain-service_draws-values-once-and-leaves-the-time-to-the-log~1]
    @When("the pinner decides the write")
    public void thePinnerDecides() {
        this.decision = this.rules.decide(this.pinning, this.analysis, this.schema, this.sessionSchema, this.login,
                SessionSettings.of(java.util.Map.of("TimeZone", "UTC")));
    }

    // [at -> scn~domain-replicated-write-pinner-domain-service_lets-only-a-member-of-a-writer-role-write~1]
    @When("the pinner decides the write and who may write it")
    public void thePinnerDecidesWhoMayWrite() {
        thePinnerDecides();
        assertThat(this.decision).isInstanceOf(PinDecision.Pinned.class);
        this.decision = this.rules.authorized((PinDecision.Pinned) this.decision, this.mayWrite, this.login);
    }

    @Then("the write is refused by rule {string} with SQLSTATE {string}")
    public void theWriteIsRefused(final String rule, final String sqlState) {
        assertThat(this.decision).isInstanceOfSatisfying(PinDecision.Refused.class, refused -> {
            assertThat(refused.rule()).isEqualTo(rule);
            assertThat(refused.refusal().sqlState()).isEqualTo(sqlState);
            assertThat(refused.refusal().message()).startsWith(rule + ":");
        });
    }

    @Then("the write is pinned")
    public void theWriteIsPinned() {
        assertThat(this.decision).isInstanceOf(PinDecision.Pinned.class);
    }

    @Then("the pinned values are {string}, with the route and the session's settings")
    public void thePinnedValuesAre(final String values) {
        assertThat(this.decision).isInstanceOfSatisfying(PinDecision.Pinned.class, pinned -> {
            assertThat(pinned.write().pinnedValues()).isEqualTo(values);
            assertThat(pinned.write().route()).isEqualTo(Route.REPLICATE);
            assertThat(pinned.write().settings().text()).isEqualTo("TimeZone=UTC");
        });
    }

    @Then("its parameters are {string}, a UUID of version 4, a number from 0 to 1, no value, and {string}")
    public void itsParametersAre(final String first, final String login) {
        assertThat(this.decision).isInstanceOfSatisfying(PinDecision.Pinned.class, pinned -> {
            final List<String> parameters = pinned.write().parameters(this.own, new java.util.SplittableRandom(7));
            assertThat(parameters).hasSize(5);
            assertThat(parameters.get(0)).isEqualTo(first);
            final java.util.UUID drawn = java.util.UUID.fromString(parameters.get(1));
            assertThat(List.of(drawn.version(), drawn.variant())).containsExactly(4, 2);
            assertThat(Double.parseDouble(parameters.get(2))).isBetween(0.0, 1.0);
            assertThat(parameters.get(3)).isNull();
            assertThat(parameters.get(4)).isEqualTo(login);
        });
    }

    @Then("the gateway decides the slots {string}, which a resend of the same transaction may change")
    public void theGatewayDecidesTheSlots(final String slots) {
        assertThat(this.decision).isInstanceOfSatisfying(PinDecision.Pinned.class, pinned -> assertThat(
                pinned.write().decided().keySet().stream().map(index -> "$" + (index + 1))
                        .collect(Collectors.joining(", "))).isEqualTo(slots));
    }

    private void pinned(final String table, final List<WritePinning.Slot> slots) {
        this.pinning = Optional.of(WritePinning.pinned("INSERT", slots, relation(table), Set.of("INSERT")));
    }

    private static RelationName relation(final String name) {
        final String[] parts = name.split("\\.", 2);
        return parts.length == 2 ? RelationName.of(parts[0], parts[1]) : RelationName.of(null, parts[0]);
    }
}
