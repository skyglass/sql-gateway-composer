package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;
import net.skycomposer.sgc.gateway.LeaderJobFailure;
import net.skycomposer.sgc.gateway.LeaderJobFailureScope;
import net.skycomposer.sgc.storage.ObjectStorage;
import net.skycomposer.sgc.storage.ObjectStorageUnavailableException;

/**
 * Keeps the transaction log of every exclusive replicable virtual schema (ADR-156): on the leader, it rewrites the
 * transactions every database applied into per-log objects under {@code logs/<log-id>/<first-position>}, each closed
 * at {@code sgc.gateway.log.compaction.max-object-size} or once its oldest transaction is
 * {@code sgc.gateway.log.compaction.max-age} old, and switches the log's index to each object by an entry of the
 * instance group with the leader's term. Only then is an intake batch released to the write log's retention, so a
 * database restored from an old backup still replays the log from its restored position.
 */
@SecondaryAdapter
final class TransactionLogCompaction implements InstanceGroupEntryApplier {
    private static final System.Logger LOG = System.getLogger(TransactionLogCompaction.class.getName());
    private static final Duration SWITCH_TIMEOUT = Duration.ofSeconds(10);

    private final Supplier<ObjectStorage> storage;
    private final Supplier<InstanceGroupEntries> group;
    private final BufferedWriteLogPositions positions;
    private final Settings settings;
    private final Clock clock;
    private final Counter written;

    /**
     * When a per-log object closes.
     *
     * @param maxObjectSize the most bytes of transactions one object holds
     * @param maxAge        how old its oldest transaction may be before an object closes below its size
     */
    record Settings(long maxObjectSize, Duration maxAge) {
        Settings {
            Objects.requireNonNull(maxAge, "maxAge must not be null");
        }
    }

    /**
     * @param storage   the object storage, {@code null} without one
     * @param group     the instance group, {@code null} without one
     * @param positions the write log's state
     * @param settings  when a per-log object closes
     * @param clock     the leader's time
     * @param registry  where the written objects are counted
     */
    TransactionLogCompaction(final Supplier<ObjectStorage> storage, final Supplier<InstanceGroupEntries> group,
            final BufferedWriteLogPositions positions, final Settings settings, final Clock clock,
            final MeterRegistry registry) {
        this.storage = Objects.requireNonNull(storage, "storage must not be null");
        this.group = Objects.requireNonNull(group, "group must not be null");
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.written = Counter.builder("sgc.log.compaction.objects")
                .description("The per-log objects the leader wrote for the transaction logs of exclusive schemas")
                .register(registry);
    }

    /**
     * Compacts what every database of each exclusive schema applied, on the leader.
     *
     * @throws LeaderJobFailure with the scope {@code DEPENDENCY} when object storage or the instance group cannot be
     *                          reached
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    synchronized void run() throws LeaderJobFailure {
        final ObjectStorage objects = this.storage.get();
        final InstanceGroupEntries entries = this.group.get();
        if (objects == null || entries == null) {
            return;
        }
        try {
            for (final Map.Entry<BufferedWriteLogPositions.LogId, String> log : this.positions.exclusiveLogs()
                    .entrySet()) {
                compact(objects, entries, log.getKey(), log.getValue());
            }
        } catch (final ObjectStorageUnavailableException unavailable) {
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The compaction of the transaction log cannot reach object storage: " + unavailable.getMessage(),
                    unavailable);
        }
    }

    private void compact(final ObjectStorage objects, final InstanceGroupEntries entries,
            final BufferedWriteLogPositions.LogId log, final String identity) throws LeaderJobFailure {
        final List<BufferedWriteLogPositions.Committed> applied = this.positions.compactable(log.reference(),
                log.schema());
        final Map<String, Optional<IntakeBatch>> batches = new HashMap<>();
        final List<TransactionLogObject.Entry> range = new ArrayList<>();
        long bytes = 0;
        for (final BufferedWriteLogPositions.Committed committed : applied) {
            final Optional<IntakeBatch> batch = batches.computeIfAbsent(committed.objectKey(),
                    key -> batch(objects, key));
            if (batch.isEmpty()) {
                break;
            }
            final IntakeBatch.Logged logged = batch.get().transactions().get(committed.ordinal());
            range.add(new TransactionLogObject.Entry(committed.position(), committed.acceptedAt(), logged, ""));
            bytes += new IntakeBatch("", List.of(logged)).content().length;
            if (bytes >= this.settings.maxObjectSize()) {
                write(objects, entries, log, identity, range);
                range.clear();
                bytes = 0;
            }
        }
        if (!range.isEmpty() && old(range.getFirst())) {
            write(objects, entries, log, identity, range);
        }
    }

    /** @return whether the range's oldest transaction is older than the object's age */
    private boolean old(final TransactionLogObject.Entry oldest) {
        final long micros = this.clock.instant().minus(this.settings.maxAge()).toEpochMilli() * 1000;
        return oldest.acceptedAt() <= micros;
    }

    /** Reads an intake batch as its commit entry recorded it; a missing or changed one stops the log's compaction. */
    private Optional<IntakeBatch> batch(final ObjectStorage objects, final String objectKey) {
        final Optional<IntakeBatch> uploaded = this.positions.uploaded().get(objectKey);
        if (uploaded.isPresent()) {
            return uploaded;
        }
        final Optional<byte[]> content = objects.read(objectKey);
        final Optional<String> expected = this.positions.digest(objectKey);
        if (content.isEmpty() || expected.isPresent() && !expected.get().equals(IntakeBatch.sha256(content.get()))) {
            return Optional.empty();
        }
        try {
            return Optional.of(IntakeBatch.readContent(objectKey, content.get()));
        } catch (final IllegalStateException _) {
            return Optional.empty();
        }
    }

    /**
     * Writes a range's per-log object with a conditional create and switches the index to it; a second compactor that
     * created the same object first leaves it as it is, and the index switches to it once.
     */
    private void write(final ObjectStorage objects, final InstanceGroupEntries entries,
            final BufferedWriteLogPositions.LogId log, final String identity,
            final List<TransactionLogObject.Entry> range) throws LeaderJobFailure {
        final String previous = this.positions.lastCompacted(log.reference(), log.schema())
                .map(BufferedWriteLogPositions.Compacted::checksum).orElse("");
        final String key = TransactionLogObject.key(identity, range.getFirst().position());
        final TransactionLogObject object = TransactionLogObject.chain(key, previous, range);
        final byte[] content = object.content();
        if (objects.create(key, content) == ObjectStorage.CreateOutcome.LOST_RACE) {
            final Optional<TransactionLogObject> existing = objects.read(key)
                    .flatMap(bytes -> TransactionLogObject.read(key, bytes));
            if (existing.isEmpty() || !existing.get().checksum().equals(object.checksum())) {
                LOG.log(System.Logger.Level.WARNING, () -> "The per-log object " + key + " holds other transactions "
                        + "than the log; the compaction of schema " + log.schema() + " waits.");
                return;
            }
        } else {
            this.written.increment();
        }
        final BufferedWriteLogPositions.Compacted compacted = new BufferedWriteLogPositions.Compacted(
                object.first(), object.last(), key, object.checksum(), entries.term());
        try {
            entries.propose(BufferedWriteLogPositions.COMPACTED_KIND, "compacted/" + key + "/" + compacted.term(),
                    entry(log.reference(), log.schema(), compacted))
                    .get(SWITCH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The compaction of the transaction log was interrupted", interrupted);
        } catch (final ExecutionException | TimeoutException failed) {
            throw new LeaderJobFailure(LeaderJobFailureScope.DEPENDENCY,
                    "The instance group did not switch the transaction log of schema " + log.schema()
                            + " to its per-log object: " + failed.getMessage(), failed);
        }
    }

    static byte[] entry(final String reference, final String schema,
            final BufferedWriteLogPositions.Compacted compacted) {
        return IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, reference);
            IntakeBatch.writeText(out, schema);
            out.writeLong(compacted.first());
            out.writeLong(compacted.last());
            IntakeBatch.writeText(out, compacted.objectKey());
            IntakeBatch.writeText(out, compacted.checksum());
            out.writeLong(compacted.term());
        });
    }

    @Override
    public String kind() {
        return BufferedWriteLogPositions.COMPACTED_KIND;
    }

    // [impl -> dsn~transaction-log-in-object-storage~1]
    @Override
    public void apply(final long index, final byte[] metadata) {
        switchTo(this.positions, metadata);
    }

    /** Switches the write log's index to the per-log object the entry names. */
    static void switchTo(final BufferedWriteLogPositions positions, final byte[] metadata) {
        IntakeBatch.read(metadata, in -> {
            final String reference = IntakeBatch.readText(in);
            final String schema = IntakeBatch.readText(in);
            return positions.compacted(reference, schema, new BufferedWriteLogPositions.Compacted(in.readLong(),
                    in.readLong(), IntakeBatch.readText(in), IntakeBatch.readText(in), in.readLong()));
        });
    }

    @Override
    public byte[] snapshot() {
        return new byte[0];
    }

    @Override
    public void restore(final byte[] snapshot) {
        // the write log's positions keep the compacted ranges in their own snapshot
    }
}
