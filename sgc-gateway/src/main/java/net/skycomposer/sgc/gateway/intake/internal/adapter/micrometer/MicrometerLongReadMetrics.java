package net.skycomposer.sgc.gateway.intake.internal.adapter.micrometer;

import java.time.Duration;
import java.util.Locale;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;

/**
 * Measures long reads in Micrometer: the counter {@code sgc.gateway.long-read.ended} and the timer
 * {@code sgc.gateway.long-read.run-time}, both tagged with the state, the summary
 * {@code sgc.gateway.long-read.result-size} in bytes, and the counter {@code sgc.gateway.long-read.expired}.
 */
@SecondaryAdapter
@Component
class MicrometerLongReadMetrics implements LongReadMetrics {
    static final String ENDED = "sgc.gateway.long-read.ended";
    static final String RUN_TIME = "sgc.gateway.long-read.run-time";
    static final String RESULT_SIZE = "sgc.gateway.long-read.result-size";
    static final String EXPIRED = "sgc.gateway.long-read.expired";

    private final MeterRegistry registry;

    MicrometerLongReadMetrics(final MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void ended(final LongReadState state, final Duration runTime) {
        final String tag = state.name().toLowerCase(Locale.ROOT);
        this.registry.counter(ENDED, "state", tag).increment();
        Timer.builder(RUN_TIME).tag("state", tag).register(this.registry).record(runTime);
    }

    @Override
    public void resultSize(final double bytes) {
        DistributionSummary.builder(RESULT_SIZE).baseUnit("bytes").register(this.registry).record(bytes);
    }

    @Override
    public void expired() {
        this.registry.counter(EXPIRED).increment();
    }
}
