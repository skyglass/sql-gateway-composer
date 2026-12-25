package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;

import net.skycomposer.sgc.errors.ErrorMessage;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.BufferedWriteCommits;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.InstanceGroupEntryApplier;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark;
import net.skycomposer.sgc.gateway.writeintake.domain.ProducerSessions;
import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;
import net.skycomposer.sgc.gateway.writeintake.domain.RememberedKey;

/**
 * The buffered write log as the instance group commits it (ADR-149, GH-54's format): every peer applies the committed
 * batches in commit order, gives each transaction the next position of its schema's log, and remembers each
 * idempotency key with the ID and the digest of its first transaction, so that a resend in any batch, on any instance,
 * gets the first answer and adds nothing, and another transaction under the key is refused
 * ({@code dom~remembered-key~1}). The instance that wrote a batch learns its acceptances once it applied the batch itself.
 */
@SecondaryAdapter
public final class BufferedWriteLogPositions implements InstanceGroupEntryApplier {
    /** The kind of a batch's entry in the instance group. */
    static final String KIND = "buffered-write-batch";
    /** How many idempotency keys the log remembers to apply a resend once. */
    static final int REMEMBERED_KEYS = 100_000;
    /** The kind of the entry that records a schema's applied position. */
    static final String APPLIED_KIND = "buffered-write-applied";
    /** The kind of the entry that ends the log of a dropped declaration of an exclusive replicable virtual schema. */
    static final String ENDED_KIND = "buffered-write-log-ended";
    /** The kind of the entry that halts a schema's log at a missing or changed batch object, or lifts the halt. */
    static final String HALT_KIND = "buffered-write-log-halt";
    /** The check of the refusal of a transaction whose declaration's log ended. */
    static final String ENDED_CHECK = "log-ended";
    /** The kind of the entry that records a batch object the retention removed. */
    static final String REMOVED_KIND = "buffered-write-removed";
    /** The kind of an entry that forgets the exclusions of dead letters deleted after their retention. */
    static final String FORGOTTEN_KIND = "buffered-write-exclusions-forgotten";
    /** The kind of an entry that switches a range of an exclusive log to its per-log object under {@code logs/}. */
    static final String COMPACTED_KIND = "buffered-write-log-compacted";
    private static final int SNAPSHOT_FORMAT = 12;
    /** How many transactions of a producer session may wait for the apply, unless configured. */
    static final int DEFAULT_PRODUCER_MAX_IN_FLIGHT = 1000;

    private final Map<LogId, NavigableMap<Long, Committed>> logs = new HashMap<>();
    private final LinkedHashMap<KeyId, RememberedKey> keys = new LinkedHashMap<>();
    private final LinkedHashMap<OutcomeId, LogApplier.TransactionOutcome> outcomes = new LinkedHashMap<>();
    /** The SQLSTATE of each transaction a reference kept as a dead letter, by log and position, beyond the outcomes. */
    private final Map<LogId, TreeMap<Long, String>> exclusions = new HashMap<>();
    /** The logs of exclusive replicable virtual schemas, which are kept in per-log objects instead of removed. */
    private final Map<LogId, String> exclusiveLogs = new LinkedHashMap<>();
    /** The compacted ranges of each exclusive log, by their first position. */
    private final Map<LogId, TreeMap<Long, Compacted>> compacted = new HashMap<>();
    private final LinkedHashMap<String, KnownTransaction> transactions = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<List<BufferAcceptance>>> awaited = new ConcurrentHashMap<>();
    private final Map<LogId, Long> lastPositions = new HashMap<>();
    private final Map<LogId, Long> appliedPositions = new HashMap<>();
    private final Map<String, Integer> unapplied = new HashMap<>();
    private final LinkedHashMap<String, Long> released = new LinkedHashMap<>();
    /** The log identities of the declarations whose log a DROP ended, which refuse every later transaction. */
    private final LinkedHashSet<String> ended = new LinkedHashSet<>();
    /** The SHA-256 of each batch object the group knows, by its key, which every read of the object checks. */
    private final LinkedHashMap<String, String> digests = new LinkedHashMap<>();
    /** The halt of each schema's log at a batch object that is missing or changed in object storage. */
    private final Map<LogId, Halt> halts = new HashMap<>();
    private final UploadedBatches uploaded = new UploadedBatches();
    private final Map<LogId, NavigableMap<Long, List<CompletableFuture<Void>>>> appliedWaits = new HashMap<>();
    private final Map<OutcomeId, List<CompletableFuture<RecordedOutcome>>> outcomeWaits = new HashMap<>();
    private long clock;
    /** The last acceptance time the group gave a transaction, in epoch microseconds; it never goes backwards. */
    private long lastAccepted;
    private final BufferedWriteCommits commits;
    private final ProducerSessions producers;

    /** A log nobody listens to. */
    public BufferedWriteLogPositions() {
        this((reference, schema) -> {
            // nobody listens
        });
    }

    /** @param commits told, in memory, of each schema whose log grew */
    public BufferedWriteLogPositions(final BufferedWriteCommits commits) {
        this(commits, DEFAULT_PRODUCER_MAX_IN_FLIGHT);
    }

    /**
     * @param commits     told, in memory, of each schema whose log grew
     * @param maxInFlight how many transactions of a producer session may wait for the apply
     *                    ({@code sgc.gateway.buffer.producer-max-in-flight})
     */
    public BufferedWriteLogPositions(final BufferedWriteCommits commits, final int maxInFlight) {
        this.commits = Objects.requireNonNull(commits, "commits must not be null");
        this.producers = new ProducerSessions(maxInFlight);
    }

    /**
     * A schema's log.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     */
    record LogId(String reference, String schema) {
    }

    private record KeyId(LogId log, String key) {
    }

    /** A transaction's outcome by its position in its log. */
    private record OutcomeId(LogId log, long position) {
    }

    /**
     * The halt of a schema's log at a batch object that is missing or changed in object storage: no database applies
     * an entry at or after its position until the object is back as it was committed.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the first position of the object's transactions in the schema's log
     * @param objectKey the object's key
     * @param damage    what is wrong with it: {@code missing} or {@code changed}
     */
    record Halt(String reference, String schema, long position, String objectKey, String damage) {
    }

    /**
     * A transaction committed in a schema's log.
     *
     * @param position      its position in its schema's log, from 1
     * @param transactionId its ID
     * @param objectKey     the key of its batch's object
     * @param ordinal       its place in the batch, from 0
     */
    /**
     * A range of an exclusive log rewritten into one per-log object.
     *
     * @param first     its first position
     * @param last      its last position
     * @param objectKey the per-log object's key under {@code logs/}
     * @param checksum  the chained checksum of its last entry
     * @param term      the leader's term that switched the index to it
     */
    record Compacted(long first, long last, String objectKey, String checksum, long term) {
    }

    record Committed(long position, String transactionId, String objectKey, int ordinal, long acceptedAt) {
        Committed(final long position, final String transactionId, final String objectKey, final int ordinal) {
            this(position, transactionId, objectKey, ordinal, 0);
        }
    }

    @Override
    public String kind() {
        return KIND;
    }

    /**
     * Waits for the acceptances of a batch this instance writes; call it before the batch is proposed.
     *
     * @param objectKey the key of the batch's object
     * @return completes with the acceptance of each of its transactions, in the batch's order, once this instance
     *         applied the batch
     */
    CompletableFuture<List<BufferAcceptance>> awaiting(final String objectKey) {
        return this.awaited.computeIfAbsent(objectKey, key -> new CompletableFuture<>());
    }

    /** @param objectKey the key of a batch whose acceptances nobody waits for any more */
    void forget(final String objectKey) {
        this.awaited.remove(objectKey);
    }

    // [impl -> dsn~buffered-asynchronous-writes~1]
    @Override
    public void apply(final long index, final byte[] metadata) {
        final IntakeBatch.Metadata batch = IntakeBatch.readMetadata(metadata);
        synchronized (this) {
            batch.contentDigest().ifPresent(digest -> this.digests.put(batch.objectKey(), digest));
        }
        final List<BufferAcceptance> acceptances = new ArrayList<>(batch.transactions().size());
        final Set<LogId> grown = new LinkedHashSet<>();
        synchronized (this) {
            for (int ordinal = 0; ordinal < batch.transactions().size(); ++ordinal) {
                final IntakeBatch.Entry entry = batch.transactions().get(ordinal);
                final BufferAcceptance acceptance = accept(batch.objectKey(), ordinal, entry, batch.proposedAt());
                acceptances.add(acceptance);
                if (!acceptance.resend()) {
                    grown.add(new LogId(entry.reference(), entry.schema()));
                }
            }
        }
        synchronized (this) {
            if (!this.unapplied.containsKey(batch.objectKey())) {
                // only resends: nothing of it is ever read
                this.released.putIfAbsent(batch.objectKey(), this.clock);
            }
        }
        // [impl -> dsn~wake-the-apply-by-an-in-memory-commit-signal~1]
        grown.forEach(log -> this.commits.committed(log.reference(), log.schema()));
        final CompletableFuture<List<BufferAcceptance>> waiting = this.awaited.remove(batch.objectKey());
        if (waiting != null) {
            waiting.complete(List.copyOf(acceptances));
        }
    }

    private BufferAcceptance accept(final String objectKey, final int ordinal, final IntakeBatch.Entry entry,
            final long proposedAt) {
        final LogId log = new LogId(entry.reference(), entry.schema());
        if (entry.logIdentity().filter(this.ended::contains).isPresent()) {
            return BufferAcceptance.refused(entry.transactionId(), this.lastPositions.getOrDefault(log, 0L),
                    endedLog(log.schema()));
        }
        final Optional<KeyId> key = entry.idempotencyKey().map(value -> new KeyId(log, value));
        if (key.isPresent()) {
            final RememberedKey first = this.keys.get(key.get());
            if (first != null) {
                final long last = this.lastPositions.getOrDefault(log, 0L);
                return first.refusal(key.get().key(), log.schema(), entry.digest())
                        .map(refusal -> BufferAcceptance.refused(first.transactionId(), last, refusal))
                        .orElseGet(() -> new BufferAcceptance(first.transactionId(), true, last));
            }
        }
        final Optional<ProducerMark> mark = entry.producer();
        final Optional<ProducerSessions.Id> session = mark.map(value -> new ProducerSessions.Id(
                entry.role().orElse(""), value.producer(), log.reference(), log.schema()));
        final Optional<IntakeRefusal> refused = session.flatMap(id -> this.producers.refusal(id, mark.orElseThrow()));
        if (refused.isPresent()) {
            return BufferAcceptance.refused(entry.transactionId(), this.lastPositions.getOrDefault(log, 0L),
                    refused.get());
        }
        final long position = this.lastPositions.merge(log, 1L, Long::sum);
        session.ifPresent(id -> this.producers.took(id, mark.orElseThrow(), position));
        final long acceptedAt = proposedAt <= 0 ? 0 : Math.max(proposedAt, this.lastAccepted + 1);
        this.lastAccepted = Math.max(this.lastAccepted, acceptedAt);
        this.logs.computeIfAbsent(log, id -> new TreeMap<>()).put(position,
                new Committed(position, entry.transactionId(), objectKey, ordinal, acceptedAt));
        entry.logIdentity().ifPresent(identity -> this.exclusiveLogs.putIfAbsent(log, identity));
        this.unapplied.merge(objectKey, 1, Integer::sum);
        key.ifPresent(id -> remember(id, new RememberedKey(entry.transactionId(), entry.digest())));
        remember(new KnownTransaction(log.reference(), log.schema(), position, entry.transactionId(),
                entry.idempotencyKey(), entry.role()));
        return new BufferAcceptance(entry.transactionId(), false, position);
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private static IntakeRefusal endedLog(final String schema) {
        return new IntakeRefusal(ENDED_CHECK, schema, "55000", ErrorMessage.error("E-SGC-175")
                .message("The transaction was not logged: the declaration of the exclusive replicable virtual schema "
                        + "{{schema}} it was sent for was dropped, and its log ended.", schema)
                .mitigation("Send the transaction again: it then goes into the log of the schema's current "
                        + "declaration, if it is declared again.")
                .toString());
    }

    /**
     * Ends the log of a dropped declaration of an exclusive replicable virtual schema (ADR-154): its transactions that
     * no database applied yet are never applied, its batch objects stay for the retention from now on, its idempotency
     * keys are forgotten, and every later transaction of its log identity is refused. A new declaration's log goes on
     * from the ended log's last position, so each database's applied position stays valid. Ending a log twice changes
     * nothing more.
     *
     * @param reference   the schema's reference
     * @param schema      the schema
     * @param logIdentity the log identity of the dropped declaration
     * @param time        the proposing instance's time, in epoch milliseconds, which dates the released objects
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    synchronized void ended(final String reference, final String schema, final String logIdentity, final long time) {
        if (!this.ended.add(logIdentity)) {
            return;
        }
        if (this.ended.size() > REMEMBERED_KEYS) {
            this.ended.remove(this.ended.iterator().next());
        }
        final LogId log = new LogId(reference, schema);
        this.clock = Math.max(this.clock, time);
        final long last = this.lastPositions.getOrDefault(log, 0L);
        final NavigableMap<Long, Committed> pending = this.logs.remove(log);
        if (pending != null) {
            for (final Committed transaction : pending.values()) {
                if (this.unapplied.merge(transaction.objectKey(), -1, Integer::sum) <= 0) {
                    this.unapplied.remove(transaction.objectKey());
                    this.released.putIfAbsent(transaction.objectKey(), this.clock);
                }
            }
        }
        this.keys.keySet().removeIf(key -> key.log().equals(log));
        this.halts.remove(log);
        this.exclusiveLogs.remove(log);
        this.compacted.remove(log);
        this.appliedPositions.merge(log, last, Math::max);
        this.producers.applied(reference, schema, last);
        wake(log);
    }

    /** @return the cache of the batches this instance uploaded */
    UploadedBatches uploaded() {
        return this.uploaded;
    }

    /**
     * @param objectKey a batch object's key
     * @return the SHA-256 its commit entry recorded; empty for an object committed before checksums were kept
     */
    synchronized Optional<String> digest(final String objectKey) {
        return Optional.ofNullable(this.digests.get(objectKey));
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param objectKey a batch object's key
     * @return the first position of the object's transactions that the schema's log still holds
     */
    synchronized Optional<Long> firstPosition(final String reference, final String schema, final String objectKey) {
        final NavigableMap<Long, Committed> log = this.logs.get(new LogId(reference, schema));
        return log == null ? Optional.empty() : log.values().stream()
                .filter(committed -> committed.objectKey().equals(objectKey)).map(Committed::position).findFirst();
    }

    /**
     * Forgets the reference's exclusions at the positions of its deleted dead letters, each only once every database
     * of the log applied past it, so no database that is behind ever loses a decision it still needs.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param positions the positions of the deleted dead letters
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    synchronized void forgotten(final String reference, final String schema, final List<Long> positions) {
        final LogId log = new LogId(reference, schema);
        final TreeMap<Long, String> excluded = this.exclusions.get(log);
        if (excluded == null) {
            return;
        }
        final long applied = this.appliedPositions.getOrDefault(log, 0L);
        positions.stream().filter(position -> position <= applied).forEach(excluded::remove);
        if (excluded.isEmpty()) {
            this.exclusions.remove(log);
        }
    }

    /**
     * Halts a schema's log at a missing or changed batch object, or lifts its halt at that object, as the instance
     * group committed it; a halt at a later position than the current one changes nothing.
     *
     * @param halt   the halt
     * @param lifted whether the object is back as it was committed
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    synchronized void halted(final Halt halt, final boolean lifted) {
        final LogId log = new LogId(halt.reference(), halt.schema());
        final Halt current = this.halts.get(log);
        if (lifted) {
            if (current != null && current.objectKey().equals(halt.objectKey())) {
                this.halts.remove(log);
            }
        } else if (current == null || halt.position() < current.position()) {
            this.halts.put(log, halt);
        }
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the halt of the schema's log; empty while it goes on
     */
    synchronized Optional<Halt> halt(final String reference, final String schema) {
        return Optional.ofNullable(this.halts.get(new LogId(reference, schema)));
    }

    /** @return every halted log, by schema */
    synchronized List<Halt> halts() {
        return this.halts.values().stream().sorted(java.util.Comparator.comparing(Halt::schema)).toList();
    }

    private void remember(final KnownTransaction transaction) {
        this.transactions.put(transaction.transactionId(), transaction);
        if (this.transactions.size() > REMEMBERED_KEYS) {
            this.transactions.remove(this.transactions.keySet().iterator().next());
        }
    }

    private void remember(final KeyId key, final RememberedKey remembered) {
        this.keys.put(key, remembered);
        if (this.keys.size() > REMEMBERED_KEYS) {
            this.keys.remove(this.keys.keySet().iterator().next());
        }
    }

    /**
     * Records the position up to which the applier committed a schema's log, forgets the applied transactions, and
     * releases each batch object whose transactions are all applied; an older position changes nothing. An exclusive
     * log keeps its applied transactions until they are compacted.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the applied position
     * @param time      the leader's time of the record, in epoch milliseconds, 0 when the entry carried none
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    synchronized void applied(final String reference, final String schema, final long position, final long time) {
        applied(reference, schema, position, time, List.of());
    }

    /**
     * Records a schema's applied position with the outcomes of its transactions, each once, whatever entry carries it
     * and in whatever order; it keeps the outcomes of the last {@value LoggedAsynchronousWrites#KEPT_OUTCOMES}
     * transactions.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the applied position
     * @param time      the leader's time of the record, in epoch milliseconds, 0 when the entry carried none
     * @param outcomes  the outcomes the entry carries
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    synchronized void applied(final String reference, final String schema, final long position, final long time,
            final List<LogApplier.TransactionOutcome> outcomes) {
        final LogId log = new LogId(reference, schema);
        outcomes.forEach(outcome -> remember(new OutcomeId(log, outcome.position()), outcome));
        outcomes.forEach(outcome -> outcome.sqlState().ifPresent(state -> this.exclusions
                .computeIfAbsent(log, key -> new TreeMap<>()).put(outcome.position(), state)));
        this.clock = Math.max(this.clock, time);
        this.appliedPositions.merge(log, position, Math::max);
        this.producers.applied(reference, schema, position);
        wake(log);
        final NavigableMap<Long, Committed> committed = this.logs.get(log);
        if (committed == null || this.exclusiveLogs.containsKey(log)) {
            // an exclusive log keeps its applied transactions until they are compacted
            return;
        }
        final NavigableMap<Long, Committed> done = committed.headMap(position, true);
        for (final Committed transaction : done.values()) {
            if (this.unapplied.merge(transaction.objectKey(), -1, Integer::sum) <= 0) {
                this.unapplied.remove(transaction.objectKey());
                this.released.putIfAbsent(transaction.objectKey(), this.clock);
            }
        }
        done.clear();
    }

    /**
     * Waits until the applier committed a schema's log up to a position, as the instance group tells every peer, so a
     * session on any instance reads its own asynchronous writes (ADR-180).
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position to wait for
     * @return completes once the schema's applied position reached the position; a caller that stops waiting cancels
     *         it, and the log forgets it
     */
    // [impl -> dsn~synchronous-transaction-applied-alone~1]
    synchronized CompletableFuture<Void> appliedUpTo(final String reference, final String schema,
            final long position) {
        final LogId log = new LogId(reference, schema);
        if (this.appliedPositions.getOrDefault(log, 0L) >= position) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> applied = new CompletableFuture<>();
        this.appliedWaits.computeIfAbsent(log, id -> new TreeMap<>()).computeIfAbsent(position, at -> new ArrayList<>())
                .add(applied);
        applied.whenComplete((done, failure) -> {
            if (applied.isCancelled()) {
                forgetWait(log, position, applied);
            }
        });
        return applied;
    }

    private synchronized void forgetWait(final LogId log, final long position, final CompletableFuture<Void> wait) {
        final NavigableMap<Long, List<CompletableFuture<Void>>> waits = this.appliedWaits.get(log);
        if (waits == null) {
            return;
        }
        final List<CompletableFuture<Void>> atPosition = waits.get(position);
        if (atPosition != null && atPosition.remove(wait) && atPosition.isEmpty()) {
            waits.remove(position);
        }
        if (waits.isEmpty()) {
            this.appliedWaits.remove(log);
        }
    }

    private void wake(final LogId log) {
        final NavigableMap<Long, List<CompletableFuture<Void>>> waits = this.appliedWaits.get(log);
        if (waits == null) {
            return;
        }
        final NavigableMap<Long, List<CompletableFuture<Void>>> reached = waits.headMap(
                this.appliedPositions.getOrDefault(log, 0L), true);
        final List<CompletableFuture<Void>> woken = reached.values().stream().flatMap(List::stream).toList();
        reached.clear();
        if (waits.isEmpty()) {
            this.appliedWaits.remove(log);
        }
        woken.forEach(wait -> wait.complete(null));
    }

    /**
     * @param time epoch milliseconds
     * @return the batch objects whose transactions were all applied at or before the time, oldest first
     */
    /** @return the log identity of each exclusive replicable virtual schema's log, by its log */
    synchronized Map<LogId, String> exclusiveLogs() {
        return Map.copyOf(this.exclusiveLogs);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the committed transactions of an exclusive log that every database applied and no per-log object holds
     *         yet, in log order
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    synchronized List<Committed> compactable(final String reference, final String schema) {
        final LogId log = new LogId(reference, schema);
        final NavigableMap<Long, Committed> committed = this.logs.get(log);
        if (committed == null || !this.exclusiveLogs.containsKey(log)) {
            return List.of();
        }
        return List.copyOf(committed.headMap(this.appliedPositions.getOrDefault(log, 0L), true).values());
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the last compacted range of the log, if any
     */
    synchronized Optional<Compacted> lastCompacted(final String reference, final String schema) {
        final TreeMap<Long, Compacted> ranges = this.compacted.get(new LogId(reference, schema));
        return ranges == null || ranges.isEmpty() ? Optional.empty() : Optional.of(ranges.lastEntry().getValue());
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position after which to read
     * @return the compacted ranges that hold a position after it, in log order
     */
    synchronized List<Compacted> compactedAfter(final String reference, final String schema, final long position) {
        final TreeMap<Long, Compacted> ranges = this.compacted.get(new LogId(reference, schema));
        return ranges == null ? List.of() : ranges.values().stream().filter(range -> range.last() > position).toList();
    }

    /**
     * Switches a range of an exclusive log to its per-log object, as the instance group committed it: its committed
     * transactions leave the index, and each intake batch is released once none of its transactions is left. A range
     * that does not follow the last one, or comes from an earlier term than the last switch, changes nothing.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param range     the compacted range
     * @return whether the index switched to it
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    synchronized boolean compacted(final String reference, final String schema, final Compacted range) {
        final LogId log = new LogId(reference, schema);
        final TreeMap<Long, Compacted> ranges = this.compacted.computeIfAbsent(log, key -> new TreeMap<>());
        final NavigableMap<Long, Committed> committed = this.logs.getOrDefault(log, new TreeMap<>());
        final boolean follows = ranges.isEmpty() ? committed.headMap(range.first(), false).isEmpty()
                : ranges.lastEntry().getValue().last() + 1 == range.first()
                        && ranges.lastEntry().getValue().term() <= range.term();
        if (!follows || range.last() < range.first()) {
            return false;
        }
        final NavigableMap<Long, Committed> rewritten = committed.subMap(range.first(), true, range.last(), true);
        for (final Committed transaction : rewritten.values()) {
            if (this.unapplied.merge(transaction.objectKey(), -1, Integer::sum) <= 0) {
                this.unapplied.remove(transaction.objectKey());
                this.released.putIfAbsent(transaction.objectKey(), this.clock);
            }
        }
        rewritten.clear();
        ranges.put(range.first(), range);
        identityOf(range.objectKey()).ifPresent(identity -> this.exclusiveLogs.putIfAbsent(log, identity));
        this.appliedPositions.merge(log, range.last(), Math::max);
        wake(log);
        this.lastPositions.merge(log, range.last(), Math::max);
        return true;
    }

    /** @return the log identity a per-log object's key names, {@code logs/<log-id>/<first-position>} */
    static Optional<String> identityOf(final String objectKey) {
        if (!objectKey.startsWith(TransactionLogObject.PREFIX)) {
            return Optional.empty();
        }
        final int slash = objectKey.indexOf('/', TransactionLogObject.PREFIX.length());
        return slash < 0 ? Optional.empty()
                : Optional.of(objectKey.substring(TransactionLogObject.PREFIX.length(), slash));
    }

    /** @return the log identities of the ended declarations the write log still remembers */
    synchronized Set<String> endedIdentities() {
        return Set.copyOf(this.ended);
    }

    synchronized List<String> releasedUpTo(final long time) {
        return this.released.entrySet().stream().filter(entry -> entry.getValue() <= time).map(Map.Entry::getKey)
                .toList();
    }

    /** @param objectKey a released batch object the retention removed from object storage */
    synchronized void removed(final String objectKey) {
        this.released.remove(objectKey);
        this.digests.remove(objectKey);
    }

    /**
     * @param objectKey an object's key
     * @return whether a committed batch refers to it and the retention has not removed it
     */
    synchronized boolean known(final String objectKey) {
        return this.unapplied.containsKey(objectKey) || this.released.containsKey(objectKey);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return how many of the schema's committed transactions are not applied yet, as far as the group knows
     */
    synchronized long backlog(final String reference, final String schema) {
        final LogId log = new LogId(reference, schema);
        return Math.max(0, this.lastPositions.getOrDefault(log, 0L) - this.appliedPositions.getOrDefault(log, 0L));
    }

    /** @return every schema's log with its last position */
    synchronized List<LoggedAsynchronousWrites.SchemaLog> logs() {
        return this.lastPositions.entrySet().stream().map(last -> new LoggedAsynchronousWrites.SchemaLog(
                last.getKey().reference(), last.getKey().schema(), last.getValue())).toList();
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the last position of the schema's log, 0 while it is empty
     */
    synchronized long lastPosition(final String reference, final String schema) {
        return this.lastPositions.getOrDefault(new LogId(reference, schema), 0L);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position after which to read
     * @param limit     how many transactions to read at most
     * @return the committed transactions of the schema's log after the position, in log order
     */
    synchronized List<Committed> committedAfter(final String reference, final String schema, final long position,
            final int limit) {
        final LogId id = new LogId(reference, schema);
        final NavigableMap<Long, Committed> log = this.logs.get(id);
        if (log == null) {
            return List.of();
        }
        final Halt halt = this.halts.get(id);
        if (halt != null && position >= halt.position()) {
            return List.of();
        }
        final NavigableMap<Long, Committed> open = halt == null ? log : log.headMap(halt.position(), false);
        return open.tailMap(position, false).values().stream().limit(limit).toList();
    }

    private void remember(final OutcomeId id, final LogApplier.TransactionOutcome outcome) {
        if (this.outcomes.putIfAbsent(id, outcome) == null && this.outcomes.size() > LoggedAsynchronousWrites
                .KEPT_OUTCOMES) {
            this.outcomes.remove(this.outcomes.keySet().iterator().next());
        }
        final List<CompletableFuture<RecordedOutcome>> waiting = this.outcomeWaits.remove(id);
        if (waiting != null) {
            final RecordedOutcome recorded = new RecordedOutcome(outcome.rowCounts(), outcome.sqlState());
            waiting.forEach(wait -> wait.complete(recorded));
        }
    }

    /**
     * Waits for the outcome the apply records of a transaction, which the instance group tells every peer as soon as
     * the reference committed it, so a client is answered from it on any instance (ADR-154).
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the transaction's position
     * @return completes with the transaction's outcome; a caller that stops waiting cancels it, and the log forgets it
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    synchronized CompletableFuture<RecordedOutcome> outcomeRecorded(final String reference, final String schema,
            final long position) {
        final Optional<RecordedOutcome> known = outcome(reference, schema, position);
        if (known.isPresent()) {
            return CompletableFuture.completedFuture(known.get());
        }
        final OutcomeId id = new OutcomeId(new LogId(reference, schema), position);
        final CompletableFuture<RecordedOutcome> recorded = new CompletableFuture<>();
        this.outcomeWaits.computeIfAbsent(id, key -> new ArrayList<>()).add(recorded);
        recorded.whenComplete((done, failure) -> {
            if (recorded.isCancelled()) {
                forgetOutcomeWait(id, recorded);
            }
        });
        return recorded;
    }

    private synchronized void forgetOutcomeWait(final OutcomeId id, final CompletableFuture<RecordedOutcome> wait) {
        final List<CompletableFuture<RecordedOutcome>> waiting = this.outcomeWaits.get(id);
        if (waiting != null && waiting.remove(wait) && waiting.isEmpty()) {
            this.outcomeWaits.remove(id);
        }
    }

    /**
     * @param reference the reference of the client's session
     * @param asked     a transaction ID or idempotency key
     * @return the remembered transactions of the reference that carry it, of the last {@value #REMEMBERED_KEYS}, in
     *         the order of their schemas and positions
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    synchronized List<KnownTransaction> known(final String reference, final String asked) {
        return this.transactions.values().stream()
                .filter(transaction -> transaction.reference().equals(reference) && transaction.answers(asked))
                .sorted(java.util.Comparator.comparing(KnownTransaction::schema)
                        .thenComparingLong(KnownTransaction::position))
                .toList();
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  a transaction's position
     * @return what the apply recorded of the transaction, empty when it is not applied or no longer kept
     */
    synchronized Optional<RecordedOutcome> outcome(final String reference, final String schema, final long position) {
        return Optional.ofNullable(this.outcomes.get(new OutcomeId(new LogId(reference, schema), position)))
                .map(outcome -> new RecordedOutcome(outcome.rowCounts(), outcome.sqlState()));
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the applied position the instance group knows, 0 while it knows none
     */
    synchronized long appliedPosition(final String reference, final String schema) {
        return this.appliedPositions.getOrDefault(new LogId(reference, schema), 0L);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the SQLSTATE of each transaction of the log its reference kept as a dead letter, by position
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    synchronized Map<Long, String> exclusions(final String reference, final String schema) {
        return Map.copyOf(this.exclusions.getOrDefault(new LogId(reference, schema), new TreeMap<>()));
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the kept outcomes of the schema's transactions, in position order
     */
    synchronized List<LogApplier.TransactionOutcome> outcomes(final String reference, final String schema) {
        final LogId log = new LogId(reference, schema);
        return this.outcomes.entrySet().stream().filter(outcome -> outcome.getKey().log().equals(log))
                .map(Map.Entry::getValue)
                .sorted(java.util.Comparator.comparingLong(LogApplier.TransactionOutcome::position)).toList();
    }

    @Override
    public synchronized byte[] snapshot() {
        return IntakeBatch.write(out -> {
            out.writeInt(SNAPSHOT_FORMAT);
            out.writeInt(this.lastPositions.size());
            for (final Map.Entry<LogId, Long> last : this.lastPositions.entrySet()) {
                IntakeBatch.writeText(out, last.getKey().reference());
                IntakeBatch.writeText(out, last.getKey().schema());
                out.writeLong(last.getValue());
                final NavigableMap<Long, Committed> log = this.logs.getOrDefault(last.getKey(), new TreeMap<>());
                out.writeInt(log.size());
                for (final Committed committed : log.values()) {
                    out.writeLong(committed.position());
                    IntakeBatch.writeText(out, committed.transactionId());
                    IntakeBatch.writeText(out, committed.objectKey());
                    out.writeInt(committed.ordinal());
                }
            }
            out.writeInt(this.keys.size());
            for (final Map.Entry<KeyId, RememberedKey> key : this.keys.entrySet()) {
                IntakeBatch.writeText(out, key.getKey().log().reference());
                IntakeBatch.writeText(out, key.getKey().log().schema());
                IntakeBatch.writeText(out, key.getKey().key());
                IntakeBatch.writeText(out, key.getValue().transactionId());
                IntakeBatch.writeOptional(out, key.getValue().digest().orElse(null));
            }
            out.writeInt(this.appliedPositions.size());
            for (final Map.Entry<LogId, Long> applied : this.appliedPositions.entrySet()) {
                IntakeBatch.writeText(out, applied.getKey().reference());
                IntakeBatch.writeText(out, applied.getKey().schema());
                out.writeLong(applied.getValue());
            }
            out.writeLong(this.clock);
            out.writeInt(this.released.size());
            for (final Map.Entry<String, Long> object : this.released.entrySet()) {
                IntakeBatch.writeText(out, object.getKey());
                out.writeLong(object.getValue());
            }
            out.writeInt(this.outcomes.size());
            for (final Map.Entry<OutcomeId, LogApplier.TransactionOutcome> outcome : this.outcomes.entrySet()) {
                IntakeBatch.writeText(out, outcome.getKey().log().reference());
                IntakeBatch.writeText(out, outcome.getKey().log().schema());
                BufferedWriteAppliedPositions.writeOutcome(out, outcome.getValue());
            }
            out.writeInt(this.transactions.size());
            for (final KnownTransaction transaction : this.transactions.values()) {
                IntakeBatch.writeText(out, transaction.reference());
                IntakeBatch.writeText(out, transaction.schema());
                out.writeLong(transaction.position());
                IntakeBatch.writeText(out, transaction.transactionId());
                IntakeBatch.writeOptional(out, transaction.idempotencyKey().orElse(null));
                IntakeBatch.writeOptional(out, transaction.role().orElse(null));
            }
            writeProducers(out);
            writeAcceptanceTimes(out);
            writeEndsAndChecks(out);
        });
    }

    /** Writes the ended log identities of format 9, and the checksums and halts of format 10. */
    private void writeEndsAndChecks(final DataOutputStream out) throws IOException {
        out.writeInt(this.ended.size());
        for (final String identity : this.ended) {
            IntakeBatch.writeText(out, identity);
        }
        out.writeInt(this.digests.size());
        for (final Map.Entry<String, String> digest : this.digests.entrySet()) {
            IntakeBatch.writeText(out, digest.getKey());
            IntakeBatch.writeText(out, digest.getValue());
        }
        out.writeInt(this.halts.size());
        for (final Halt halt : this.halts.values()) {
            BufferedWriteLogHalts.writeHalt(out, halt);
        }
        out.writeInt(this.exclusions.values().stream().mapToInt(Map::size).sum());
        for (final Map.Entry<LogId, TreeMap<Long, String>> log : this.exclusions.entrySet()) {
            for (final Map.Entry<Long, String> excluded : log.getValue().entrySet()) {
                IntakeBatch.writeText(out, log.getKey().reference());
                IntakeBatch.writeText(out, log.getKey().schema());
                out.writeLong(excluded.getKey());
                IntakeBatch.writeText(out, excluded.getValue());
            }
        }
        writeCompactions(out);
    }

    /** Writes the exclusive logs and their compacted ranges, which format 12 added. */
    private void writeCompactions(final DataOutputStream out) throws IOException {
        out.writeInt(this.exclusiveLogs.size());
        for (final Map.Entry<LogId, String> log : this.exclusiveLogs.entrySet()) {
            IntakeBatch.writeText(out, log.getKey().reference());
            IntakeBatch.writeText(out, log.getKey().schema());
            IntakeBatch.writeText(out, log.getValue());
        }
        out.writeInt(this.compacted.values().stream().mapToInt(Map::size).sum());
        for (final Map.Entry<LogId, TreeMap<Long, Compacted>> log : this.compacted.entrySet()) {
            for (final Compacted range : log.getValue().values()) {
                IntakeBatch.writeText(out, log.getKey().reference());
                IntakeBatch.writeText(out, log.getKey().schema());
                out.writeLong(range.first());
                out.writeLong(range.last());
                IntakeBatch.writeText(out, range.objectKey());
                IntakeBatch.writeText(out, range.checksum());
                out.writeLong(range.term());
            }
        }
    }

    /** Reads the exclusive logs and their compacted ranges, which format 12 added. */
    private void readCompactions(final DataInputStream in) throws IOException {
        final int exclusive = in.readInt();
        for (int number = 0; number < exclusive; ++number) {
            this.exclusiveLogs.put(new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in)),
                    IntakeBatch.readText(in));
        }
        final int ranges = in.readInt();
        for (int number = 0; number < ranges; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            final Compacted range = new Compacted(in.readLong(), in.readLong(), IntakeBatch.readText(in),
                    IntakeBatch.readText(in), in.readLong());
            this.compacted.computeIfAbsent(log, key -> new TreeMap<>()).put(range.first(), range);
        }
    }

    private void writeAcceptanceTimes(final DataOutputStream out) throws IOException {
        out.writeLong(this.lastAccepted);
        final List<Map.Entry<LogId, Committed>> timed = new ArrayList<>();
        this.logs.forEach((log, committed) -> committed.values().stream().filter(entry -> entry.acceptedAt() > 0)
                .forEach(entry -> timed.add(Map.entry(log, entry))));
        out.writeInt(timed.size());
        for (final Map.Entry<LogId, Committed> entry : timed) {
            IntakeBatch.writeText(out, entry.getKey().reference());
            IntakeBatch.writeText(out, entry.getKey().schema());
            out.writeLong(entry.getValue().position());
            out.writeLong(entry.getValue().acceptedAt());
        }
    }

    private void writeProducers(final java.io.DataOutputStream out) throws IOException {
        final Map<ProducerSessions.Id, ProducerSessions.Session> sessions = this.producers.sessions();
        out.writeInt(sessions.size());
        for (final Map.Entry<ProducerSessions.Id, ProducerSessions.Session> session : sessions.entrySet()) {
            IntakeBatch.writeText(out, session.getKey().role());
            IntakeBatch.writeText(out, session.getKey().producer());
            IntakeBatch.writeText(out, session.getKey().reference());
            IntakeBatch.writeText(out, session.getKey().schema());
            out.writeLong(session.getValue().epoch());
            out.writeLong(session.getValue().sequence());
            out.writeInt(session.getValue().inFlight().size());
            for (final long position : session.getValue().inFlight()) {
                out.writeLong(position);
            }
        }
    }

    private void readProducers(final DataInputStream in) throws IOException {
        final int count = in.readInt();
        for (int number = 0; number < count; ++number) {
            final ProducerSessions.Id id = new ProducerSessions.Id(IntakeBatch.readText(in), IntakeBatch.readText(in),
                    IntakeBatch.readText(in), IntakeBatch.readText(in));
            final long epoch = in.readLong();
            final long sequence = in.readLong();
            final int inFlight = in.readInt();
            final TreeSet<Long> positions = new TreeSet<>();
            for (int position = 0; position < inFlight; ++position) {
                positions.add(in.readLong());
            }
            this.producers.restore(id, new ProducerSessions.Session(epoch, sequence, positions));
        }
    }

    @Override
    public synchronized void restore(final byte[] snapshot) {
        this.lastPositions.clear();
        this.logs.clear();
        this.keys.clear();
        this.outcomes.clear();
        this.transactions.clear();
        this.appliedPositions.clear();
        this.unapplied.clear();
        this.released.clear();
        this.ended.clear();
        this.digests.clear();
        this.halts.clear();
        this.exclusions.clear();
        this.exclusiveLogs.clear();
        this.compacted.clear();
        this.producers.clear();
        this.clock = 0;
        this.lastAccepted = 0;
        if (snapshot.length == 0) {
            return;
        }
        IntakeBatch.read(snapshot, in -> {
            final int format = in.readInt();
            if (format < 1 || format > SNAPSHOT_FORMAT) {
                throw IntakeBatch.malformed(null);
            }
            readLogs(in);
            final int keyCount = readKeys(in, format);
            readSince(in, format);
            return keyCount;
        });
        List.copyOf(this.appliedWaits.keySet()).forEach(this::wake);
    }

    /** Reads the parts that later snapshot formats added after the keys. */
    private void readSince(final DataInputStream in, final int format) throws IOException {
        final int appliedCount = format == 1 ? 0 : in.readInt();
        for (int number = 0; number < appliedCount; ++number) {
            this.appliedPositions.put(new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in)), in.readLong());
        }
        if (format >= 3) {
            readReleased(in);
        }
        if (format >= 5) {
            readOutcomes(in);
        }
        if (format >= 6) {
            readTransactions(in);
        }
        if (format >= 7) {
            readProducers(in);
        }
        if (format >= 8) {
            readAcceptanceTimes(in);
        }
        if (format >= 9) {
            readEnded(in);
        }
        if (format >= 10) {
            final int count = in.readInt();
            for (int number = 0; number < count; ++number) {
                this.digests.put(IntakeBatch.readText(in), IntakeBatch.readText(in));
            }
            final int halted = in.readInt();
            for (int number = 0; number < halted; ++number) {
                final Halt halt = BufferedWriteLogHalts.readHalt(in);
                this.halts.put(new LogId(halt.reference(), halt.schema()), halt);
            }
        }
        if (format >= 11) {
            readExclusions(in);
        }
        if (format >= 12) {
            readCompactions(in);
        }
    }

    /** Reads the logs whose registration ended, which format 9 added. */
    private void readEnded(final DataInputStream in) throws IOException {
        final int count = in.readInt();
        for (int number = 0; number < count; ++number) {
            this.ended.add(IntakeBatch.readText(in));
        }
    }

    /** Reads the reference's exclusions of each log, which format 11 added. */
    private void readExclusions(final DataInputStream in) throws IOException {
        final int excluded = in.readInt();
        for (int number = 0; number < excluded; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            this.exclusions.computeIfAbsent(log, key -> new TreeMap<>()).put(in.readLong(), IntakeBatch.readText(in));
        }
    }

    /** Reads the acceptance times of the committed transactions, which format 8 added (ADR-214). */
    private void readAcceptanceTimes(final DataInputStream in) throws IOException {
        this.lastAccepted = in.readLong();
        final int count = in.readInt();
        for (int number = 0; number < count; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            final long position = in.readLong();
            final long acceptedAt = in.readLong();
            final NavigableMap<Long, Committed> committed = this.logs.get(log);
            final Committed found = committed == null ? null : committed.get(position);
            if (found == null) {
                throw IntakeBatch.malformed(null);
            }
            committed.put(position, new Committed(position, found.transactionId(), found.objectKey(),
                    found.ordinal(), acceptedAt));
        }
    }

    private int readKeys(final DataInputStream in, final int format) throws IOException {
        final int keyCount = in.readInt();
        for (int number = 0; number < keyCount; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            final KeyId key = new KeyId(log, IntakeBatch.readText(in));
            final String transactionId = IntakeBatch.readText(in);
            this.keys.put(key, new RememberedKey(transactionId,
                    format < 4 ? Optional.empty() : Optional.ofNullable(IntakeBatch.readOptional(in))));
        }
        return keyCount;
    }

    private void readTransactions(final DataInputStream in) throws IOException {
        final int count = in.readInt();
        for (int number = 0; number < count; ++number) {
            final String reference = IntakeBatch.readText(in);
            final String schema = IntakeBatch.readText(in);
            final long position = in.readLong();
            final String transactionId = IntakeBatch.readText(in);
            final Optional<String> key = Optional.ofNullable(IntakeBatch.readOptional(in));
            final Optional<String> role = Optional.ofNullable(IntakeBatch.readOptional(in));
            this.transactions.put(transactionId,
                    new KnownTransaction(reference, schema, position, transactionId, key, role));
        }
    }

    private void readOutcomes(final DataInputStream in) throws IOException {
        final int outcomeCount = in.readInt();
        for (int number = 0; number < outcomeCount; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            final LogApplier.TransactionOutcome outcome = BufferedWriteAppliedPositions.readOutcome(in);
            this.outcomes.put(new OutcomeId(log, outcome.position()), outcome);
        }
    }

    private void readLogs(final DataInputStream in) throws IOException {
        final int logCount = in.readInt();
        for (int number = 0; number < logCount; ++number) {
            final LogId log = new LogId(IntakeBatch.readText(in), IntakeBatch.readText(in));
            this.lastPositions.put(log, in.readLong());
            final int committedCount = in.readInt();
            final NavigableMap<Long, Committed> entries = new TreeMap<>();
            for (int entry = 0; entry < committedCount; ++entry) {
                final Committed committed = new Committed(in.readLong(), IntakeBatch.readText(in),
                        IntakeBatch.readText(in), in.readInt());
                entries.put(committed.position(), committed);
                this.unapplied.merge(committed.objectKey(), 1, Integer::sum);
            }
            this.logs.put(log, entries);
        }
    }

    private void readReleased(final DataInputStream in) throws IOException {
        this.clock = in.readLong();
        final int releasedCount = in.readInt();
        for (int number = 0; number < releasedCount; ++number) {
            this.released.put(IntakeBatch.readText(in), in.readLong());
        }
    }
}
