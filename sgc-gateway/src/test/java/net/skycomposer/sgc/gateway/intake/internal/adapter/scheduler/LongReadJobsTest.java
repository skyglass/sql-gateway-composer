package net.skycomposer.sgc.gateway.intake.internal.adapter.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.util.unit.DataSize;

import net.skycomposer.sgc.gateway.BackgroundWork;
import net.skycomposer.sgc.gateway.InstanceJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJob;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobFailureScope;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;

class LongReadJobsTest {
    private final LongReadJobs jobs = new LongReadJobs();

    @Test
    void buildsTheRunnerWithAnInstanceIdEvenWithoutAGroup() {
        final BackgroundWork background = mock(BackgroundWork.class);
        final Executor threads = mock(Executor.class);
        when(background.executor()).thenReturn(threads);
        for (final String instance : new String[] { "", "gw-1" }) {
            assertThat(this.jobs.longReadRunnerUseCase(mock(LongReads.class), mock(LongReadDatabases.class),
                    mock(LongReadMetrics.class), background, instance, 4, DataSize.ofGigabytes(1), Duration.ofHours(1),
                    Duration.ofHours(1), Duration.ofSeconds(10), "sgc_results")).isNotNull();
        }
    }

    @Test
    void renewsLeasesFiveTimesPerLeaseOnEveryInstance() {
        final InstanceJobRegistrar registrar = mock(InstanceJobRegistrar.class);
        final AutoCloseable registered = mock(AutoCloseable.class);
        when(registrar.register(eq("long-read-leases"), eq(Duration.ofSeconds(2)), eq(Duration.ofSeconds(10)),
                any())).thenReturn(registered);
        final LongReadRunnerUseCase runner = mock(LongReadRunnerUseCase.class);
        assertThat(this.jobs.longReadLeases(registrar, runner, Duration.ofSeconds(10))).isSameAs(registered);
        final ArgumentCaptor<Runnable> job = ArgumentCaptor.forClass(Runnable.class);
        verify(registrar).register(eq("long-read-leases"), any(), any(), job.capture());
        job.getValue().run();
        verify(runner).renewLeases();
    }

    @Test
    void expiresOnTheLeaderAndReportsAnUnreachableConfigurationDatabaseAsADependencysFailure() throws Exception {
        final LeaderJobRegistrar registrar = mock(LeaderJobRegistrar.class);
        final LongReadRunnerUseCase runner = mock(LongReadRunnerUseCase.class);
        final ArgumentCaptor<LeaderJobSettings> settings = ArgumentCaptor.forClass(LeaderJobSettings.class);
        final ArgumentCaptor<LeaderJob> job = ArgumentCaptor.forClass(LeaderJob.class);
        final LeaderJobRegistration registration = mock(LeaderJobRegistration.class);
        when(registrar.register(settings.capture(), job.capture())).thenReturn(registration);
        this.jobs.longReadExpiry(registrar, runner, Duration.ofSeconds(10));
        assertThat(settings.getValue().kind()).isEqualTo(LongReadJobs.EXPIRY);
        assertThat(settings.getValue().overdueLimit()).isEqualTo(Duration.ofSeconds(30));
        job.getValue().run();
        verify(runner).expire();
        doThrow(new DataAccessResourceFailureException("down")).when(runner).expire();
        assertThat(catchThrowableOfType(LeaderJobFailure.class, () -> LongReadJobs.expire(runner)).scope())
                .isEqualTo(LeaderJobFailureScope.DEPENDENCY);
    }
}
