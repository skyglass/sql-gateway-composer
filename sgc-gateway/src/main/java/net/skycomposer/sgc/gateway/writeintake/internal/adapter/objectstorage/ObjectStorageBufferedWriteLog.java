package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.scheduling.TaskScheduler;

import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.InstanceGroupEntries;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;
import net.skycomposer.sgc.storage.ObjectStorage;
import net.skycomposer.sgc.storage.ObjectStorage.CreateOutcome;
import net.skycomposer.sgc.storage.ObjectStorageUnavailableException;

/**
 * The buffered write log in object storage and the instance group (ADR-149, GH-54's format): it gathers asynchronous
 * transactions for at most {@code sgc.gateway.buffer.flush-interval} or {@code sgc.gateway.buffer.flush-size} bytes,
 * and sooner when the batch's metadata would outgrow the group's entry, uploads the batch as one immutable object
 * {@code intake/<instance-id>/<term>/<sequence>} with a conditional create, proposes its metadata to the instance group,
 * and answers each transaction once this instance applied the batch, which gives it its position or recognizes its
 * key as a resend. No instance races another for a position, and intake opens no database connection.
 */
@SecondaryAdapter
public final class ObjectStorageBufferedWriteLog implements BufferedWriteLog, AutoCloseable {
    /** The most metadata one batch proposes, below the instance group's 64 KiB per entry. */
    static final int MAX_METADATA_BYTES = 60 * 1024;
    private static final String INTAKE = "intake/";

    private final ObjectStorage storage;
    private final InstanceGroupEntries group;
    private final BufferedWriteLogPositions positions;
    private final Settings settings;
    private final Executor uploads;
    private final TaskScheduler timer;
    private final AtomicLong sequence;
    private List<Pending> pending = new ArrayList<>();
    private long pendingBytes;
    private int pendingMetadataBytes;
    private boolean flushScheduled;

    /**
     * The settings of the gathering.
     *
     * @param flushInterval  how long a transaction waits for others at most before its batch is written
     * @param flushSize      how many bytes of transactions write a batch at once
     * @param requestTimeout how long a batch waits for its commit and its apply on this instance
     */
    public record Settings(Duration flushInterval, long flushSize, Duration requestTimeout) {
        /** Validates the settings. */
        public Settings {
            Objects.requireNonNull(flushInterval, "flushInterval must not be null");
            Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
            if (flushInterval.isNegative() || flushSize <= 0) {
                throw new IllegalArgumentException(ErrorMessage.error("E-SGC-104")
                        .message("The buffer's flush interval {{interval}} or flush size {{size}} is out of range.",
                                flushInterval, flushSize)
                        .mitigation("Set sgc.gateway.buffer.flush-interval to zero or more and "
                                + "sgc.gateway.buffer.flush-size to more than zero bytes.")
                        .toString());
            }
        }
    }

    /**
     * @param uploads where the batches are uploaded and proposed
     * @param timer   what writes a batch once its flush interval passed
     */
    record Threads(Executor uploads, TaskScheduler timer) {
    }

    private record Pending(IntakeBatch.Logged logged, CompletableFuture<BufferAcceptance> answer) {
    }

    /**
     * @param storage   the object storage of the batches
     * @param group     the instance group, which commits each batch's metadata
     * @param positions the log's state in the group, which this instance applies
     * @param settings  the gathering's settings
     * @param uploads   where the batches are uploaded and proposed, the shared executor (ADR-55)
     * @param timer     what writes a batch once its flush interval passed, the shared scheduler (ADR-55)
     */
    public ObjectStorageBufferedWriteLog(final ObjectStorage storage, final InstanceGroupEntries group,
            final BufferedWriteLogPositions positions, final Settings settings, final Executor uploads,
            final TaskScheduler timer) {
        this(storage, group, positions, settings, new Threads(uploads, timer),
                TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis()));
    }

    /**
     * A log whose object keys start after {@code sequence}. The public constructor starts at the time in microseconds,
     * so a log that starts again in the same term, such as an instance restarted while its group kept its leader, writes
     * after its earlier objects at once instead of trying each of their keys.
     *
     * @param storage   where the batches are stored
     * @param group     the instance group that orders them
     * @param positions the log's state in the group
     * @param settings  the gathering's settings
     * @param threads   the shared executor and scheduler (ADR-55)
     * @param sequence  the sequence number before the first object's
     */
    ObjectStorageBufferedWriteLog(final ObjectStorage storage, final InstanceGroupEntries group,
            final BufferedWriteLogPositions positions, final Settings settings, final Threads threads,
            final long sequence) {
        this.sequence = new AtomicLong(sequence);
        this.storage = Objects.requireNonNull(storage, "storage must not be null");
        this.group = Objects.requireNonNull(group, "group must not be null");
        this.positions = Objects.requireNonNull(positions, "positions must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.uploads = Objects.requireNonNull(threads.uploads(), "uploads must not be null");
        this.timer = Objects.requireNonNull(threads.timer(), "timer must not be null");
    }

    @Override
    public CompletableFuture<Void> appliedUpTo(final String reference, final String schema, final long position) {
        return this.positions.appliedUpTo(reference, schema, position);
    }

    @Override
    public List<KnownTransaction> known(final String reference, final String asked) {
        return this.positions.known(reference, asked);
    }

    @Override
    public long appliedPosition(final String reference, final String schema) {
        return this.positions.appliedPosition(reference, schema);
    }

    @Override
    public Optional<RecordedOutcome> outcome(final String reference, final String schema, final long position) {
        return this.positions.outcome(reference, schema, position);
    }

    @Override
    public CompletableFuture<RecordedOutcome> outcomeRecorded(final String reference, final String schema,
            final long position) {
        return this.positions.outcomeRecorded(reference, schema, position);
    }

    // [impl -> dsn~buffered-asynchronous-writes~1]
    @Override
    public CompletableFuture<BufferAcceptance> append(final AsynchronousTransaction transaction) {
        final Pending added = new Pending(new IntakeBatch.Logged(UUID.randomUUID().toString(), transaction),
                new CompletableFuture<>());
        final int metadataBytes = added.logged().metadataBytes();
        if (IntakeBatch.metadataBytes(INTAKE) + metadataBytes + 256 > MAX_METADATA_BYTES) {
            return CompletableFuture.failedFuture(tooLarge(transaction, metadataBytes));
        }
        final List<Pending> full;
        final List<Pending> earlier;
        synchronized (this) {
            earlier = this.pendingMetadataBytes + metadataBytes > MAX_METADATA_BYTES ? take() : List.of();
            this.pending.add(added);
            this.pendingBytes += transaction.sizeInBytes();
            this.pendingMetadataBytes += metadataBytes;
            if (this.pendingBytes >= this.settings.flushSize()) {
                full = take();
            } else {
                full = List.of();
                if (!this.flushScheduled) {
                    this.flushScheduled = true;
                    this.timer.schedule(this::flushScheduled, Instant.now().plus(this.settings.flushInterval()));
                }
            }
        }
        write(earlier);
        write(full);
        return added.answer();
    }

    private void flushScheduled() {
        final List<Pending> batch;
        synchronized (this) {
            this.flushScheduled = false;
            batch = take();
        }
        write(batch);
    }

    private List<Pending> take() {
        final List<Pending> batch = this.pending;
        this.pending = new ArrayList<>();
        this.pendingBytes = 0;
        this.pendingMetadataBytes = 0;
        return batch;
    }

    private void write(final List<Pending> batch) {
        if (!batch.isEmpty()) {
            CompletableFuture.runAsync(() -> upload(batch), this.uploads).exceptionally(failure -> {
                fail(batch, failure);
                return null;
            });
        }
    }

    private void upload(final List<Pending> pendings) {
        final List<IntakeBatch.Logged> transactions = pendings.stream().map(Pending::logged).toList();
        final long term = this.group.term();
        IntakeBatch batch;
        byte[] content;
        do {
            batch = new IntakeBatch(objectKey(term), transactions);
            content = batch.content();
        } while (!created(batch.objectKey(), content));
        final String objectKey = batch.objectKey();
        final CompletableFuture<List<BufferAcceptance>> acceptances = this.positions.awaiting(objectKey);
        // the instance group raises the time to just after its last acceptance time, so it never goes backwards
        final Instant now = Instant.now();
        final IntakeBatch proposed = new IntakeBatch(objectKey, transactions,
                now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000);
        final IntakeBatch uploaded = batch;
        this.group.propose(BufferedWriteLogPositions.KIND, objectKey, proposed.metadata(IntakeBatch.sha256(content)))
                .thenCompose(index -> acceptances)
                .orTimeout(this.settings.requestTimeout().toMillis() * 2, TimeUnit.MILLISECONDS)
                .whenComplete((accepted, failure) -> {
                    if (failure != null) {
                        this.positions.forget(objectKey);
                        fail(pendings, failure);
                    } else {
                        this.positions.uploaded().put(uploaded);
                        for (int ordinal = 0; ordinal < pendings.size(); ++ordinal) {
                            pendings.get(ordinal).answer().complete(accepted.get(ordinal));
                        }
                    }
                });
    }

    private String objectKey(final long term) {
        return String.format(Locale.ROOT, "%s%s/%020d/%020d", INTAKE, this.group.instanceId(), term,
                this.sequence.incrementAndGet());
    }

    /**
     * A create whose answer is lost may have stored the object: the key is read to learn whether these bytes are
     * there (ADR-155).
     */
    private boolean created(final String key, final byte[] content) {
        try {
            return this.storage.create(key, content) == CreateOutcome.CREATED;
        } catch (final ObjectStorageUnavailableException unavailable) {
            final Optional<byte[]> stored = this.storage.read(key);
            if (stored.isPresent() && Arrays.equals(stored.get(), content)) {
                return true;
            }
            throw unavailable;
        }
    }

    private static void fail(final List<Pending> batch, final Throwable failure) {
        final Throwable cause = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                ? failure.getCause()
                : failure;
        final IllegalStateException notLogged = new IllegalStateException(ErrorMessage.error("E-SGC-105")
                .message("The batch of {{count}} asynchronous transactions was not logged: {{cause}}.", batch.size(),
                        String.valueOf(cause.getMessage()))
                .mitigation("Resend the transaction with its idempotency key; if it keeps failing, ask the operator to "
                        + "check the object storage and the instance group.")
                .toString(), cause);
        batch.forEach(pending -> pending.answer().completeExceptionally(notLogged));
    }

    private static IllegalArgumentException tooLarge(final AsynchronousTransaction transaction, final int bytes) {
        return new IllegalArgumentException(ErrorMessage.error("E-SGC-106")
                .message("The asynchronous transaction on schema {{schema}} needs {{bytes}} bytes of metadata, more "
                        + "than a batch of the write log holds.", transaction.schema(), bytes)
                .mitigation("Use a shorter idempotency key.").toString());
    }

    /** Writes the batch that is still gathering, as the gateway stops. */
    @Override
    public void close() {
        flushScheduled();
    }
}
