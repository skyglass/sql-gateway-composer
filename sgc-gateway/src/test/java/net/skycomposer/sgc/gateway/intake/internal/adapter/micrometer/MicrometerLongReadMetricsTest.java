package net.skycomposer.sgc.gateway.intake.internal.adapter.micrometer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;

class MicrometerLongReadMetricsTest {
    @Test
    void measuresHowReadsEndedHowLongTheyRanTheirSizeAndTheExpiredResults() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MicrometerLongReadMetrics metrics = new MicrometerLongReadMetrics(registry);
        metrics.ended(LongReadState.COMPLETED, Duration.ofSeconds(3));
        metrics.ended(LongReadState.CANCELLED, Duration.ZERO);
        metrics.resultSize(2_048);
        metrics.expired();
        assertThat(registry.get(MicrometerLongReadMetrics.ENDED).tags("state", "completed").counter().count())
                .isEqualTo(1);
        assertThat(registry.get(MicrometerLongReadMetrics.ENDED).tags("state", "cancelled").counter().count())
                .isEqualTo(1);
        assertThat(registry.get(MicrometerLongReadMetrics.RUN_TIME).tags("state", "completed").timer()
                .totalTime(TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(registry.get(MicrometerLongReadMetrics.RESULT_SIZE).summary().totalAmount()).isEqualTo(2_048);
        assertThat(registry.get(MicrometerLongReadMetrics.EXPIRED).counter().count()).isEqualTo(1);
    }
}
