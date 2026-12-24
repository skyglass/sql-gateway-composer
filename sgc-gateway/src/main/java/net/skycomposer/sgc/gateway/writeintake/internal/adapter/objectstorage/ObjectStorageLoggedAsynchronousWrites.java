package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.storage.ObjectStorage;

/**
 * Reads the buffered schemas' write logs: the positions from the instance group's state, the transactions from their
 * batches in object storage, keeping the last few batches, since a batch holds the transactions of many positions.
 */
@SecondaryAdapter
final class ObjectStorageLoggedAsynchronousWrites implements LoggedAsynchronousWrites {
    private static final System.Logger LOG = System.getLogger(ObjectStorageLoggedAsynchronousWrites.class.getName());
    private static final int CACHED_BATCHES = 8;

    private final ObjectStorage storage;
    private final BufferedWriteLogPositions positions;
    private final InstanceGroupEntries group;
    private final Clock clock;
    private final Map<String, IntakeBatch> batches = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, IntakeBatch> eldest) {
            return size() > CACHED_BATCHES;
        }
    };

    ObjectStorageLoggedAsynchronousWrites(final ObjectStorage storage, final BufferedWriteLogPositions positions,
            final InstanceGroupEntries group, final Clock clock) {
        this.storage = Objects.requireNonNull(storage, "storage must not be null");
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
        this.group = Objects.requireNonNull(group, "group must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public long appliedPosition(final String reference, final String schema) {
        return this.positions.appliedPosition(reference, schema);
    }

    @Override
    public List<LogApplier.TransactionOutcome> outcomes(final String reference, final String schema) {
        return this.positions.outcomes(reference, schema);
    }

    @Override
    public void forgetExclusions(final String reference, final String schema, final List<Long> forgotten) {
        if (forgotten.isEmpty()) {
            return;
        }
        this.group.propose(BufferedWriteLogPositions.FORGOTTEN_KIND, "forgotten/" + reference + "/" + schema + "/"
                + java.util.UUID.randomUUID(), BufferedWriteForgottenExclusions.entry(reference, schema, forgotten))
                .exceptionally(failure -> {
                    LOG.log(System.Logger.Level.DEBUG, "The exclusions of {0} are forgotten with the next purge: {1}",
                            schema, failure.getMessage());
                    return 0L;
                });
    }

    @Override
    public java.util.Map<Long, String> exclusions(final String reference, final String schema) {
        return this.positions.exclusions(reference, schema);
    }

    /**
     * @return the idempotency key of an applied position's entry: its position, and the last outcome it carries, so an
     *         entry with newer outcomes of a position that did not move, while a database is behind, still takes
     *         effect
     */
    static String appliedKey(final String reference, final String schema, final long position,
            final List<LogApplier.TransactionOutcome> outcomes) {
        final String key = String.join("/", "applied", reference, schema, String.valueOf(position));
        return outcomes.isEmpty() ? key : key + "/" + outcomes.stream()
                .mapToLong(LogApplier.TransactionOutcome::position).max().orElseThrow();
    }

    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Override
    public void applied(final String reference, final String schema, final long position,
            final List<LogApplier.TransactionOutcome> outcomes) {
        this.group.propose(BufferedWriteLogPositions.APPLIED_KIND, appliedKey(reference, schema, position, outcomes),
                BufferedWriteAppliedPositions.entry(reference, schema, position,
                this.clock.millis(), outcomes))
                .exceptionally(failure -> {
                    LOG.log(System.Logger.Level.DEBUG, "The applied position {0} of {1} is reported with the next "
                            + "batch: {2}", position, schema, failure.getMessage());
                    return 0L;
                });
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public java.util.concurrent.CompletableFuture<Void> end(final String reference, final String schema,
            final String logIdentity) {
        return this.group.propose(BufferedWriteLogPositions.ENDED_KIND, "ended/" + logIdentity,
                BufferedWriteLogEnds.entry(reference, schema, logIdentity, this.clock.millis()))
                .thenApply(index -> null);
    }

    @Override
    public List<SchemaLog> logs() {
        return this.positions.logs();
    }

    // [impl -> dsn~buffered-asynchronous-writes~1]
    @Override
    public synchronized List<Logged> after(final String reference, final String schema, final long position,
            final int limit) {
        return read(reference, schema, position, limit, false);
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public synchronized List<Logged> afterFromStorage(final String reference, final String schema,
            final long position, final int limit) {
        return read(reference, schema, position, limit, true);
    }

    /**
     * Reads the committed transactions after a position, up to the first batch object that is missing or changed in
     * object storage, whose first position the instance group then halts the schema's log at; a halted log is checked
     * again at each read, and goes on once its object is back as it was committed.
     */
    private List<Logged> read(final String reference, final String schema, final long position, final int limit,
            final boolean fromStorage) {
        this.positions.halt(reference, schema).ifPresent(this::liftWhenRestored);
        final List<Logged> logged = new ArrayList<>();
        final Map<String, Optional<IntakeBatch>> read = new HashMap<>();
        for (final BufferedWriteLogPositions.Committed committed : this.positions.committedAfter(reference, schema,
                position, limit)) {
            final Optional<IntakeBatch> batch = read.computeIfAbsent(committed.objectKey(),
                    key -> fromStorage ? checked(reference, schema, key) : batch(reference, schema, key));
            if (batch.isEmpty()) {
                break;
            }
            final AsynchronousTransaction transaction = batch.get().transactions().get(committed.ordinal())
                    .transaction();
            logged.add(new Logged(committed.position(), committed.transactionId(), transaction.idempotencyKey(),
                    transaction.searchPath(), transaction.writes().stream()
                            .map(write -> new LogApplier.Write(write.sql(), filled(write, committed.acceptedAt())))
                            .toList(),
                    transaction.deadline(), transaction.answered()));
        }
        return logged;
    }

    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Override
    public Optional<java.time.Instant> oldestUnapplied(final String reference, final String schema) {
        return this.positions.committedAfter(reference, schema, appliedPosition(reference, schema), 1).stream()
                .findFirst().filter(committed -> committed.acceptedAt() > 0)
                .map(committed -> java.time.Instant.EPOCH.plus(committed.acceptedAt(),
                        java.time.temporal.ChronoUnit.MICROS));
    }

    @Override
    public List<String> halts() {
        return this.positions.halts().stream().map(halt -> ErrorMessage.error("E-SGC-177")
                .message("The transaction log of schema {{schema}} halted at position {{position}}: its batch "
                        + "{{object}} is {{damage|uq}} in object storage, so no database applies a transaction at or "
                        + "after it.", halt.schema(), halt.position(), halt.objectKey(), halt.damage())
                .mitigation("Restore the object from a backup of the object storage; the log goes on by itself once "
                        + "the object is back as it was committed.")
                .toString()).toList();
    }

    /**
     * @param write      a logged write
     * @param acceptedAt its transaction's acceptance time in epoch microseconds, which the instance group gave it
     * @return its parameters with each acceptance time slot filled, in UTC with microseconds (ADR-214)
     */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    static List<String> filled(final AsynchronousTransaction.Write write, final long acceptedAt) {
        if (!write.decided().containsValue(SlotKind.ACCEPTANCE_TIME)) {
            return write.parameters();
        }
        final List<String> parameters = new ArrayList<>(write.parameters());
        final String time = java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSSXXX")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.EPOCH.plus(acceptedAt,
                        java.time.temporal.ChronoUnit.MICROS));
        write.decided().forEach((index, kind) -> {
            if (kind == SlotKind.ACCEPTANCE_TIME) {
                parameters.set(index, time);
            }
        });
        return parameters;
    }

    /** Reads a batch for the reference: from this instance's memory when it uploaded it, else from object storage. */
    private Optional<IntakeBatch> batch(final String reference, final String schema, final String objectKey) {
        final Optional<IntakeBatch> uploaded = this.positions.uploaded().get(objectKey);
        if (uploaded.isPresent()) {
            return uploaded;
        }
        final IntakeBatch cached = this.batches.get(objectKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        final Optional<IntakeBatch> read = checked(reference, schema, objectKey);
        read.ifPresent(batch -> this.batches.put(objectKey, batch));
        return read;
    }

    /**
     * Reads a batch from object storage and checks it against the SHA-256 its commit entry recorded; a missing or
     * changed object halts the schema's log at its first position.
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private Optional<IntakeBatch> checked(final String reference, final String schema, final String objectKey) {
        final Inspection inspection = inspect(objectKey);
        inspection.damage().ifPresent(damage -> this.positions.firstPosition(reference, schema, objectKey)
                .ifPresent(position -> this.group.propose(BufferedWriteLogPositions.HALT_KIND,
                        "halt/" + objectKey + "/" + java.util.UUID.randomUUID(),
                        BufferedWriteLogHalts.entry(new BufferedWriteLogPositions.Halt(reference, schema, position,
                                objectKey, damage), false))
                        .exceptionally(failure -> {
                            LOG.log(System.Logger.Level.DEBUG,
                                    "The halt of {0} is proposed again at the next read: {1}", schema,
                                    failure.getMessage());
                            return 0L;
                        })));
        return inspection.batch();
    }

    /**
     * What a read of a batch object found: the batch, or what is wrong with the object, {@code missing} or
     * {@code changed}.
     */
    private record Inspection(Optional<IntakeBatch> batch, Optional<String> damage) {
    }

    /** Reads a batch object; an object storage that does not answer throws, since nothing is known of it then. */
    private Inspection inspect(final String objectKey) {
        final Optional<byte[]> content = this.storage.read(objectKey);
        if (content.isEmpty()) {
            return new Inspection(Optional.empty(), Optional.of("missing"));
        }
        final Optional<String> expected = this.positions.digest(objectKey);
        if (expected.isPresent() && !expected.get().equals(IntakeBatch.sha256(content.get()))) {
            return new Inspection(Optional.empty(), Optional.of("changed"));
        }
        try {
            return new Inspection(Optional.of(IntakeBatch.readContent(objectKey, content.get())), Optional.empty());
        } catch (final IllegalStateException _) {
            return new Inspection(Optional.empty(), Optional.of("changed"));
        }
    }

    private void liftWhenRestored(final BufferedWriteLogPositions.Halt halt) {
        if (inspect(halt.objectKey()).damage().isEmpty()) {
            this.group.propose(BufferedWriteLogPositions.HALT_KIND, "lift/" + halt.objectKey() + "/"
                    + java.util.UUID.randomUUID(), BufferedWriteLogHalts.entry(halt, true))
                    .exceptionally(failure -> 0L);
        }
    }
}
