package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.time.Clock;
import java.time.Duration;

import org.springframework.context.ApplicationContext;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.storage.ObjectStorage;

/** Lets an acceptance test pass the write log's retention at once, on the application's own object storage. */
public final class WriteLogRetentionProbe {
    private WriteLogRetentionProbe() {
    }

    /**
     * Removes every batch the retention may remove, as if `sgc.gateway.buffer.retention` had passed.
     *
     * @param application the gateway's application context
     * @throws LeaderJobFailure when object storage cannot be reached
     */
    public static void passTheRetention(final ApplicationContext application) throws LeaderJobFailure {
        final ObjectStorage storage = BufferedWriteLogConfiguration.claimed(application.getBean(ObjectStorage.class),
                application.getEnvironment().getProperty("sgc.gateway.object-storage.prefix", ""),
                application.getBean(WriteLogInstallation.class));
        new TransactionLogCompaction(() -> storage, () -> application.getBean(InstanceGroupEntries.class),
                application.getBean(BufferedWriteLogPositions.class),
                new TransactionLogCompaction.Settings(Long.MAX_VALUE, Duration.ZERO),
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry()).run();
        new WriteLogRetention(() -> storage, () -> application.getBean(InstanceGroupEntries.class),
                application.getBean(BufferedWriteLogPositions.class), Duration.ZERO,
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry()).run();
    }
}
