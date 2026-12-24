package net.skycomposer.sgc.gateway.logapply.internal.adapter.scheduler;

import java.time.Clock;
import java.time.Duration;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobFailureScope;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;
import net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterPurgerUseCase;

/**
 * Deletes the apply's dead letters after their retention as a leader job, every {@code sgc.gateway.purge.interval}, and
 * counts the overdue ones; a start whose alert age is not shorter than the retention is refused.
 */
@Configuration(proxyBeanMethods = false)
@PrimaryAdapter
public class DeadLetterPurgeJob {
    /** The job's stable name. */
    public static final String NAME = "dead-letter-purge";

    @Bean
    DeadLetterPurgerUseCase deadLetterPurgerUseCase(final LoggedAsynchronousWrites log,
            final ReferenceLogAppliers appliers, final ExclusiveSchemaDatabases exclusives, final ApplyMetrics metrics,
            @Value("${sgc.gateway.apply.dead-letter-retention:7d}") final Duration retention,
            @Value("${sgc.gateway.apply.dead-letter-alert-age:3d}") final Duration alertAge) {
        return new DeadLetterPurgerUseCase(log, appliers, exclusives, metrics,
                new DeadLetterPurgerUseCase.Ages(retention, alertAge), Clock.systemUTC());
    }

    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Bean(destroyMethod = "close")
    LeaderJobRegistration deadLetterPurge(final LeaderJobRegistrar registrar, final DeadLetterPurgerUseCase purger,
            @Value("${sgc.gateway.purge.interval}") final Duration interval) {
        return registrar.register(new LeaderJobSettings(NAME, interval, interval.multipliedBy(3)), () -> run(purger));
    }

    static DeadLetterPurgerUseCase.Purge run(final DeadLetterPurgerUseCase purger) throws LeaderJobFailure {
        final DeadLetterPurgerUseCase.Purge purge = purger.purge();
        if (!purge.failures().isEmpty()) {
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The dead-letter purge could not reach the databases " + purge.failures() + ".", null);
        }
        return purge;
    }
}
