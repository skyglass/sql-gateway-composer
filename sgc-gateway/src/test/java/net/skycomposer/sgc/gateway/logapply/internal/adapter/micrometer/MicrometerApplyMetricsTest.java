package net.skycomposer.sgc.gateway.logapply.internal.adapter.micrometer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.skycomposer.sgc.database.spi.LogApplier.BatchApplied;
import net.skycomposer.sgc.database.spi.LogApplier.MemberApplied;
import net.skycomposer.sgc.database.spi.LogApplier.Outcome;
import net.skycomposer.sgc.database.spi.LogApplier.Stop;
import net.skycomposer.sgc.database.spi.LogApplier.StopKind;

class MicrometerApplyMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerApplyMetrics metrics = new MicrometerApplyMetrics(this.registry);

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void gaugesTheOverdueDeadLettersOfEachDatabase() {
        this.metrics.overdueDeadLetters("rewind-bank", 2);
        this.metrics.overdueDeadLetters("rewind-bank-copy", 1);
        this.metrics.overdueDeadLetters("rewind-bank", 0);

        assertThat(this.registry.get(MicrometerApplyMetrics.OVERDUE_DEAD_LETTERS).tag("reference", "rewind-bank")
                .gauge().value()).isZero();
        assertThat(this.registry.get(MicrometerApplyMetrics.OVERDUE_DEAD_LETTERS).tag("reference",
                "rewind-bank-copy").gauge().value()).isOne();
        new net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics() {
            @Override
            public void batch(final String reference, final String schema, final BatchApplied applied,
                    final Duration duration) {
                // only the defaults
            }
        }.overdueDeadLetters("rewind-bank", 1);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void measuresEveryBatchByItsOutcomeAndCountsItsTransactionsAndConflicts() {
        this.metrics.batch("rewind-bank", "transfers", new BatchApplied(List.of(applied(1, Outcome.APPLIED),
                applied(2, Outcome.DEAD_LETTER)), Optional.empty(), 2, Duration.ofMillis(3)), Duration.ofMillis(9));
        this.metrics.batch("rewind-bank", "transfers", new BatchApplied(List.of(applied(3, Outcome.APPLIED)),
                Optional.of(new Stop(StopKind.CONFLICT, 4, "40P01")), 3, Duration.ofMillis(2)), Duration.ofMillis(5));
        this.metrics.batch("rewind-bank", "transfers", new BatchApplied(List.of(),
                Optional.of(new Stop(StopKind.FENCED, 4, "term 9")), 3, Duration.ZERO), Duration.ofMillis(1));

        assertThat(this.registry.get("sgc.buffer.apply.batch.duration").tag("outcome", "committed").timer().count())
                .isEqualTo(1);
        assertThat(this.registry.get("sgc.buffer.apply.batch.duration").tag("outcome", "partly_committed").timer()
                .count()).isEqualTo(1);
        assertThat(this.registry.get("sgc.buffer.apply.batch.duration").tag("outcome", "rolled_back").timer().count())
                .isEqualTo(1);
        assertThat(this.registry.get("sgc.buffer.apply.transactions").tag("outcome", "applied").counter().count())
                .isEqualTo(2);
        assertThat(this.registry.get("sgc.buffer.apply.transactions").tag("outcome", "dead_letter").counter().count())
                .isEqualTo(1);
        assertThat(this.registry.get("sgc.buffer.apply.conflicts").tag("schema", "transfers").counter().count())
                .isEqualTo(1);
        assertThat(this.registry.get("sgc.buffer.apply.batch.transactions").tag("outcome", "committed").summary()
                .totalAmount()).isEqualTo(2);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void countsTheStatementsOfAppliedTransactionsThatChangedNoRow() {
        this.metrics.batch("rewind-bank", "transfers", new BatchApplied(List.of(
                new MemberApplied(1, Outcome.APPLIED, 1, Optional.empty(), Optional.empty(), List.of(1L, 0L, 0L)),
                new MemberApplied(2, Outcome.APPLIED, 2, Optional.empty(), Optional.empty(), List.of(2L)),
                new MemberApplied(3, Outcome.DEAD_LETTER, 0, Optional.of("23505"), Optional.of("duplicate"),
                        List.of(0L))), Optional.empty(), 3, Duration.ofMillis(1)), Duration.ofMillis(2));

        assertThat(this.registry.get(MicrometerApplyMetrics.UNCHANGED_WRITES).tag("schema", "transfers").counter()
                .count()).isEqualTo(2);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void reportsTheAgeOfEachSchemasOldestUnappliedTransactionInSeconds() {
        this.metrics.unappliedAge("rewind-bank", "transfers", Duration.ofMillis(2_500));
        this.metrics.unappliedAge("rewind-bank", "accounts", Duration.ZERO);
        this.metrics.unappliedAge("rewind-bank", "transfers", Duration.ofSeconds(4));

        assertThat(this.registry.get("sgc.buffer.apply.oldest-unapplied-age").tag("schema", "transfers").gauge()
                .value()).isEqualTo(4.0);
        assertThat(this.registry.get("sgc.buffer.apply.oldest-unapplied-age").tag("schema", "accounts").gauge()
                .value()).isZero();
        assertThat(this.registry.find("sgc.buffer.apply.oldest-unapplied-age").gauges()).hasSize(2);
    }

    private static MemberApplied applied(final long position, final Outcome outcome) {
        return new MemberApplied(position, outcome, 1, Optional.empty(), Optional.empty());
    }
}
