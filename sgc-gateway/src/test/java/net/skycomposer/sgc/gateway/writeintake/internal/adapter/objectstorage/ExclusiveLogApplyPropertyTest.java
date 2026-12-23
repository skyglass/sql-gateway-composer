package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LogApplier.BatchApplied;
import net.skycomposer.sgc.database.spi.LogApplier.MemberApplied;
import net.skycomposer.sgc.database.spi.LogApplier.Outcome;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.logapply.application.service.BufferedBatchApplierUseCase;
import net.skycomposer.sgc.gateway.logapply.application.service.InMemoryBufferedRegistrations;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedApplyBatch;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.storage.FileSystemObjectStorage;

/**
 * Random sequences of what can happen to an exclusive schema's log and its databases: appends, poison transactions
 * the databases refuse, databases that do not answer, leader changes, a paused former leader that wakes up, crashes of
 * the apply, and a batch object that is removed from object storage and restored. The write log, its reader, and the
 * apply are the real ones, the databases stand-ins that keep their position, term, rows, and runs as the provider's
 * apply tables do. After every step: no database applies a transaction twice or out of order, no position moves back, a
 * fenced leader changes nothing and records nothing, and a halted log is applied no further; at the end, every
 * transaction is applied once, in order, with the same dead letters on every database, and the recorded runs account
 * for every applied position.
 */
class ExclusiveLogApplyPropertyTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String COPY = "rewind-bank-copy";
    private static final String SCHEMA = "bank";
    private static final int SEQUENCES = 20;
    private static final int STEPS = 70;

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void appliesEveryTransactionOnceAndInOrderWhateverHappens(@TempDir final Path directory) {
        final Map<String, Integer> seen = new HashMap<>();
        for (long seed = 1; seed <= SEQUENCES; ++seed) {
            new Sequence(seed, directory.resolve("sequence-" + seed), seen).run();
        }
        assertThat(seen).as("the sequences fence a former leader, halt the log, and keep dead letters")
                .containsKeys("fenced", "halted", "dead letter");
    }

    /** A database as the apply sees it: its position, the term it recorded, its rows, dead letters, and runs. */
    private static final class Database {
        private final String name;
        private long position;
        private long term;
        private final List<Long> rows = new ArrayList<>();
        private final List<Long> deadLetters = new ArrayList<>();
        private final List<long[]> runs = new ArrayList<>();
        private final java.util.TreeMap<Long, LogApplier.TransactionOutcome> outcomes = new java.util.TreeMap<>();
        private boolean unreachable;

        Database(final String name) {
            this.name = name;
        }

        String state() {
            return this.position + "/" + this.term + "/" + this.rows + "/" + this.deadLetters + "/" + this.runs.size();
        }

        LogApplier.ApplySession session(final String seed) throws ProviderException {
            if (this.unreachable) {
                throw new ProviderException("08001", "connection refused", null);
            }
            return new LogApplier.ApplySession() {
                @Override
                public long position(final String schema) {
                    return Database.this.position;
                }

                @Override
                public BatchApplied apply(final LogApplier.Batch batch) {
                    if (batch.term() < Database.this.term) {
                        return new BatchApplied(List.of(), Optional.of(new LogApplier.Stop(LogApplier.StopKind.FENCED,
                                Database.this.position, "fenced")), Database.this.position, Duration.ZERO);
                    }
                    final List<MemberApplied> applied = new ArrayList<>();
                    long next = Database.this.position;
                    for (final LogApplier.Member member : batch.members()) {
                        assertThat(member.position()).as("%s: %s applies in order, once", seed, Database.this.name)
                                .isEqualTo(next + 1);
                        next = member.position();
                        final boolean poison = member.deadLetter().isPresent() || member.writes().stream()
                                .anyMatch(write -> write.sql().contains("poison"));
                        Database.this.outcomes.put(next, new LogApplier.TransactionOutcome(next,
                                member.transactionId(), member.idempotencyKey(), poison ? List.of() : List.of(1L),
                                poison ? Optional.of("23514") : Optional.empty()));
                        if (poison) {
                            Database.this.deadLetters.add(next);
                            applied.add(new MemberApplied(next, Outcome.DEAD_LETTER, 0, Optional.of("23514"),
                                    Optional.of("poison")));
                        } else {
                            Database.this.rows.add(next);
                            applied.add(new MemberApplied(next, Outcome.APPLIED, 1, Optional.empty(),
                                    Optional.empty(), List.of(1L)));
                        }
                    }
                    Database.this.runs.add(new long[] {Database.this.position + 1, next});
                    Database.this.position = next;
                    Database.this.term = batch.term();
                    return new BatchApplied(applied, Optional.empty(), next, Duration.ZERO);
                }

                @Override
                public List<LogApplier.TransactionOutcome> outcomes(final String schema, final long after) {
                    return List.copyOf(Database.this.outcomes.tailMap(after, false).values());
                }

                @Override
                public java.util.Set<String> usable(final java.util.Set<String> schemas) {
                    return schemas;
                }

                @Override
                public void close() {
                    // nothing to release
                }
            };
        }
    }

    private static final class Sequence {
        private final String seed;
        private final Random random;
        private final FileSystemObjectStorage storage;
        private final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        private final ObjectStorageBufferedWriteLogTest.OneProcessGroup group;
        private final ObjectStorageLoggedAsynchronousWrites reader;
        private final Map<String, Database> databases = new LinkedHashMap<>();
        private final AtomicLong term = new AtomicLong(1);
        private BufferedBatchApplierUseCase leader;
        /** A former leader that paused before the last leader change, with the term it had. */
        private BufferedBatchApplierUseCase paused;
        private long pausedTerm;
        private final Map<String, Long> reached = new HashMap<>();
        private final Map<String, byte[]> removed = new HashMap<>();
        private long appended;
        private Optional<BufferedWriteLogPositions.Halt> halted = Optional.empty();

        private final Map<String, Integer> seen;

        Sequence(final long seed, final Path directory, final Map<String, Integer> seen) {
            this.seen = seen;
            this.seed = "seed " + seed;
            this.random = new Random(seed);
            this.storage = new FileSystemObjectStorage(directory);
            this.group = new ObjectStorageBufferedWriteLogTest.OneProcessGroup("one", List.of(this.positions),
                    new AtomicLong());
            this.reader = new ObjectStorageLoggedAsynchronousWrites(this.storage, this.positions, this.group,
                    Clock.systemUTC());
            for (final String name : List.of(REFERENCE, COPY)) {
                this.databases.put(name, new Database(name));
                this.reached.put(name, 0L);
            }
            this.leader = applier(1);
        }

        private BufferedBatchApplierUseCase applier(final long leaderTerm) {
            return new BufferedBatchApplierUseCase(new BufferedBatchApplierUseCase.Sources(this.reader,
                    reference -> Optional.of(this.databases.get(reference).session(this.seed)),
                    (reference, schema, done, duration) -> {
                        // no metrics
                    }, deadLetter -> {
                        // no announcements
                    }, new InMemoryBufferedRegistrations(), () -> Map.of(SCHEMA, List.of(REFERENCE, COPY))),
                    () -> leaderTerm, new BufferedApplyBatch.Limits(3, 100, 1_000_000), Duration.ZERO,
                    System::nanoTime);
        }

        void run() {
            try (ObjectStorageBufferedWriteLog log = new ObjectStorageBufferedWriteLog(this.storage, this.group,
                    this.positions, new ObjectStorageBufferedWriteLog.Settings(Duration.ofMillis(1), 1,
                            Duration.ofSeconds(2)), task -> Thread.ofVirtual().start(task),
                    new SimpleAsyncTaskScheduler())) {
                for (int step = 0; step < STEPS; ++step) {
                    step(log);
                    checkAfterEveryStep();
                }
            }
            new HashMap<>(this.removed).forEach(this::restore);
            this.databases.values().forEach(database -> database.unreachable = false);
            for (int run = 0; run < 50 && !caughtUp(); ++run) {
                this.leader.applyAll();
                checkAfterEveryStep();
            }
            checkAtTheEnd();
        }

        private void step(final ObjectStorageBufferedWriteLog log) {
            final int dice = this.random.nextInt(100);
            if (dice < 45) {
                final long id = ++this.appended;
                final String sql = this.random.nextInt(8) == 0 ? "INSERT INTO poison VALUES ($1)"
                        : "INSERT INTO transfer VALUES ($1)";
                log.append(new AsynchronousTransaction(REFERENCE, SCHEMA, List.of(new AsynchronousTransaction.Write(
                        sql, List.of(String.valueOf(id)))), Optional.empty(), "\"" + SCHEMA + "\"", "teller"))
                        .orTimeout(10, TimeUnit.SECONDS).join();
            } else if (dice < 72) {
                this.leader.applyAll();
            } else if (dice < 78) {
                final Database database = this.databases.get(this.random.nextBoolean() ? REFERENCE : COPY);
                database.unreachable = !database.unreachable;
            } else if (dice < 83) {
                this.paused = this.leader;
                this.pausedTerm = this.term.get();
                this.leader = applier(this.term.incrementAndGet());
            } else if (dice < 89) {
                formerLeaderWakesUp();
            } else if (dice < 93) {
                // the apply crashes, and the leader's next run starts from the databases and the log
                this.leader = applier(this.term.get());
            } else if (dice < 96) {
                damage();
            } else if (!this.removed.isEmpty()) {
                final String key = this.removed.keySet().iterator().next();
                restore(key, this.removed.get(key));
            }
        }

        private void formerLeaderWakesUp() {
            if (this.paused == null) {
                return;
            }
            final Map<String, String> fenced = new HashMap<>();
            this.databases.forEach((name, database) -> {
                if (database.term > this.pausedTerm) {
                    fenced.put(name, database.state());
                }
            });
            this.paused.applyAll();
            if (!fenced.isEmpty()) {
                this.seen.merge("fenced", 1, Integer::sum);
            }
            fenced.forEach((name, before) -> assertThat(this.databases.get(name).state())
                    .as("%s: a fenced leader changes nothing on %s and records nothing", this.seed, name)
                    .isEqualTo(before));
        }

        /** Removes the batch object that holds the copy's next transaction, while the copy has not applied it. */
        private void damage() {
            final List<BufferedWriteLogPositions.Committed> next = this.positions.committedAfter(REFERENCE, SCHEMA,
                    this.databases.get(COPY).position, 1);
            if (next.isEmpty() || this.removed.containsKey(next.getFirst().objectKey())) {
                return;
            }
            final String key = next.getFirst().objectKey();
            this.storage.read(key).ifPresent(content -> {
                this.removed.put(key, content);
                this.storage.delete(key);
            });
        }

        private void restore(final String key, final byte[] content) {
            this.storage.create(key, content);
            this.removed.remove(key);
        }

        /**
         * Checks the positions against the ones before the step and the halt the log had before it, while its object is
         * still missing: a halt raised during the step may follow the reference's apply of the same run, which read
         * the batches from the memory of the instance that uploaded them, and a restored object lifts it at the next
         * read.
         */
        private void checkAfterEveryStep() {
            this.databases.forEach((name, database) -> {
                final long before = this.reached.get(name);
                assertThat(database.position).as("%s: the position of %s never moves back", this.seed, name)
                        .isGreaterThanOrEqualTo(before);
                this.halted.filter(halt -> this.removed.containsKey(halt.objectKey()))
                        .ifPresent(halt -> assertThat(database.position)
                        .as("%s: %s applies nothing at or after the halt at %s", this.seed, name, halt.position())
                        .isLessThanOrEqualTo(Math.max(before, halt.position() - 1)));
                this.reached.put(name, database.position);
            });
            this.halted = this.positions.halt(REFERENCE, SCHEMA);
            this.halted.ifPresent(halt -> this.seen.merge("halted", 1, Integer::sum));
        }

        private boolean caughtUp() {
            return this.databases.values().stream().allMatch(database -> database.position == this.appended);
        }

        private void checkAtTheEnd() {
            assertThat(this.positions.halts()).as("%s: the restored objects lift the halt", this.seed).isEmpty();
            final Database reference = this.databases.get(REFERENCE);
            if (!reference.deadLetters.isEmpty()) {
                this.seen.merge("dead letter", 1, Integer::sum);
            }
            for (final Database database : this.databases.values()) {
                assertThat(database.position).as("%s: %s applied the whole log", this.seed, database.name)
                        .isEqualTo(this.appended);
                final List<Long> all = new ArrayList<>(database.rows);
                all.addAll(database.deadLetters);
                assertThat(all).as("%s: %s applied each transaction once", this.seed, database.name)
                        .doesNotHaveDuplicates().hasSize((int) this.appended);
                assertThat(database.rows).as("%s: %s applied in the log's order", this.seed, database.name)
                        .isSorted();
                assertThat(database.deadLetters).as("%s: %s keeps the reference's dead letters", this.seed,
                        database.name).isEqualTo(reference.deadLetters);
                long covered = 0;
                for (final long[] run : database.runs) {
                    assertThat(run[0]).as("%s: the runs of %s account for every position", this.seed, database.name)
                            .isEqualTo(covered + 1);
                    covered = run[1];
                }
                assertThat(covered).isEqualTo(database.position);
            }
        }
    }
}
