package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.operations.internal.adapter.raft.InstanceGroupPeers;
import net.skycomposer.sgc.gateway.operations.internal.adapter.raft.InstanceGroupSharedEntries;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.storage.FileSystemObjectStorage;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * The compaction of an exclusive schema's transaction log in a real instance group of three peers sharing one bucket
 * (ADR-156, ADR-52): two compactors of the same range at once leave one per-log object and switch every peer's index
 * once, a reader that started before the switch reads every entry the same afterwards, and a former leader's switch
 * changes no index.
 */
@Tag("Slow")
class TransactionLogCompactionIT {
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String IDENTITY = "log-it";

    // [itest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void twoCompactorsAndAFormerLeaderLeaveOneChainedLogThatEveryPeerReadsTheSame(@TempDir final Path directory)
            throws Exception {
        final FileSystemObjectStorage storage = new FileSystemObjectStorage(directory.resolve("bucket"));
        try (InstanceGroupPeers peers = InstanceGroupPeers.of(directory.resolve("group"), 3,
                TestCertificateAuthority.instances())) {
            final List<String> ids = List.of("gw-1", "gw-2", "gw-3");
            final List<BufferedWriteLogPositions> all = start(peers, ids);
            final BufferedWriteLogPositions first = all.getFirst();
            append(storage, peers.sharedEntries("gw-1"), first, 1, 2);
            applied(storage, peers.sharedEntries("gw-1"), first, all, 2);
            final ObjectStorageLoggedAsynchronousWrites reader = new ObjectStorageLoggedAsynchronousWrites(storage,
                    all.get(1), peers.sharedEntries("gw-2"), Clock.systemUTC());
            final List<LoggedAsynchronousWrites.Logged> before = reader.after("rewind-bank", "bank", 0, 10);

            final CompletableFuture<Void> one = CompletableFuture.runAsync(() -> run(storage,
                    peers.sharedEntries("gw-1"), all.get(0)));
            final CompletableFuture<Void> two = CompletableFuture.runAsync(() -> run(storage,
                    peers.sharedEntries("gw-2"), all.get(1)));
            CompletableFuture.allOf(one, two).orTimeout(30, TimeUnit.SECONDS).join();

            assertThat(storage.list("logs/")).containsExactly(TransactionLogObject.key(IDENTITY, 1));
            assertThat(InstanceGroupPeers.await(() -> all.stream().allMatch(peer -> peer
                    .compactedAfter("rewind-bank", "bank", 0).size() == 1), WAIT)).isTrue();
            final BufferedWriteLogPositions.Compacted range = first.lastCompacted("rewind-bank", "bank").orElseThrow();
            assertThat(all).allSatisfy(peer -> assertThat(peer.lastCompacted("rewind-bank", "bank")).contains(range));
            assertThat(TransactionLogObject.read(range.objectKey(), storage.read(range.objectKey()).orElseThrow()))
                    .hasValueSatisfying(object -> assertThat(object.checksum()).isEqualTo(range.checksum()));
            assertThat(reader.after("rewind-bank", "bank", 0, 10)).isEqualTo(before).hasSize(2);

            append(storage, peers.sharedEntries("gw-1"), first, 3, 3);
            applied(storage, peers.sharedEntries("gw-1"), first, all, 3);
            run(storage, formerLeader(peers.sharedEntries("gw-3")), all.get(2));
            assertThat(InstanceGroupPeers.await(() -> false, Duration.ofMillis(500))).isFalse();
            assertThat(all).allSatisfy(peer -> assertThat(peer.lastCompacted("rewind-bank", "bank")).contains(range));

            run(storage, peers.sharedEntries("gw-1"), first);
            assertThat(InstanceGroupPeers.await(() -> all.stream().allMatch(peer -> peer.lastCompacted("rewind-bank",
                    "bank").map(BufferedWriteLogPositions.Compacted::last).orElse(0L) == 3), WAIT)).isTrue();
            assertThat(reader.after("rewind-bank", "bank", 0, 10)).extracting(LoggedAsynchronousWrites.Logged::position)
                    .containsExactly(1L, 2L, 3L);
        }
    }

    private static void run(final FileSystemObjectStorage storage, final InstanceGroupEntries entries,
            final BufferedWriteLogPositions positions) {
        try {
            compaction(storage, entries, positions).run();
        } catch (final net.skycomposer.sgc.gateway.LeaderJobFailure failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static TransactionLogCompaction compaction(final FileSystemObjectStorage storage,
            final InstanceGroupEntries entries, final BufferedWriteLogPositions positions) {
        return new TransactionLogCompaction(() -> storage, () -> entries, positions,
                new TransactionLogCompaction.Settings(Long.MAX_VALUE, Duration.ZERO),
                Clock.offset(Clock.systemUTC(), Duration.ofSeconds(1)), new SimpleMeterRegistry());
    }

    /** @return the instance's entries as a leader of the term before saw them */
    private static InstanceGroupEntries formerLeader(final InstanceGroupEntries entries) {
        return new InstanceGroupEntries() {
            @Override
            public String instanceId() {
                return entries.instanceId();
            }

            @Override
            public long term() {
                return entries.term() - 1;
            }

            @Override
            public CompletableFuture<Long> propose(final String kind, final String idempotencyKey,
                    final byte[] metadata) {
                return entries.propose(kind, idempotencyKey, metadata);
            }
        };
    }

    private static void applied(final FileSystemObjectStorage storage, final InstanceGroupEntries entries,
            final BufferedWriteLogPositions positions, final List<BufferedWriteLogPositions> all,
            final long position) {
        new ObjectStorageLoggedAsynchronousWrites(storage, positions, entries, Clock.systemUTC())
                .applied("rewind-bank", "bank", position, List.of());
        assertThat(InstanceGroupPeers.await(() -> all.stream().allMatch(peer -> peer.appliedPosition("rewind-bank",
                "bank") == position), WAIT)).isTrue();
    }

    private static void append(final FileSystemObjectStorage storage, final InstanceGroupEntries entries,
            final BufferedWriteLogPositions positions, final int from, final int to) {
        try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(storage, entries, positions,
                new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(2), 1 << 20, Duration.ofSeconds(10)),
                task -> Thread.ofVirtual().start(task), new SimpleAsyncTaskScheduler())) {
            for (int id = from; id <= to; ++id) {
                log.append(new AsynchronousTransaction("rewind-bank", "bank", List.of(new AsynchronousTransaction.Write(
                        "INSERT INTO transfers (id) VALUES ($1)", Arrays.asList(String.valueOf(id)))),
                        Optional.empty(), "\"bank\"", "teller", Optional.empty(), Optional.empty(), false,
                        Optional.of(IDENTITY))).orTimeout(20, TimeUnit.SECONDS).join();
            }
        }
    }

    private static List<BufferedWriteLogPositions> start(final InstanceGroupPeers peers, final List<String> ids) {
        final AtomicReference<BufferedWriteLogPositions> current = new AtomicReference<>();
        final List<BufferedWriteLogPositions> all = new ArrayList<>();
        peers.with(() -> {
            current.set(new BufferedWriteLogPositions());
            all.add(current.get());
            return InstanceGroupSharedEntries.applier(current.get());
        }).alsoWith(() -> List.of(InstanceGroupSharedEntries.applier(new BufferedWriteAppliedPositions(current.get())),
                InstanceGroupSharedEntries.applier(compaction(null, null, current.get()))));
        ids.forEach(peers::start);
        assertThat(peers.awaitLeader(WAIT)).isPresent();
        return all;
    }
}
