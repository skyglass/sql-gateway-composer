package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.storage.FileSystemObjectStorage;

class ObjectStorageLoggedAsynchronousWritesTest {

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void forgetsTheExclusionsOfDeletedDeadLettersThroughTheInstanceGroup(@TempDir final Path bucket) {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(
                new FileSystemObjectStorage(bucket), positions, group, Clock.systemUTC());
        logged.applied("rewind-bank", "transfers", 2, List.of(
                new LogApplier.TransactionOutcome(1, "t-1", Optional.empty(), List.of(), Optional.of("23505")),
                new LogApplier.TransactionOutcome(2, "t-2", Optional.empty(), List.of(), Optional.of("23505"))));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> logged
                .exclusions("rewind-bank", "transfers").size() == 2);

        logged.forgetExclusions("rewind-bank", "transfers", List.of());
        logged.forgetExclusions("rewind-bank", "transfers", List.of(1L));
        assertThat(logged.exclusions("rewind-bank", "transfers")).containsOnlyKeys(2L);
        group.refusing = true;
        logged.forgetExclusions("rewind-bank", "transfers", List.of(2L));
        assertThat(logged.exclusions("rewind-bank", "transfers")).containsOnlyKeys(2L);
        assertThat(new LoggedAsynchronousWrites() {
            @Override
            public List<Logged> after(final String reference, final String schema, final long position,
                    final int limit) {
                return List.of();
            }

            @Override
            public void applied(final String reference, final String schema, final long position,
                    final List<LogApplier.TransactionOutcome> outcomes) {
                // only the defaults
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
            public List<SchemaLog> logs() {
                return List.of();
            }
        }.exclusions("rewind-bank", "transfers")).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void readsTheCommittedTransactionsOfASchemasLogInOrderFromTheirBatches(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(storage, group, positions,
                new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(1), 1, Duration.ofSeconds(2)),
                task -> Thread.ofVirtual().start(task), new SimpleAsyncTaskScheduler())) {
            for (final String id : List.of("1", "2", "3")) {
                log.append(deposit("transfers", id)).orTimeout(10, TimeUnit.SECONDS).join();
            }
            log.append(deposit("accounts", "9")).orTimeout(10, TimeUnit.SECONDS).join();
        }
        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());

        assertThat(logged.logs()).containsExactlyInAnyOrder(
                new LoggedAsynchronousWrites.SchemaLog("rewind-bank", "transfers", 3),
                new LoggedAsynchronousWrites.SchemaLog("rewind-bank", "accounts", 1));
        final List<LoggedAsynchronousWrites.Logged> after = logged.after("rewind-bank", "transfers", 1, 10);
        assertThat(after).extracting(LoggedAsynchronousWrites.Logged::position).containsExactly(2L, 3L);
        assertThat(after.getFirst().writes()).containsExactly(new LogApplier.Write(
                "INSERT INTO transfer (id, note) VALUES ($1, $2)", Arrays.asList("2", null)));
        assertThat(after.getFirst().searchPath()).isEqualTo("\"transfers\"");
        assertThat(logged.after("rewind-bank", "transfers", 0, 1)).hasSize(1);
        assertThat(logged.after("rewind-bank", "unknown", 0, 10)).isEmpty();
        assertThat(positions.backlog("rewind-bank", "transfers")).isEqualTo(3);
        logged.applied("rewind-bank", "transfers", 2);
        logged.applied("rewind-bank", "transfers", 1);
        assertThat(positions.backlog("rewind-bank", "transfers")).isEqualTo(1);
        assertThat(positions.backlog("rewind-bank", "accounts")).isEqualTo(1);
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.backlog("rewind-bank", "transfers")).isEqualTo(1);

        storage.list("").forEach(storage::delete);
        final ObjectStorageLoggedAsynchronousWrites uncached = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());
        assertThat(uncached.after("rewind-bank", "transfers", 0, 10)).as("the reference reads from memory")
                .extracting(LoggedAsynchronousWrites.Logged::position).containsExactly(3L);
        assertThat(uncached.afterFromStorage("rewind-bank", "transfers", 0, 10)).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void haltsTheLogAtAChangedOrMissingBatchAndGoesOnOnceItIsRestored(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(storage, group, positions,
                new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(1), 1, Duration.ofSeconds(2)),
                task -> Thread.ofVirtual().start(task), new SimpleAsyncTaskScheduler())) {
            for (final String id : List.of("1", "2")) {
                log.append(deposit("transfers", id)).orTimeout(10, TimeUnit.SECONDS).join();
            }
        }
        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());
        final String first = positions.committedAfter("rewind-bank", "transfers", 0, 1).getFirst().objectKey();
        final byte[] original = storage.read(first).orElseThrow();
        assertThat(positions.digest(first)).contains(IntakeBatch.sha256(original));
        final byte[] changed = original.clone();
        changed[changed.length - 1] ^= 1;
        storage.delete(first);
        storage.create(first, changed);

        assertThat(logged.afterFromStorage("rewind-bank", "transfers", 0, 10)).isEmpty();
        assertThat(positions.halt("rewind-bank", "transfers")).hasValueSatisfying(halt -> {
            assertThat(halt.position()).isEqualTo(1);
            assertThat(halt.damage()).isEqualTo("changed");
        });
        assertThat(logged.halts()).singleElement().asString().startsWith("E-SGC-177:").contains("transfers")
                .contains("position 1");
        assertThat(logged.after("rewind-bank", "transfers", 0, 10)).as("no database applies at or after the halt")
                .isEmpty();

        storage.delete(first);
        assertThat(logged.afterFromStorage("rewind-bank", "transfers", 0, 10)).isEmpty();
        assertThat(positions.halt("rewind-bank", "transfers")).isPresent();

        storage.create(first, original);
        logged.afterFromStorage("rewind-bank", "transfers", 0, 10);
        assertThat(positions.halts()).isEmpty();
        assertThat(logged.afterFromStorage("rewind-bank", "transfers", 0, 10))
                .extracting(LoggedAsynchronousWrites.Logged::position).containsExactly(1L, 2L);
        assertThat(logged.halts()).isEmpty();
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void fillsTheAcceptanceTimeSlotsOfAWriteInUtcWithMicroseconds() {
        final java.util.SortedMap<Integer, net.skycomposer.sgc.database.spi.SlotKind> decided = new java.util.TreeMap<>(
                java.util.Map.of(0, net.skycomposer.sgc.database.spi.SlotKind.DRAWN_NUMBER, 1,
                        net.skycomposer.sgc.database.spi.SlotKind.ACCEPTANCE_TIME));
        final AsynchronousTransaction.Write write = new AsynchronousTransaction.Write("INSERT INTO t VALUES ($1, $2, $3)",
                Arrays.asList("0.25", null, "teller"), decided);

        assertThat(ObjectStorageLoggedAsynchronousWrites.filled(write, 1_766_404_800_123_456L))
                .containsExactly("0.25", "2025-12-22 12:00:00.123456Z", "teller");
        final AsynchronousTransaction.Write plain = new AsynchronousTransaction.Write("DELETE FROM t", List.of());
        assertThat(ObjectStorageLoggedAsynchronousWrites.filled(plain, 1L)).isSameAs(plain.parameters());
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void keysAnAppliedPositionWithItsLastOutcomeSoNewerOutcomesOfAStuckPositionTakeEffect() {
        final LogApplier.TransactionOutcome third = new LogApplier.TransactionOutcome(3, "tx-3", Optional.empty(),
                List.of(1L), Optional.empty());
        final LogApplier.TransactionOutcome fourth = new LogApplier.TransactionOutcome(4, "tx-4", Optional.empty(),
                List.of(), Optional.of("23505"));

        assertThat(ObjectStorageLoggedAsynchronousWrites.appliedKey("rewind-bank", "bank", 2, List.of()))
                .isEqualTo("applied/rewind-bank/bank/2");
        assertThat(ObjectStorageLoggedAsynchronousWrites.appliedKey("rewind-bank", "bank", 2, List.of(fourth, third)))
                .isEqualTo("applied/rewind-bank/bank/2/4");
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void namesWhenTheInstanceGroupAcceptedTheOldestTransactionItsReferenceHasNotApplied(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(positions),
                new AtomicLong());
        final java.time.Instant before = java.time.Instant.now().minusSeconds(1);
        try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(storage, group, positions,
                new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(1), 1, Duration.ofSeconds(2)),
                task -> Thread.ofVirtual().start(task), new SimpleAsyncTaskScheduler())) {
            for (final String id : List.of("1", "2")) {
                log.append(deposit("transfers", id)).orTimeout(10, TimeUnit.SECONDS).join();
            }
        }
        final ObjectStorageLoggedAsynchronousWrites logged = new ObjectStorageLoggedAsynchronousWrites(storage,
                positions, group, Clock.systemUTC());

        final Optional<java.time.Instant> oldest = logged.oldestUnapplied("rewind-bank", "transfers");
        logged.applied("rewind-bank", "transfers", 2, List.of());

        assertThat(oldest).hasValueSatisfying(accepted -> assertThat(accepted).isAfter(before)
                .isBeforeOrEqualTo(java.time.Instant.now()));
        assertThat(logged.oldestUnapplied("rewind-bank", "transfers")).isEmpty();
        assertThat(logged.oldestUnapplied("rewind-bank", "archive")).isEmpty();
    }

    private static AsynchronousTransaction deposit(final String schema, final String id) {
        return new AsynchronousTransaction("rewind-bank", schema, List.of(new AsynchronousTransaction.Write(
                "INSERT INTO transfer (id, note) VALUES ($1, $2)", Arrays.asList(id, null))), Optional.empty(),
                "\"" + schema + "\"", "teller");
    }
}
