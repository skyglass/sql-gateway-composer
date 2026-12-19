package net.skycomposer.sgc.gateway.intake.internal.adapter.scheduler;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.util.unit.DataSize;

import net.skycomposer.sgc.gateway.BackgroundWork;
import net.skycomposer.sgc.gateway.InstanceJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobFailureScope;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;

/**
 * The long reads' runner and its jobs (ADR-144): every instance renews the leases of the reads it runs, and the leader
 * fails the reads whose instance stopped, expires results past their time to live, and drops ended results.
 */
@Configuration(proxyBeanMethods = false)
@PrimaryAdapter
public class LongReadJobs {
    /** The name of the leader's job. */
    public static final String EXPIRY = "long-read-expiry";
    private static final String PREFIX = "${sgc.gateway.async-queries.";

    /**
     * @param reads      the long reads in the configuration database
     * @param databases  the reference databases
     * @param metrics    the measurements of the reads
     * @param background the gateway's threads
     * @param instance   this instance's ID in its group, or empty for an instance without a group
     * @param maxRunning the most reads one login runs at once
     * @param maxSize    the most a result holds
     * @param timeout    how long a read may run
     * @param timeToLive how long a result lives after its read completed
     * @param lease      how long a running read's lease lasts without renewal
     * @param schema     the schema of the results, which the apply login owns
     * @return the use case
     */
    @Bean
    @SuppressWarnings("java:S107") // one setting each, as Spring injects them
    public LongReadRunnerUseCase longReadRunnerUseCase(final LongReads reads, final LongReadDatabases databases,
            final LongReadMetrics metrics, final BackgroundWork background,
            @Value("${sgc.gateway.instance-group.instance-id:}") final String instance,
            @Value(PREFIX + "max-running-per-client}") final int maxRunning,
            @Value(PREFIX + "max-result-size}") final DataSize maxSize,
            @Value(PREFIX + "statement-timeout}") final Duration timeout,
            @Value(PREFIX + "result-ttl}") final Duration timeToLive,
            @Value(PREFIX + "lease}") final Duration lease,
            @Value(PREFIX + "results-schema}") final String schema) {
        return new LongReadRunnerUseCase(reads, databases, metrics, new LongReadRunnerUseCase.Settings(
                instance.isBlank() ? UUID.randomUUID().toString() : instance, maxRunning, maxSize.toBytes(), timeout,
                timeToLive, lease, schema), background.executor(), Clock.systemUTC());
    }

    /**
     * @param registrar the registrar of this instance's jobs
     * @param runner    the use case
     * @param lease     how long a running read's lease lasts without renewal
     * @return the job, closed with the application
     */
    @Bean(destroyMethod = "close")
    public AutoCloseable longReadLeases(final InstanceJobRegistrar registrar, final LongReadRunnerUseCase runner,
            @Value(PREFIX + "lease}") final Duration lease) {
        final Duration interval = lease.dividedBy(5);
        return registrar.register("long-read-leases", interval, lease, runner::renewLeases);
    }

    /**
     * @param registrar the registrar of leader jobs
     * @param runner    the use case
     * @param interval  how often the leader looks for reads to end
     * @return the job, closed with the application
     */
    @Bean(destroyMethod = "close")
    public LeaderJobRegistration longReadExpiry(final LeaderJobRegistrar registrar, final LongReadRunnerUseCase runner,
            @Value(PREFIX + "expiry-interval}") final Duration interval) {
        return registrar.register(new LeaderJobSettings(EXPIRY, interval, interval.multipliedBy(3),
                interval.multipliedBy(3)), () -> expire(runner));
    }

    /**
     * @param runner the use case
     * @throws LeaderJobFailure a dependency's failure when the configuration database cannot be reached
     */
    static void expire(final LongReadRunnerUseCase runner) throws LeaderJobFailure {
        try {
            runner.expire();
        } catch (final DataAccessResourceFailureException | TransientDataAccessException failure) {
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The configuration database is unavailable to the expiry of long reads.", failure);
        }
    }
}
