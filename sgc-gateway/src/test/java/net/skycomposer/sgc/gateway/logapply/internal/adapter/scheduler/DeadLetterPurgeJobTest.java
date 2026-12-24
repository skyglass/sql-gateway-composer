package net.skycomposer.sgc.gateway.logapply.internal.adapter.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.LeaderJob;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;
import net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterPurgerUseCase;

class DeadLetterPurgeJobTest {
    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void registersThePurgeAsALeaderJobThatFailsAsADependencyWhenADatabaseCannotBeReached() throws Exception {
        final DeadLetterPurgeJob job = new DeadLetterPurgeJob();
        final LoggedAsynchronousWrites log = mock(LoggedAsynchronousWrites.class);
        when(log.logs()).thenReturn(List.of(new LoggedAsynchronousWrites.SchemaLog("rewind-bank", "transfers", 3)));
        final ExclusiveSchemaDatabases exclusives = Map::of;
        final List<String> unreachable = new ArrayList<>();
        final ReferenceLogAppliers appliers = database -> {
            if (unreachable.contains(database)) {
                throw new net.skycomposer.sgc.database.spi.ProviderException("08001", "refused", null);
            }
            return java.util.Optional.empty();
        };
        final DeadLetterPurgerUseCase purger = job.deadLetterPurgerUseCase(log, appliers, exclusives,
                mock(ApplyMetrics.class), Duration.ofDays(7), Duration.ofDays(3));
        final List<LeaderJobSettings> registered = new ArrayList<>();
        final List<LeaderJob> jobs = new ArrayList<>();
        final LeaderJobRegistration registration = job.deadLetterPurge((settings, leaderJob) -> {
            registered.add(settings);
            jobs.add(leaderJob);
            return mock(LeaderJobRegistration.class);
        }, purger, Duration.ofHours(1));

        assertThat(registration).isNotNull();
        assertThat(registered).containsExactly(new LeaderJobSettings(DeadLetterPurgeJob.NAME, Duration.ofHours(1),
                Duration.ofHours(3)));
        final LeaderJob purge = jobs.getFirst();
        purge.run();
        unreachable.add("rewind-bank");
        assertThatThrownBy(purge::run).isInstanceOf(LeaderJobFailure.class).hasMessageContaining("rewind-bank");
        final ApplyMetrics metrics = mock(ApplyMetrics.class);
        final Duration threeDays = Duration.ofDays(3);
        assertThatThrownBy(() -> job.deadLetterPurgerUseCase(log, appliers, exclusives, metrics, threeDays,
                threeDays)).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("E-SGC-183:");
    }
}
