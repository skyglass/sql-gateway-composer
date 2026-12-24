package net.skycomposer.sgc.gateway.logapply.internal.adapter.scheduler;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobFailureScope;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.BufferedRegistrations;
import net.skycomposer.sgc.gateway.BufferedWriteCommits;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;
import net.skycomposer.sgc.gateway.logapply.application.port.DeadLetterAnnouncements;
import net.skycomposer.sgc.gateway.logapply.application.service.BufferedBatchApplierUseCase;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedApplyBatch;
import net.skycomposer.sgc.gateway.logapply.domain.UnappliedEntryAgeDomainService;

/** Runs the apply of the buffered schemas' write logs on the leader, every {@code sgc.gateway.buffer.apply.period}. */
@Configuration(proxyBeanMethods = false)
@PrimaryAdapter
public class BufferedApplyJob {
    /** The job's stable name. */
    public static final String NAME = "buffered-batch-apply";

    @Bean
    BufferedBatchApplierUseCase bufferedBatchApplierUseCase(final LoggedAsynchronousWrites log,
            final ReferenceLogAppliers appliers, final ObjectProvider<InstanceGroupEntries> group,
            final ApplyMetrics metrics, final DeadLetterAnnouncements announcements,
            final BufferedRegistrations registrations, final ExclusiveSchemaDatabases exclusives,
            @Value("${sgc.gateway.buffer.apply.max-transactions:100}") final int maxTransactions,
            @Value("${sgc.gateway.buffer.apply.max-statements:1000}") final int maxStatements,
            @Value("${sgc.gateway.buffer.apply.max-bytes:8MB}") final DataSize maxBytes,
            @Value("${sgc.gateway.buffer.apply.max-changed-rows:1000000000}") final long maxChangedRows,
            @Value("${sgc.gateway.schema-configurations.refresh-interval:5s}") final Duration registrationCheckInterval,
            @Value("${sgc.gateway.buffer.apply.unapplied-age-limit:1h}") final Duration unappliedAgeLimit) {
        return new BufferedBatchApplierUseCase(new BufferedBatchApplierUseCase.Sources(log, appliers, metrics,
                announcements, registrations, exclusives), () -> {
                    final InstanceGroupEntries entries = group.getIfAvailable();
                    return entries == null ? 0 : entries.term();
                }, new BufferedApplyBatch.Limits(maxTransactions, maxStatements, maxBytes.toBytes(),
                        maxChangedRows),
                registrationCheckInterval, System::nanoTime, new UnappliedEntryAgeDomainService(unappliedAgeLimit));
    }

    @Bean
    Wake bufferedApplyWake(@Value("${sgc.gateway.buffer.apply.max-delay:0ms}") final Duration maxDelay) {
        return new Wake(maxDelay);
    }

    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Bean(destroyMethod = "close")
    LeaderJobRegistration bufferedBatchApply(final LeaderJobRegistrar registrar,
            final BufferedBatchApplierUseCase applier, final Wake wake,
            @Value("${sgc.gateway.buffer.apply.period:1s}") final Duration period) {
        final LeaderJobRegistration registration = registrar.register(
                new LeaderJobSettings(NAME, period, period.multipliedBy(30)), () -> wake.ran(run(applier)));
        wake.registered(registration);
        return registration;
    }

    static BufferedBatchApplierUseCase.Run run(final BufferedBatchApplierUseCase applier) throws LeaderJobFailure {
        final BufferedBatchApplierUseCase.Run run = applier.applyAll();
        if (!run.failedReferences().isEmpty()) {
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The apply could not reach the references " + run.failedReferences() + ".", null);
        }
        return run;
    }

    /**
     * Wakes the apply when the write log grows (ADR-211), unless its last run ended on a conflict or was fenced: then
     * only the period starts the next run, so a conflict does not turn into a busy loop.
     */
    static final class Wake implements BufferedWriteCommits {
        private final Duration maxDelay;
        private final AtomicReference<LeaderJobRegistration> registration = new AtomicReference<>();
        private volatile boolean quiet = true;

        Wake(final Duration maxDelay) {
            this.maxDelay = maxDelay;
        }

        void registered(final LeaderJobRegistration job) {
            this.registration.set(job);
        }

        void ran(final BufferedBatchApplierUseCase.Run run) {
            this.quiet = run.conflicts() == 0 && !run.fenced();
        }

        // [impl -> dsn~wake-the-apply-by-an-in-memory-commit-signal~1]
        @Override
        public void committed(final String reference, final String schema) {
            final LeaderJobRegistration job = this.registration.get();
            if (job != null && this.quiet) {
                job.wake(this.maxDelay);
            }
        }
    }
}
