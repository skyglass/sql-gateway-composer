package net.skycomposer.sgc.gateway.logapply.internal.adapter.micrometer;

import java.time.Duration;
import java.util.Locale;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;

/**
 * The apply's batches in Micrometer, tagged by reference, schema, and outcome in lower case:
 * {@code sgc.buffer.apply.batch.duration}, {@code .transactions}, and {@code .commit}, the transactions in
 * {@code sgc.buffer.apply.transactions}, the conflicts in {@code sgc.buffer.apply.conflicts}, and the statements that
 * changed no row in {@code sgc.gateway.apply.unchanged-writes}, and the age in seconds of each schema's oldest unapplied
 * transaction in {@code sgc.buffer.apply.oldest-unapplied-age}, and the dead letters of each database older than the alert
 * age in {@code sgc.apply.dead-letters.overdue}.
 */
@SecondaryAdapter
@Component
class MicrometerApplyMetrics implements ApplyMetrics {
    static final String PREFIX = "sgc.buffer.apply.";
    /** The statements of applied transactions that changed no row. */
    static final String UNCHANGED_WRITES = "sgc.gateway.apply.unchanged-writes";

    private static final String REFERENCE = "reference";
    private static final String SCHEMA = "schema";
    private static final String OUTCOME = "outcome";

    private final MeterRegistry registry;
    private final java.util.Map<java.util.List<String>, java.util.concurrent.atomic.AtomicLong> ages =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The dead letters of a database older than the alert age. */
    static final String OVERDUE_DEAD_LETTERS = "sgc.apply.dead-letters.overdue";

    private final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> overdue =
            new java.util.concurrent.ConcurrentHashMap<>();

    MicrometerApplyMetrics(final MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void unappliedAge(final String reference, final String schema, final Duration age) {
        this.ages.computeIfAbsent(java.util.List.of(reference, schema), key -> {
            final java.util.concurrent.atomic.AtomicLong millis = new java.util.concurrent.atomic.AtomicLong();
            io.micrometer.core.instrument.Gauge.builder(PREFIX + "oldest-unapplied-age", millis,
                    value -> value.get() / 1_000.0).tags(REFERENCE, reference, SCHEMA, schema).baseUnit("seconds")
                    .register(this.registry);
            return millis;
        }).set(age.toMillis());
    }

    @Override
    public void overdueDeadLetters(final String database, final long count) {
        this.overdue.computeIfAbsent(database, key -> {
            final java.util.concurrent.atomic.AtomicLong kept = new java.util.concurrent.atomic.AtomicLong();
            io.micrometer.core.instrument.Gauge.builder(OVERDUE_DEAD_LETTERS, kept, java.util.concurrent.atomic.AtomicLong::get)
                    .description("The dead letters older than sgc.gateway.apply.dead-letter-alert-age")
                    .tags(REFERENCE, database).register(this.registry);
            return kept;
        }).set(count);
    }

    @Override
    public void batch(final String reference, final String schema, final LogApplier.BatchApplied applied,
            final Duration duration) {
        final String outcome = outcome(applied);
        Timer.builder(PREFIX + "batch.duration").tags(REFERENCE, reference, SCHEMA, schema, OUTCOME, outcome)
                .register(this.registry).record(duration);
        Timer.builder(PREFIX + "batch.commit").tags(REFERENCE, reference, SCHEMA, schema)
                .register(this.registry).record(applied.commitTime());
        DistributionSummary.builder(PREFIX + "batch.transactions")
                .tags(REFERENCE, reference, SCHEMA, schema, OUTCOME, outcome).register(this.registry)
                .record(applied.members().size());
        for (final LogApplier.MemberApplied member : applied.members()) {
            this.registry.counter(PREFIX + "transactions", REFERENCE, reference, SCHEMA, schema, OUTCOME,
                    member.outcome().name().toLowerCase(Locale.ROOT)).increment();
        }
        final double unchanged = applied.members().stream().mapToDouble(LogApplier.MemberApplied::unchangedWrites)
                .sum();
        this.registry.counter(UNCHANGED_WRITES, REFERENCE, reference, SCHEMA, schema).increment(unchanged);
        applied.stop().filter(stop -> stop.kind() == LogApplier.StopKind.CONFLICT)
                .ifPresent(stop -> this.registry.counter(PREFIX + "conflicts", REFERENCE, reference, SCHEMA,
                        schema).increment());
    }

    /** @return committed, partly_committed, or rolled_back (ADR-210) */
    static String outcome(final LogApplier.BatchApplied applied) {
        final boolean committedAny = applied.members().stream()
                .anyMatch(member -> member.outcome() != LogApplier.Outcome.ALREADY_APPLIED);
        if (applied.stop().isEmpty()) {
            return committedAny ? "committed" : "rolled_back";
        }
        return committedAny ? "partly_committed" : "rolled_back";
    }
}
