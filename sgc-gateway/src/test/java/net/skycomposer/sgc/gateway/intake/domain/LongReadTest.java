package net.skycomposer.sgc.gateway.intake.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The technical branches of {@link LongRead} and {@link LongReadAdmission} that the rules' scenarios do not reach. */
class LongReadTest {
    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

    private static LongRead submitted() {
        return LongRead.submitted(new LongRead.Submission("q-1", "k-1", "analyst", "SELECT 1", NOW));
    }

    @Test
    void failsARunningReadPastItsStatementTimeoutOnly() {
        final LongRead running = submitted().started("gw-1", NOW);
        assertThat(running.timedOut(Duration.ofMinutes(1), NOW.plusSeconds(59))).isSameAs(running);
        final LongRead failed = running.timedOut(Duration.ofMinutes(1), NOW.plusSeconds(60));
        assertThat(failed.state()).isEqualTo(LongReadState.FAILED);
        assertThat(failed.progress().failure().sqlState()).isEqualTo(LongRead.QUERY_CANCELED);
        assertThat(failed.progress().failure().message()).startsWith("E-SGC-146").contains("statement-timeout");
        assertThat(submitted().timedOut(Duration.ZERO, NOW)).isEqualTo(submitted());
    }

    @Test
    void changesOnlyTheStatesATransitionStartsFrom() {
        final LongRead running = submitted().started("gw-1", NOW);
        assertThat(running.started("gw-2", NOW)).isSameAs(running);
        assertThat(submitted().completed(1, NOW)).isEqualTo(submitted());
        assertThat(running.leaseEnded("gw-2", NOW)).isSameAs(running);
        assertThat(submitted().leaseEnded("gw-1", NOW)).isEqualTo(submitted());
        final LongRead taken = new LongRead(submitted().submission(),
                new LongRead.Progress(LongReadState.SUBMITTED, null, null, 0, "gw-1", null));
        assertThat(taken.leaseEnded("gw-1", NOW).state()).isEqualTo(LongReadState.FAILED);
        assertThat(running.resultGrew(10, 10, NOW)).isSameAs(running);
        assertThat(running.expired(NOW, Duration.ZERO)).isSameAs(running);
        final LongRead completed = running.completed(3, NOW);
        assertThat(completed.expired(NOW.plusSeconds(1), Duration.ofSeconds(2))).isSameAs(completed);
        assertThat(submitted().cancelled(NOW).state()).isEqualTo(LongReadState.CANCELLED);
        assertThat(completed.refusalFor("analyst")).isEmpty();
    }

    @Test
    void endsOnlyInItsEndStates() {
        assertThat(List.of(LongReadState.values()).stream().filter(LongReadState::ended))
                .containsExactly(LongReadState.COMPLETED, LongReadState.FAILED, LongReadState.CANCELLED,
                        LongReadState.EXPIRED);
    }

    @Test
    void refusesALimitBelowOne() {
        final Duration hour = Duration.ofHours(1);
        assertThatThrownBy(() -> new LongReadAdmission(0, hour)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("E-SGC-148").hasMessageContaining("max-running-per-client");
    }

    @Test
    void countsOnlyTheReadsThatStillRunTowardsTheLimit() {
        final LongRead ended = submitted().started("gw-1", NOW).completed(1, NOW);
        final LongReadAdmission.Admission admission = new LongReadAdmission(1, Duration.ofHours(1)).admit(
                new LongRead.Submission("q-2", "k-2", "analyst", "SELECT 2", NOW),
                new LongReadAdmission.SubmittingSession(false, new LongReadAdmission.KeptLogin.Password()),
                List.of(ended));
        assertThat(admission).isInstanceOf(LongReadAdmission.Admission.Admitted.class);
    }
}
