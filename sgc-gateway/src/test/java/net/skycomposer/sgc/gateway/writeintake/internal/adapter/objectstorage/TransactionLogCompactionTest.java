package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.storage.FileSystemObjectStorage;

class TransactionLogCompactionTest {
    private static final String IDENTITY = "log-1";

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void keepsAnExclusiveLogInPerLogObjectsAfterTheRetentionRemovedItsBatches(@TempDir final Path bucket)
            throws LeaderJobFailure {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        append(storage, group, positions, "1", "2", "3");
        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());
        logged.applied("rewind-bank", "bank", 3, List.of());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                .until(() -> logged.appliedPosition("rewind-bank", "bank") == 3);

        compaction(storage, group, positions).run();
        new WriteLogRetention(() -> storage, () -> group, positions, Duration.ZERO,
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry()).run();

        assertThat(storage.list("intake/")).isEmpty();
        assertThat(storage.list("logs/")).containsExactly(TransactionLogObject.key(IDENTITY, 1));
        assertThat(logged.after("rewind-bank", "bank", 0, 10)).extracting(LoggedAsynchronousWrites.Logged::position)
                .containsExactly(1L, 2L, 3L);
        assertThat(logged.after("rewind-bank", "bank", 1, 1)).extracting(LoggedAsynchronousWrites.Logged::position)
                .containsExactly(2L);
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.lastCompacted("rewind-bank", "bank")).contains(
                positions.lastCompacted("rewind-bank", "bank").orElseThrow());
        assertThat(restored.exclusiveLogs()).containsValue(IDENTITY);
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void readsTheSameTransactionsWithTheSameAcceptanceTimesBeforeAndAfterTheCompaction(@TempDir final Path bucket)
            throws LeaderJobFailure {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        append(storage, group, positions, "1", "2", "3");
        final List<LoggedAsynchronousWrites.Logged> before = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC()).after("rewind-bank", "bank", 0, 10);
        positions.applied("rewind-bank", "bank", 3, 1);

        compaction(storage, group, positions).run();
        new WriteLogRetention(() -> storage, () -> group, positions, Duration.ZERO,
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry()).run();

        assertThat(storage.list("intake/")).isEmpty();
        assertThat(before).hasSize(3).allSatisfy(logged -> assertThat(logged.writes().getFirst().parameters().get(1))
                .isNotNull());
        assertThat(new ObjectStorageLoggedAsynchronousWrites(storage, positions, group, Clock.systemUTC())
                .after("rewind-bank", "bank", 0, 10)).isEqualTo(before);
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void readsOnFromTheBatchesAfterTheLastCompactedPosition(@TempDir final Path bucket) throws LeaderJobFailure {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        append(storage, group, positions, "1", "2");
        positions.applied("rewind-bank", "bank", 2, 1);
        compaction(storage, group, positions).run();
        append(storage, group, positions, "3");

        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());
        assertThat(logged.after("rewind-bank", "bank", 0, 10)).extracting(LoggedAsynchronousWrites.Logged::position)
                .containsExactly(1L, 2L, 3L);
        assertThat(logged.after("rewind-bank", "bank", 2, 10)).extracting(LoggedAsynchronousWrites.Logged::position)
                .containsExactly(3L);
        assertThat(positions.compactable("rewind-bank", "bank")).isEmpty();
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void stopsTheReadAtAChangedPerLogObject(@TempDir final Path bucket) throws Exception {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        append(storage, group, positions, "1", "2");
        positions.applied("rewind-bank", "bank", 2, 1);
        compaction(storage, group, positions).run();
        final String key = TransactionLogObject.key(IDENTITY, 1);
        final byte[] content = storage.read(key).orElseThrow();
        content[content.length - 3] ^= 1;
        storage.delete(key);
        storage.create(key, content);

        assertThat(new ObjectStorageLoggedAsynchronousWrites(storage, positions, group, Clock.systemUTC())
                .after("rewind-bank", "bank", 0, 10)).isEmpty();
        assertThat(Files.exists(bucket)).isTrue();
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void rebuildsALostIndexFromThePerLogObjectsUpToTheLastCompactedPosition(@TempDir final Path bucket)
            throws LeaderJobFailure {
        final FileSystemObjectStorage storage = compactedTwice(bucket);
        final BufferedWriteLogPositions lost = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(lost), new AtomicLong());

        compaction(storage, group, lost).run();

        assertThat(lost.lastCompacted("rewind-bank", "bank")).hasValueSatisfying(range -> assertThat(range.last())
                .isEqualTo(3));
        assertThat(lost.lastPosition("rewind-bank", "bank")).isEqualTo(3);
        assertThat(lost.appliedPosition("rewind-bank", "bank")).isEqualTo(3);
        assertThat(lost.exclusiveLogs()).containsValue(IDENTITY);
        assertThat(new ObjectStorageLoggedAsynchronousWrites(storage, lost, group, Clock.systemUTC())
                .after("rewind-bank", "bank", 0, 10)).extracting(LoggedAsynchronousWrites.Logged::position)
                .containsExactly(1L, 2L, 3L);
        final int switched = group.proposed.size();
        compaction(storage, group, lost).run();
        assertThat(group.proposed).hasSize(switched);
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void refusesTheRebuildOfALogWithAGapAChangedObjectOrNewTransactionsFirst(@TempDir final Path bucket)
            throws Exception {
        final FileSystemObjectStorage storage = compactedTwice(bucket);
        final String first = TransactionLogObject.key(IDENTITY, 1);
        final byte[] kept = storage.read(first).orElseThrow();
        storage.delete(first);
        assertThat(rebuilt(storage, false)).isEmpty();

        final byte[] changed = kept.clone();
        changed[changed.length - 3] ^= 1;
        storage.create(first, changed);
        assertThat(rebuilt(storage, false)).isEmpty();

        storage.delete(first);
        storage.create(first, kept);
        assertThat(rebuilt(storage, true)).isEmpty();
        assertThat(rebuilt(storage, false)).isPresent();
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void neverRebuildsTheLogOfADroppedSchema(@TempDir final Path bucket) throws LeaderJobFailure {
        final FileSystemObjectStorage storage = compactedTwice(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        positions.ended("rewind-bank", "bank", IDENTITY, 1);
        compaction(storage, group, positions).run();
        assertThat(storage.list("logs/")).contains("logs/" + IDENTITY + "/ended");

        final BufferedWriteLogPositions lost = new BufferedWriteLogPositions();
        compaction(storage, new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(lost),
                new AtomicLong()), lost).run();
        assertThat(lost.lastCompacted("rewind-bank", "bank")).isEmpty();
    }

    /** @return a bucket whose log of three transactions is in two per-log objects, and none of its batches */
    private static FileSystemObjectStorage compactedTwice(final Path bucket) throws LeaderJobFailure {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        append(storage, group, positions, "1", "2");
        positions.applied("rewind-bank", "bank", 2, 1);
        compaction(storage, group, positions).run();
        append(storage, group, positions, "3");
        positions.applied("rewind-bank", "bank", 3, 1);
        compaction(storage, group, positions).run();
        assertThat(storage.list("logs/")).hasSize(2);
        return storage;
    }

    /** @return the last compacted range a lost index got from the rebuild, after one new transaction when asked */
    private static Optional<BufferedWriteLogPositions.Compacted> rebuilt(final FileSystemObjectStorage storage,
            final boolean writtenFirst) throws LeaderJobFailure {
        final BufferedWriteLogPositions lost = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(lost), new AtomicLong());
        if (writtenFirst) {
            append(storage, group, lost, "9");
        }
        compaction(storage, group, lost).run();
        return lost.lastCompacted("rewind-bank", "bank");
    }

    private static TransactionLogCompaction compaction(final FileSystemObjectStorage storage,
            final ObjectStorageBufferedWriteLogTest.OneProcessGroup group,
            final BufferedWriteLogPositions positions) {
        return new TransactionLogCompaction(() -> storage, () -> group, positions,
                new TransactionLogCompaction.Settings(Long.MAX_VALUE, Duration.ZERO),
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry());
    }

    private static void append(final FileSystemObjectStorage storage,
            final ObjectStorageBufferedWriteLogTest.OneProcessGroup group, final BufferedWriteLogPositions positions,
            final String... ids) {
        try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(storage, group, positions,
                new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(1), 1, Duration.ofSeconds(2)),
                task -> Thread.ofVirtual().start(task), new SimpleAsyncTaskScheduler())) {
            for (final String id : ids) {
                log.append(new AsynchronousTransaction("rewind-bank", "bank", List.of(new AsynchronousTransaction.Write(
                        "INSERT INTO transfers (id, booked_at) VALUES ($1, $2)", Arrays.asList(id, null),
                        new java.util.TreeMap<>(java.util.Map.of(1, SlotKind.ACCEPTANCE_TIME)))),
                        Optional.empty(), "\"bank\"", "teller", Optional.empty(), Optional.empty(), false,
                        Optional.of(IDENTITY))).orTimeout(10, TimeUnit.SECONDS).join();
            }
        }
    }
}
