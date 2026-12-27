package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.time.Clock;
import java.util.List;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import java.time.Duration;
import java.util.concurrent.Executor;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.util.unit.DataSize;

import net.skycomposer.sgc.gateway.BufferedWriteCommits;
import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LeaderJobRegistrar;
import net.skycomposer.sgc.gateway.LeaderJobRegistration;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import io.micrometer.core.instrument.MeterRegistry;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferBacklogs;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog;
import net.skycomposer.sgc.storage.ObjectStorage;

/**
 * The buffered write log (ADR-149): in object storage and the instance group when the gateway has both, and otherwise
 * one that refuses every asynchronous transaction with the setting it misses.
 */
@Configuration(proxyBeanMethods = false)
class BufferedWriteLogConfiguration {

    @Bean
    BufferedWriteLogPositions bufferedWriteLogPositions(final ObjectProvider<BufferedWriteCommits> commits,
            @Value("${sgc.gateway.buffer.producer-max-in-flight:1000}") final int producerMaxInFlight) {
        // asked at each commit: the listener is the leader's apply job, which is built after the log
        return new BufferedWriteLogPositions((reference, schema) -> commits
                .ifAvailable(listener -> listener.committed(reference, schema)), producerMaxInFlight);
    }

    @Bean
    BufferedWriteAppliedPositions bufferedWriteAppliedPositions(final BufferedWriteLogPositions positions) {
        return new BufferedWriteAppliedPositions(positions);
    }

    @Bean
    BufferedWriteLogEnds bufferedWriteLogEnds(final BufferedWriteLogPositions positions) {
        return new BufferedWriteLogEnds(positions);
    }

    @Bean
    BufferedWriteLogHalts bufferedWriteLogHalts(final BufferedWriteLogPositions positions) {
        return new BufferedWriteLogHalts(positions);
    }

    @Bean
    BufferedWriteForgottenExclusions bufferedWriteForgottenExclusions(final BufferedWriteLogPositions positions) {
        return new BufferedWriteForgottenExclusions(positions);
    }

    @Bean
    BufferBacklogs bufferBacklogs(final BufferedWriteLogPositions positions, final MeterRegistry registry) {
        return new PositionsBufferBacklogs(positions, registry);
    }

    @Bean
    WriteLogInstallation writeLogInstallation(final ObjectProvider<InstanceGroupEntries> group,
            @Value("${sgc.gateway.instance-group.request-timeout:5s}") final Duration requestTimeout) {
        return new WriteLogInstallation(group::getIfAvailable, requestTimeout);
    }

    /** @return the write log's view of the object storage, under the installation's prefix; {@code null} without one */
    static ObjectStorage claimed(final ObjectStorage storage, final String prefix,
            final WriteLogInstallation installation) {
        return storage == null ? null : new ClaimedObjectStorage(storage, prefix, installation);
    }

    @Bean
    LoggedAsynchronousWrites loggedAsynchronousWrites(final ObjectProvider<ObjectStorage> storage,
            final ObjectProvider<InstanceGroupEntries> group, final BufferedWriteLogPositions positions,
            @Value("${sgc.gateway.object-storage.prefix:}") final String prefix,
            final WriteLogInstallation installation) {
        final ObjectStorage objects = claimed(storage.getIfAvailable(), prefix, installation);
        final InstanceGroupEntries entries = group.getIfAvailable();
        if (objects == null || entries == null) {
            return new LoggedAsynchronousWrites() {
                @Override
                public List<SchemaLog> logs() {
                    return List.of();
                }

                @Override
                public List<Logged> after(final String reference, final String schema, final long position,
                        final int limit) {
                    return List.of();
                }

                @Override
                public long appliedPosition(final String reference, final String schema) {
                    return 0;
                }

                @Override
                public List<LogApplier.TransactionOutcome> outcomes(final String reference, final String schema) {
                    return List.of();
                }

                @Override
                public void applied(final String reference, final String schema, final long position,
                        final List<LogApplier.TransactionOutcome> outcomes) {
                    // without the write log, nothing is applied
                }
            };
        }
        return new ObjectStorageLoggedAsynchronousWrites(objects, positions, entries, Clock.systemUTC());
    }

    @Bean
    WriteLogRetention writeLogRetention(final ObjectProvider<ObjectStorage> storage,
            final ObjectProvider<InstanceGroupEntries> group, final BufferedWriteLogPositions positions,
            @Value("${sgc.gateway.buffer.retention:7d}") final Duration retention, final MeterRegistry registry,
            @Value("${sgc.gateway.object-storage.prefix:}") final String prefix,
            final WriteLogInstallation installation) {
        return new WriteLogRetention(() -> claimed(storage.getIfAvailable(), prefix, installation),
                group::getIfAvailable, positions, retention, Clock.systemUTC(), registry);
    }

    @Bean
    TransactionLogCompaction transactionLogCompaction(final ObjectProvider<ObjectStorage> storage,
            final ObjectProvider<InstanceGroupEntries> group, final BufferedWriteLogPositions positions,
            @Value("${sgc.gateway.log.compaction.max-object-size:128MB}") final DataSize maxObjectSize,
            @Value("${sgc.gateway.log.compaction.max-age:1h}") final Duration maxAge, final MeterRegistry registry,
            @Value("${sgc.gateway.object-storage.prefix:}") final String prefix,
            final WriteLogInstallation installation) {
        return new TransactionLogCompaction(() -> claimed(storage.getIfAvailable(), prefix, installation),
                group::getIfAvailable, positions,
                new TransactionLogCompaction.Settings(maxObjectSize.toBytes(), maxAge), Clock.systemUTC(), registry);
    }

    @Bean(destroyMethod = "close")
    LeaderJobRegistration transactionLogCompactionJob(final LeaderJobRegistrar registrar,
            final TransactionLogCompaction compaction,
            @Value("${sgc.gateway.log.compaction.interval:1m}") final Duration interval) {
        return registrar.register(new LeaderJobSettings("transaction-log-compaction", interval,
                interval.multipliedBy(3)), compaction::run);
    }

    @Bean(destroyMethod = "close")
    LeaderJobRegistration writeLogRetentionJob(final LeaderJobRegistrar registrar, final WriteLogRetention retention,
            @Value("${sgc.gateway.buffer.cleanup-period:1h}") final Duration period) {
        return registrar.register(new LeaderJobSettings("buffered-write-retention", period, period.multipliedBy(3)),
                retention::run);
    }

    @Bean
    BufferedWriteLog bufferedWriteLog(final ObjectProvider<ObjectStorage> storage,
            final ObjectProvider<InstanceGroupEntries> group, final BufferedWriteLogPositions positions,
            @Value("${sgc.gateway.buffer.flush-interval:2ms}") final Duration flushInterval,
            @Value("${sgc.gateway.buffer.flush-size:1MB}") final DataSize flushSize,
            @Value("${sgc.gateway.instance-group.request-timeout:5s}") final Duration requestTimeout,
            @Qualifier("applicationTaskExecutor") final Executor uploads,
            @Qualifier("taskScheduler") final TaskScheduler timer,
            @Value("${sgc.gateway.object-storage.prefix:}") final String prefix,
            final WriteLogInstallation installation) {
        final InstanceGroupEntries entries = group.getIfAvailable();
        if (entries == null) {
            return new UnavailableBufferedWriteLog("an instance group");
        }
        final ObjectStorage objects = claimed(storage.getIfAvailable(), prefix, installation);
        if (objects == null) {
            return new UnavailableBufferedWriteLog("object storage");
        }
        return new ObjectStorageBufferedWriteLog(objects, entries, positions,
                new ObjectStorageBufferedWriteLog.Settings(flushInterval, flushSize.toBytes(), requestTimeout), uploads,
                timer);
    }
}
