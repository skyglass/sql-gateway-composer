package net.skycomposer.sgc.gateway.logapply.internal.adapter.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.unit.DataSize;

import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LeaderJob;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.service.BufferedBatchApplierUseCase;

class BufferedApplyJobConfigurationTest {
    @Test
    @SuppressWarnings("unchecked")
    void registersTheApplyAsALeaderJobOfItsPeriod() throws Exception {
        final LoggedAsynchronousWrites log = mock(LoggedAsynchronousWrites.class);
        when(log.logs()).thenReturn(List.of());
        final ObjectProvider<InstanceGroupEntries> group = mock(ObjectProvider.class);
        final BufferedBatchApplierUseCase applier = new BufferedApplyJob().bufferedBatchApplierUseCase(log,
                mock(ReferenceLogAppliers.class), group, (reference, schema, applied, duration) -> {
                    // not measured here
                }, deadLetter -> {
                    // not announced here
                }, new net.skycomposer.sgc.gateway.logapply.application.service.InMemoryBufferedRegistrations(),
                java.util.Map::of, 100, 1000, DataSize.ofMegabytes(8), 1_000_000, java.time.Duration.ofSeconds(5),
                java.time.Duration.ofMinutes(5));
        final LeaderJobRegistrar registrar = mock(LeaderJobRegistrar.class);
        final AtomicReference<LeaderJobSettings> settings = new AtomicReference<>();
        final AtomicReference<LeaderJob> job = new AtomicReference<>();
        when(registrar.register(any(), any())).thenAnswer(call -> {
            settings.set(call.getArgument(0));
            job.set(call.getArgument(1));
            return (net.skycomposer.sgc.gateway.LeaderJobRegistration) () -> {
                // nothing to stop
            };
        });

        new BufferedApplyJob().bufferedBatchApply(registrar, applier, new BufferedApplyJob.Wake(Duration.ZERO),
                Duration.ofSeconds(1));
        job.get().run();

        assertThat(settings.get().kind()).isEqualTo(BufferedApplyJob.NAME);
        assertThat(settings.get().interval()).isEqualTo(Duration.ofSeconds(1));
    }
}
