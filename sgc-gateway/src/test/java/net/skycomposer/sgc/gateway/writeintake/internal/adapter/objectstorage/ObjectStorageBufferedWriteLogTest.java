package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.IntakeBatchTest.transaction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.storage.FileSystemObjectStorage;
import net.skycomposer.sgc.storage.ObjectStorage;
import net.skycomposer.sgc.storage.ObjectStorageUnavailableException;

class ObjectStorageBufferedWriteLogTest {
    private static final Executor THREADS = task -> Thread.ofVirtual().start(task);
    private static final TaskScheduler TIMER = new SimpleAsyncTaskScheduler();
    private static final Duration LONG = Duration.ofSeconds(10);

    /** The instance group in one process: it commits every proposal at once and applies it to every peer's state. */
    static final class OneProcessGroup implements InstanceGroupEntries {
        private final String id;
        private final List<BufferedWriteLogPositions> peers;
        private final AtomicLong index;
        private final List<String> proposed = new ArrayList<>();
        boolean refusing;

        OneProcessGroup(final String id, final List<BufferedWriteLogPositions> peers, final AtomicLong index) {
            this.id = id;
            this.peers = peers;
            this.index = index;
        }

        @Override
        public String instanceId() {
            return this.id;
        }

        @Override
        public long term() {
            return 1;
        }

        @Override
        public synchronized CompletableFuture<Long> propose(final String kind, final String idempotencyKey,
                final byte[] metadata) {
            if (this.refusing) {
                return CompletableFuture.failedFuture(new IllegalStateException("E-SGC-60: no majority"));
            }
            synchronized (this.index) {
                final long committed = this.index.incrementAndGet();
                this.proposed.add(idempotencyKey);
                for (final BufferedWriteLogPositions peer : this.peers) {
                    if (BufferedWriteLogPositions.REMOVED_KIND.equals(kind)) {
                        peer.removed(IntakeBatch.read(metadata, IntakeBatch::readText));
                    } else if (BufferedWriteLogPositions.HALT_KIND.equals(kind)) {
                        new BufferedWriteLogHalts(peer).apply(committed, metadata);
                    } else if (BufferedWriteLogPositions.FORGOTTEN_KIND.equals(kind)) {
                        new BufferedWriteForgottenExclusions(peer).apply(committed, metadata);
                    } else if (BufferedWriteLogPositions.COMPACTED_KIND.equals(kind)) {
                        TransactionLogCompaction.switchTo(peer, metadata);
                    } else if (BufferedWriteLogPositions.ENDED_KIND.equals(kind)) {
                        new BufferedWriteLogEnds(peer).apply(committed, metadata);
                    } else {
                        (BufferedWriteLogPositions.APPLIED_KIND.equals(kind) ? new BufferedWriteAppliedPositions(peer)
                                : peer).apply(committed, metadata);
                    }
                }
                return CompletableFuture.completedFuture(committed);
            }
        }
    }

    private static ObjectStorageBufferedWriteLog log(final ObjectStorage storage, final InstanceGroupEntries group,
            final BufferedWriteLogPositions positions, final Duration interval, final long size) {
        return new ObjectStorageBufferedWriteLog(storage, group, positions,
                new ObjectStorageBufferedWriteLog.Settings(interval, size, Duration.ofSeconds(2)),
                new ObjectStorageBufferedWriteLog.Threads(THREADS, TIMER), 0);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void startsAfterTheObjectsOfAnEarlierLogOfTheSameTermWithoutTryingTheirKeys(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        final ObjectStorageBufferedWriteLog.Settings eachAtOnce = new ObjectStorageBufferedWriteLog.Settings(
                Duration.ofMillis(1), 1, Duration.ofSeconds(2));
        try (ObjectStorageBufferedWriteLog earlier = new ObjectStorageBufferedWriteLog(storage, group, positions,
                eachAtOnce, THREADS, TIMER)) {
            for (int number = 0; number < 3; ++number) {
                earlier.append(transaction("transfers", null)).orTimeout(10, TimeUnit.SECONDS).join();
            }
        }
        final List<String> before = List.copyOf(group.proposed);
        try (ObjectStorageBufferedWriteLog restarted = new ObjectStorageBufferedWriteLog(storage, group, positions,
                eachAtOnce, THREADS, TIMER)) {
            restarted.append(transaction("transfers", null)).orTimeout(10, TimeUnit.SECONDS).join();
        }
        assertThat(storage.list("intake/")).hasSize(4);
        assertThat(group.proposed).hasSize(4);
        assertThat(group.proposed.getLast()).isGreaterThan(before.stream().max(String::compareTo).orElseThrow());
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersEveryTransactionOfABatchOnceItsObjectIsStoredAndItsMetadataCommitted(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ofMillis(200), 1 << 20)) {
            final List<CompletableFuture<BufferAcceptance>> answers = new ArrayList<>();
            for (int number = 0; number < 5; ++number) {
                answers.add(log.append(transaction("transfers", null)));
            }
            answers.forEach(answer -> assertThat(answer.orTimeout(10, TimeUnit.SECONDS).join()
                    .resend()).isFalse());

            assertThat(storage.list("intake/")).hasSize(1).first().asString()
                    .matches("intake/gw-1/0{19}1/0{19}1");
            assertThat(group.proposed).containsExactlyElementsOf(storage.list("intake/"));
            final IntakeBatch stored = IntakeBatch.readContent(storage.list("intake/").getFirst(),
                    storage.read(storage.list("intake/").getFirst()).orElseThrow());
            assertThat(stored.transactions()).extracting(IntakeBatch.Logged::transactionId)
                    .containsExactlyElementsOf(answers.stream().map(answer -> answer.join().transactionId()).toList());
            assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(5);
        }
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void closingWritesThePendingBatchAtOnceWithoutWaitingForTheFlushInterval(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        final CompletableFuture<BufferAcceptance> pending;
        final long started = System.nanoTime();
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ofHours(1), 1_000_000)) {
            pending = log.append(transaction("transfers", null));
            assertThat(pending).isNotDone();
        }

        assertThat(pending).succeedsWithin(Duration.ofSeconds(5));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(storage.list("intake/")).hasSize(1);
    }

    @Test
    void writesABatchAtOnceWhenItReachesTheFlushSize(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ofHours(1), 1)) {
            log.append(transaction("transfers", null)).orTimeout(10, TimeUnit.SECONDS).join();
            log.append(transaction("transfers", null)).orTimeout(10, TimeUnit.SECONDS).join();
            assertThat(storage.list("intake/")).hasSize(2);
        }
    }

    @Test
    void writesTheBatchBeforeItsMetadataOutgrowsTheGroupsEntry(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        final String key = "k".repeat(1_000);
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ofMillis(300), 1 << 30)) {
            final List<CompletableFuture<BufferAcceptance>> answers = new ArrayList<>();
            for (int number = 0; number < 100; ++number) {
                answers.add(log.append(transaction("transfers", key + number)));
            }
            answers.forEach(answer -> answer.orTimeout(10, TimeUnit.SECONDS).join());
            assertThat(storage.list("intake/")).hasSizeGreaterThan(1);
            assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(100);
        }
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void twoInstancesWritingTheSameSchemasLogLoseNoTransactionAndDuplicateNone(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions first = new BufferedWriteLogPositions();
        final BufferedWriteLogPositions second = new BufferedWriteLogPositions();
        final AtomicLong index = new AtomicLong();
        final List<BufferedWriteLogPositions> peers = List.of(first, second);
        try (ObjectStorageBufferedWriteLog one = log(storage, new OneProcessGroup("gw-1", peers, index), first,
                Duration.ofMillis(1), 1 << 20);
                ObjectStorageBufferedWriteLog two = log(storage, new OneProcessGroup("gw-2", peers, index), second,
                        Duration.ofMillis(1), 1 << 20)) {
            final List<CompletableFuture<BufferAcceptance>> answers = new ArrayList<>();
            for (int number = 0; number < 200; ++number) {
                answers.add((number % 2 == 0 ? one : two).append(transaction("transfers", null)));
            }
            final List<String> ids = answers.stream()
                    .map(answer -> answer.orTimeout(10, TimeUnit.SECONDS).join().transactionId())
                    .toList();

            assertThat(first.committedAfter("rewind-bank", "transfers", 0, 1_000))
                    .isEqualTo(second.committedAfter("rewind-bank", "transfers", 0, 1_000))
                    .extracting(BufferedWriteLogPositions.Committed::transactionId)
                    .containsExactlyInAnyOrderElementsOf(ids).doesNotHaveDuplicates();
        }
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersAResendWithTheFirstTransactionsIdOnAnyInstance(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions first = new BufferedWriteLogPositions();
        final BufferedWriteLogPositions second = new BufferedWriteLogPositions();
        final AtomicLong index = new AtomicLong();
        final List<BufferedWriteLogPositions> peers = List.of(first, second);
        try (ObjectStorageBufferedWriteLog one = log(storage, new OneProcessGroup("gw-1", peers, index), first,
                Duration.ofMillis(1), 1 << 20);
                ObjectStorageBufferedWriteLog two = log(storage, new OneProcessGroup("gw-2", peers, index), second,
                        Duration.ofMillis(1), 1 << 20)) {
            final BufferAcceptance answer = one.append(transaction("transfers", "pay-4711")).join();
            final BufferAcceptance resend = two.append(transaction("transfers", "pay-4711")).join();

            assertThat(resend).isEqualTo(new BufferAcceptance(answer.transactionId(), true, answer.position()));
            assertThat(first.lastPosition("rewind-bank", "transfers")).isEqualTo(1);
        }
    }

    @Test
    void takesTheNextSequenceWhenAnObjectOfItsKeyExists(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        storage.create("intake/gw-1/00000000000000000001/00000000000000000001", new byte[] { 1 });
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ZERO, 1 << 20)) {
            log.append(transaction("transfers", null)).join();
            assertThat(group.proposed).containsExactly("intake/gw-1/00000000000000000001/00000000000000000002");
        }
    }

    @Test
    void takesAnObjectWhoseCreateLostItsAnswerWhenItHoldsTheBatchsBytes(@TempDir final Path bucket) {
        final FileSystemObjectStorage files = new FileSystemObjectStorage(bucket);
        final ObjectStorage answerLost = new DelegatingStorage(files) {
            @Override
            public CreateOutcome create(final String key, final byte[] content) {
                files.create(key, content);
                throw new ObjectStorageUnavailableException(ObjectStorage.BucketState.UNREACHABLE, "E-OBJ-1: the answer was lost");
            }
        };
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = log(answerLost, group, positions, Duration.ZERO, 1 << 20)) {
            assertThat(log.append(transaction("transfers", null)).join().resend()).isFalse();
            assertThat(files.list("intake/")).hasSize(1);
        }
    }

    @Test
    void failsEveryTransactionOfABatchThatWasNotStored(@TempDir final Path bucket) {
        final ObjectStorage unavailable = new DelegatingStorage(new FileSystemObjectStorage(bucket)) {
            @Override
            public CreateOutcome create(final String key, final byte[] content) {
                throw new ObjectStorageUnavailableException(ObjectStorage.BucketState.UNREACHABLE, "E-OBJ-1: unreachable");
            }
        };
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        try (ObjectStorageBufferedWriteLog log = log(unavailable, group, positions, Duration.ofMillis(50), 1 << 20)) {
            final CompletableFuture<BufferAcceptance> first = log.append(transaction("transfers", null));
            final CompletableFuture<BufferAcceptance> second = log.append(transaction("transfers", null));
            assertThatThrownBy(first::join).hasMessageContaining("E-SGC-105").hasMessageContaining("unreachable");
            assertThatThrownBy(second::join).hasMessageContaining("E-SGC-105");
            assertThat(group.proposed).isEmpty();
        }
    }

    @Test
    void failsABatchTheGroupDidNotCommitAndLeavesItsObjectAnOrphan(@TempDir final Path bucket) {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(bucket);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final OneProcessGroup group = new OneProcessGroup("gw-1", List.of(positions), new AtomicLong());
        group.refusing = true;
        try (ObjectStorageBufferedWriteLog log = log(storage, group, positions, Duration.ZERO, 1 << 20)) {
            assertThatThrownBy(log.append(transaction("transfers", null))::join).hasMessageContaining("E-SGC-105")
                    .hasMessageContaining("E-SGC-60");
            assertThat(storage.list("intake/")).hasSize(1);
            assertThat(positions.lastPosition("rewind-bank", "transfers")).isZero();
        }
    }

    @Test
    void refusesATransactionWhoseMetadataAloneOutgrowsABatch(@TempDir final Path bucket) {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        try (ObjectStorageBufferedWriteLog log = log(new FileSystemObjectStorage(bucket),
                new OneProcessGroup("gw-1", List.of(positions), new AtomicLong()), positions, Duration.ZERO, 1)) {
            final AsynchronousTransaction huge = transaction("transfers", "k".repeat(70_000));
            assertThatThrownBy(log.append(huge)::join).hasMessageContaining("E-SGC-106");
        }
    }

    @Test
    void refusesSettingsOutOfRange() {
        assertThatThrownBy(() -> new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(-1), 1, LONG))
                .hasMessageContaining("E-SGC-104");
        assertThatThrownBy(() -> new ObjectStorageBufferedWriteLog.Settings(Duration.ZERO, 0, LONG))
                .hasMessageContaining("E-SGC-104");
    }

    @Test
    void aGatewayWithoutGroupOrStorageRefusesEveryAsynchronousTransaction() {
        assertThatThrownBy(new UnavailableBufferedWriteLog("an instance group")
                .append(transaction("transfers", null))::join).hasMessageContaining("E-SGC-107")
                .hasMessageContaining("an instance group");
    }

    @Test
    void aGatewayWithoutGroupOrStorageKnowsNoTransactionAndNoOutcome() {
        final UnavailableBufferedWriteLog log = new UnavailableBufferedWriteLog("an instance group");
        assertThat(log.known("rewind-bank", "pay-1")).isEmpty();
        assertThat(log.appliedPosition("rewind-bank", "transfers")).isZero();
        assertThat(log.outcome("rewind-bank", "transfers", 1)).isEmpty();
        assertThat(log.appliedUpTo("rewind-bank", "transfers", 1)).isDone();
    }

    /** A storage that passes every call on, for tests that change one. */
    private static class DelegatingStorage implements ObjectStorage {
        private final ObjectStorage delegate;

        DelegatingStorage(final ObjectStorage delegate) {
            this.delegate = delegate;
        }

        @Override
        public CreateOutcome create(final String key, final byte[] content) {
            return this.delegate.create(key, content);
        }

        @Override
        public Optional<byte[]> read(final String key) {
            return this.delegate.read(key);
        }

        @Override
        public List<String> list(final String prefix) {
            return this.delegate.list(prefix);
        }

        @Override
        public void delete(final String key) {
            this.delegate.delete(key);
        }

        @Override
        public BucketCheck checkBucket() {
            return this.delegate.checkBucket();
        }
    }
}
