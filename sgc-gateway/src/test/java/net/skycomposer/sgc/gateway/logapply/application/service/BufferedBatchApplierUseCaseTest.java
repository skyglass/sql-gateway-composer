package net.skycomposer.sgc.gateway.logapply.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LogApplier.BatchApplied;
import net.skycomposer.sgc.database.spi.LogApplier.MemberApplied;
import net.skycomposer.sgc.database.spi.LogApplier.Outcome;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedApplyBatch;
import net.skycomposer.sgc.gateway.logapply.domain.BufferedDeadLetter;

class BufferedBatchApplierUseCaseTest {
    private final Map<String, Long> lastPositions = new HashMap<>();
    private final Map<String, Long> applied = new HashMap<>();
    private final List<LogApplier.Batch> batches = new ArrayList<>();
    private final List<String> refusedAt = new ArrayList<>();
    private Optional<LogApplier.Stop> stopAtSecondBatch = Optional.empty();
    private Optional<LogApplier.Stop> stopEveryBatch = Optional.empty();
    private final Map<Long, String> excludedByReference = new java.util.HashMap<>();
    private final List<String> unreachable = new ArrayList<>();
    private final List<LogApplier.TransactionOutcome> kept = new ArrayList<>();
    private final List<LogApplier.Member> followed = new ArrayList<>();
    private final java.util.Set<String> answered = new java.util.HashSet<>();
    private final Map<String, Long> groupApplied = new HashMap<>();
    private final List<List<Long>> carried = new ArrayList<>();
    private boolean reportsLost;
    private int metered;
    private final List<String> reported = new ArrayList<>();
    private final List<net.skycomposer.sgc.gateway.logapply.domain.BufferedDeadLetter> announced = new ArrayList<>();
    private final InMemoryBufferedRegistrations registrations = new InMemoryBufferedRegistrations();
    private final java.util.Set<String> unusable = new java.util.HashSet<>();
    private final Map<String, java.time.Instant> deadlines = new HashMap<>();
    private int opened;
    private int positionReads;
    private int closed;
    private long leaderTerm = 7;
    private boolean failNextApply;
    private Runnable whenAsked = () -> {
        // the log stays as it is
    };

    private final LoggedAsynchronousWrites log = new LoggedAsynchronousWrites() {
        @Override
        public List<SchemaLog> logs() {
            return lastPositions.entrySet().stream().map(last -> new SchemaLog(last.getKey().split("/")[0],
                    last.getKey().split("/")[1], last.getValue())).toList();
        }

        @Override
        public List<Logged> after(final String reference, final String schema, final long position, final int limit) {
            final long last = lastPositions.getOrDefault(reference + "/" + schema, 0L);
            final List<Logged> logged = new ArrayList<>();
            for (long next = position + 1; next <= last && logged.size() < limit; ++next) {
                logged.add(new Logged(next, "tx-" + next, Optional.empty(), "\"" + schema + "\"",
                        List.of(new LogApplier.Write("INSERT INTO t VALUES ($1)", List.of(String.valueOf(next)))),
                        Optional.ofNullable(deadlines.get("tx-" + next)), answered.contains("tx-" + next)));
            }
            return logged;
        }

        @Override
        public void applied(final String reference, final String schema, final long position,
                final List<LogApplier.TransactionOutcome> outcomes) {
            reported.add(reference + "/" + schema + "@" + position);
            carried.add(outcomes.stream().map(LogApplier.TransactionOutcome::position).toList());
            if (!reportsLost) {
                groupApplied.put(reference + "/" + schema, position);
            }
        }

        @Override
        public long appliedPosition(final String reference, final String schema) {
            return groupApplied.getOrDefault(reference + "/" + schema, 0L);
        }

        @Override
        public List<LogApplier.TransactionOutcome> outcomes(final String reference, final String schema) {
            return List.of();
        }

        @Override
        public Map<Long, String> exclusions(final String reference, final String schema) {
            return excludedByReference;
        }
    };

    /** The fixture's clock of the registration check: each run passes the interval, unless the clock stands still. */
    private long nanos;
    private boolean clockStandsStill;
    private final BufferedBatchApplierUseCase applier = new BufferedBatchApplierUseCase(new BufferedBatchApplierUseCase
            .Sources(this.log, reference -> {
        if (this.unreachable.contains(reference)) {
            throw new ProviderException("08001", "connection refused", null);
        }
        if (reference.equals("archive")) {
            return Optional.empty();
        }
        ++this.opened;
        return Optional.of(session(reference));
    }, (reference, schema, done, duration) -> ++this.metered, this.announced::add, this.registrations, Map::of),
            () -> this.leaderTerm, new BufferedApplyBatch.Limits(2, 100, 1_000_000), Duration.ofSeconds(5),
            () -> this.clockStandsStill ? this.nanos : (this.nanos += Duration.ofSeconds(5).toNanos()));

    private LogApplier.ApplySession session(final String reference) {
        return new LogApplier.ApplySession() {
            @Override
            public long position(final String schema) {
                ++positionReads;
                return applied.getOrDefault(reference + "/" + schema, 0L);
            }

            @Override
            public BatchApplied apply(final LogApplier.Batch batch) throws ProviderException {
                if (failNextApply) {
                    failNextApply = false;
                    throw new ProviderException("08006", "connection lost", null);
                }
                batches.add(batch);
                if (stopEveryBatch.isPresent()) {
                    return new BatchApplied(List.of(), stopEveryBatch, position(batch.schema()), Duration.ZERO);
                }
                if (batches.size() == 2 && stopAtSecondBatch.isPresent()) {
                    return new BatchApplied(List.of(), stopAtSecondBatch, position(batch.schema()), Duration.ZERO);
                }
                final List<MemberApplied> members = batch.members().stream().map(member -> refusedAt
                        .contains(member.transactionId())
                                ? new MemberApplied(member.position(), Outcome.DEAD_LETTER, 0, Optional.of("23505"),
                                        Optional.of("duplicate"))
                                : new MemberApplied(member.position(), Outcome.APPLIED, 1, Optional.empty(),
                                        Optional.empty()))
                        .toList();
                final long last = batch.members().getLast().position();
                applied.put(reference + "/" + batch.schema(), last);
                batch.members().forEach(member -> kept.add(new LogApplier.TransactionOutcome(member.position(),
                        member.transactionId(), member.idempotencyKey(),
                        refusedAt.contains(member.transactionId()) ? List.of() : List.of(1L),
                        refusedAt.contains(member.transactionId()) ? Optional.of("23505") : Optional.empty())));
                if (!reference.equals("rewind-bank")) {
                    followed.addAll(batch.members());
                }
                return new BatchApplied(members, Optional.empty(), last, Duration.ofMillis(1));
            }

            @Override
            public List<LogApplier.TransactionOutcome> outcomes(final String schema, final long after) {
                return kept.stream().filter(outcome -> outcome.position() > after).toList();
            }

            @Override
            public java.util.Set<String> usable(final java.util.Set<String> schemas) {
                whenAsked.run();
                return schemas.stream().filter(schema -> !unusable.contains(reference + "/" + schema))
                        .collect(java.util.stream.Collectors.toSet());
            }

            @Override
            public void close() {
                ++closed;
            }
        };
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void reportsEachCommitWithTheOutcomesTheInstanceGroupDoesNotKnowYet() {
        this.lastPositions.put("rewind-bank/transfers", 5L);
        this.applied.put("rewind-bank/transfers", 1L);
        this.groupApplied.put("rewind-bank/transfers", 1L);

        this.applier.applyAll();

        assertThat(this.carried).containsExactly(List.of(2L, 3L), List.of(4L, 5L));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void handsAWritePastItsDeadlineToTheApplyAsADeadLetterAndTheOthersToRun() {
        this.lastPositions.put("rewind-bank/transfers", 2L);
        this.deadlines.put("tx-1", java.time.Instant.now().minusSeconds(1));
        this.deadlines.put("tx-2", java.time.Instant.now().plusSeconds(60));

        this.applier.applyAll();

        assertThat(this.batches.getFirst().members()).extracting(LogApplier.Member::deadLetter).satisfiesExactly(
                expired -> assertThat(expired).hasValueSatisfying(deadLetter -> {
                    assertThat(deadLetter.sqlState()).isEqualTo("57014");
                    assertThat(deadLetter.message()).startsWith("W-SGC-139").contains("tx-1");
                }), notYet -> assertThat(notYet).isEmpty());
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void carriesTheOutcomesOfALostReportInTheNextReport() {
        this.lastPositions.put("rewind-bank/transfers", 5L);
        this.applied.put("rewind-bank/transfers", 1L);
        this.groupApplied.put("rewind-bank/transfers", 1L);
        this.reportsLost = true;

        this.applier.applyAll();

        assertThat(this.carried).containsExactly(List.of(2L, 3L), List.of(2L, 3L, 4L, 5L));
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void appliesEverySchemaBehindItsLogInBatchesWithTheLeadersTermAndKeepsDeadLetters() {
        this.lastPositions.put("rewind-bank/transfers", 5L);
        this.lastPositions.put("rewind-bank/accounts", 1L);
        this.lastPositions.put("rewind-bank/empty", 0L);
        this.applied.put("rewind-bank/transfers", 1L);
        this.refusedAt.add("tx-3");

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(run.applied()).isEqualTo(4);
        assertThat(run.deadLetters()).isEqualTo(1);
        assertThat(this.announced).extracting(BufferedDeadLetter::transactionId).containsExactly("tx-3");
        assertThat(this.reported).containsExactlyInAnyOrder("rewind-bank/transfers@3", "rewind-bank/transfers@5",
                "rewind-bank/accounts@1");
        assertThat(run.failedReferences()).isEmpty();
        assertThat(this.batches).allSatisfy(batch -> assertThat(batch.term()).isEqualTo(7));
        assertThat(this.batches).filteredOn(batch -> batch.schema().equals("transfers"))
                .extracting(batch -> batch.members().stream().map(LogApplier.Member::position).toList())
                .containsExactly(List.of(2L, 3L), List.of(4L, 5L));
        assertThat(this.metered).isEqualTo(3);
        assertThat(this.applier.applyAll().applied()).isZero();
    }

    @Test
    void aConflictEndsTheSchemasRunAndAFenceEndsTheWholeRun() {
        this.lastPositions.put("rewind-bank/transfers", 4L);
        this.stopAtSecondBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.CONFLICT, 3, "40P01: deadlock"));
        final BufferedBatchApplierUseCase.Run conflicted = this.applier.applyAll();
        assertThat(conflicted.conflicts()).isEqualTo(1);
        assertThat(conflicted.applied()).isEqualTo(2);
        assertThat(conflicted.fenced()).isFalse();

        this.batches.clear();
        this.applied.clear();
        this.lastPositions.put("rewind-bank/accounts", 4L);
        this.stopAtSecondBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.FENCED, 3, "term 8"));
        final BufferedBatchApplierUseCase.Run fenced = this.applier.applyAll();
        assertThat(fenced.fenced()).isTrue();
        assertThat(this.batches).hasSize(2);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void warnsOncePerPositionOfADatabasesRefusalAndAgainOnceItGotPastIt() {
        final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(
                BufferedBatchApplierUseCase.class.getName());
        final List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord entry) {
                logged.add(entry.getMessage());
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        try {
            this.lastPositions.put("rewind-bank/transfers", 4L);
            this.stopEveryBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.REFUSED, 1, "23505"));
            final BufferedBatchApplierUseCase.Run refused = this.applier.applyAll();
            this.applier.applyAll();
            assertThat(refused.conflicts()).isZero();
            assertThat(refusals(logged)).singleElement().asString().contains("position 1").contains("'23505'")
                    .contains("'transfers'").contains("removing a row written there by hand");

            this.stopEveryBatch = Optional.empty();
            this.applier.applyAll();
            this.lastPositions.put("rewind-bank/transfers", 6L);
            this.stopEveryBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.REFUSED, 5, "23505"));
            this.applier.applyAll();
            assertThat(refusals(logged)).hasSize(2);
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(true);
        }
    }

    private static List<String> refusals(final List<String> logged) {
        return logged.stream().filter(message -> message.startsWith("W-SGC-180:")).toList();
    }

    @Test
    void aReferenceThatCannotBeReachedIsSkippedAndOneWithoutAnApplyLoginAppliesNothing() {
        this.lastPositions.put("rewind-bank/transfers", 1L);
        this.lastPositions.put("archive/history", 1L);
        this.lastPositions.put("branch/transfers", 1L);
        this.unreachable.add("branch");

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(run.failedReferences()).containsExactly("branch");
        assertThat(run.applied()).isEqualTo(1);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void endsTheRegistrationOfASchemaTheApplyLoginCannotUseOnceItsLogIsApplied() {
        this.registrations.register("rewind-bank", "card_feed");
        this.registrations.register("rewind-bank", "transfers");
        this.registrations.register("rewind-bank", "ledger");
        this.lastPositions.put("rewind-bank/card_feed", 2L);
        this.applied.put("rewind-bank/card_feed", 2L);
        this.unusable.add("rewind-bank/card_feed");
        this.unusable.add("rewind-bank/ledger");

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(run.endedRegistrations()).isEqualTo(2);
        assertThat(this.registrations.ended()).containsExactly("rewind-bank/card_feed by gateway apply",
                "rewind-bank/ledger by gateway apply");
        assertThat(this.registrations.registered()).containsExactly(java.util.Map.entry("rewind-bank",
                java.util.Set.of("transfers")));
        assertThat(this.applier.applyAll().endedRegistrations()).isZero();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void keepsTheRegistrationWhenATransactionArrivesWhileTheDatabaseIsAskedAndAppliesItFirst() {
        this.registrations.register("rewind-bank", "card_feed");
        this.lastPositions.put("rewind-bank/card_feed", 2L);
        this.applied.put("rewind-bank/card_feed", 2L);
        this.unusable.add("rewind-bank/card_feed");
        this.whenAsked = () -> this.lastPositions.put("rewind-bank/card_feed", 3L);

        assertThat(this.applier.applyAll().endedRegistrations()).isZero();
        assertThat(this.registrations.ended()).isEmpty();

        final BufferedBatchApplierUseCase.Run next = this.applier.applyAll();
        assertThat(next.applied()).isEqualTo(1);
        assertThat(next.endedRegistrations()).isEqualTo(1);
    }

    @Test
    void endsNoRegistrationOfAReferenceThatCannotBeReachedOrHasNoApplyLogin() {
        this.registrations.register("branch", "card_feed");
        this.registrations.register("archive", "history");
        this.unusable.add("branch/card_feed");
        this.unusable.add("archive/history");
        this.unreachable.add("branch");

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(run.failedReferences()).containsExactly("branch");
        assertThat(run.endedRegistrations()).isZero();
        assertThat(this.registrations.ended()).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void asksWhetherTheRegisteredSchemasAreUsableOncePerIntervalAtMost() {
        final long[] now = { 0 };
        final BufferedBatchApplierUseCase throttled = new BufferedBatchApplierUseCase(
                new BufferedBatchApplierUseCase.Sources(this.log, reference -> Optional.of(session(reference)),
                        (reference, schema, done, duration) -> ++this.metered, this.announced::add,
                        this.registrations, Map::of),
                () -> 7, new BufferedApplyBatch.Limits(2, 100, 1_000_000), Duration.ofSeconds(5), () -> now[0]);
        this.registrations.register("rewind-bank", "card_feed");
        final int[] asked = { 0 };
        this.whenAsked = () -> ++asked[0];

        throttled.applyAll();
        now[0] = Duration.ofSeconds(4).toNanos();
        throttled.applyAll();
        assertThat(asked[0]).isEqualTo(1);

        now[0] = Duration.ofSeconds(5).toNanos();
        this.unusable.add("rewind-bank/card_feed");
        assertThat(throttled.applyAll().endedRegistrations()).isEqualTo(1);
        assertThat(asked[0]).isEqualTo(2);
    }

    @Test
    void aFencedRunEndsNoRegistration() {
        this.registrations.register("rewind-bank", "card_feed");
        this.unusable.add("rewind-bank/card_feed");
        this.lastPositions.put("rewind-bank/transfers", 4L);
        this.stopAtSecondBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.FENCED, 3, "term 8"));

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(run.fenced()).isTrue();
        assertThat(this.registrations.ended()).isEmpty();
    }
    private BufferedBatchApplierUseCase exclusiveApplier() {
        return new BufferedBatchApplierUseCase(new BufferedBatchApplierUseCase.Sources(this.log, reference -> {
            if (this.unreachable.contains(reference)) {
                throw new ProviderException("08001", "connection refused", null);
            }
            return Optional.of(session(reference));
        }, (reference, schema, done, duration) -> ++this.metered, this.announced::add, this.registrations,
                () -> Map.of("bank", List.of("rewind-bank", "rewind-bank-copy"))), () -> 7,
                new BufferedApplyBatch.Limits(2, 100, 1_000_000), Duration.ZERO, System::nanoTime);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void appliesTheLogOfAnExclusiveSchemaToEachOfItsDatabasesAndReportsOnceAllReachedIt() {
        this.lastPositions.put("rewind-bank/bank", 4L);

        final BufferedBatchApplierUseCase.Run run = exclusiveApplier().applyAll();

        assertThat(this.applied).containsEntry("rewind-bank/bank", 4L).containsEntry("rewind-bank-copy/bank", 4L);
        assertThat(run.applied()).isEqualTo(8);
        assertThat(this.reported).containsExactly("rewind-bank/bank@0", "rewind-bank/bank@4");
        assertThat(this.carried).containsExactly(List.of(1L, 2L, 3L, 4L), List.of());
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aFollowerDecidesByTheReferencesExclusionsAloneOnceTheOutcomesAreForgotten() {
        this.lastPositions.put("rewind-bank/bank", 4L);
        this.applied.put("rewind-bank/bank", 4L);
        this.groupApplied.put("rewind-bank/bank", 4L);
        this.excludedByReference.put(2L, "23505");

        exclusiveApplier().applyAll();

        assertThat(this.applied).containsEntry("rewind-bank-copy/bank", 4L);
        assertThat(this.batches.stream().flatMap(batch -> batch.members().stream()))
                .extracting(LogApplier.Member::position, member -> member.deadLetter().map(LogApplier.DeadLetter::sqlState))
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, Optional.empty()),
                        org.assertj.core.groups.Tuple.tuple(2L, Optional.of("23505")),
                        org.assertj.core.groups.Tuple.tuple(3L, Optional.empty()),
                        org.assertj.core.groups.Tuple.tuple(4L, Optional.empty()));
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void keepsTheLogForADatabaseThatWasDownAndStillAnswersFromTheReference() {
        this.lastPositions.put("rewind-bank/bank", 3L);
        this.unreachable.add("rewind-bank-copy");
        final BufferedBatchApplierUseCase exclusive = exclusiveApplier();

        final BufferedBatchApplierUseCase.Run down = exclusive.applyAll();

        assertThat(down.failedReferences()).containsExactly("rewind-bank-copy");
        assertThat(this.reported).containsExactly("rewind-bank/bank@0");
        assertThat(this.carried.getFirst()).containsExactly(1L, 2L, 3L);

        this.unreachable.clear();
        exclusive.applyAll();

        assertThat(this.applied).containsEntry("rewind-bank-copy/bank", 3L);
        assertThat(this.reported).last().isEqualTo("rewind-bank/bank@3");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void reportsTheLowestPositionOfTheDatabasesOfAnExclusiveSchema() {
        this.lastPositions.put("rewind-bank/bank", 4L);
        this.applied.put("rewind-bank/bank", 4L);
        for (long position = 1; position <= 4; ++position) {
            this.kept.add(new LogApplier.TransactionOutcome(position, "tx-" + position, Optional.empty(), List.of(1L),
                    Optional.empty()));
        }
        this.stopAtSecondBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.CONFLICT, 3, "40P01: deadlock"));

        exclusiveApplier().applyAll();

        assertThat(this.applied).containsEntry("rewind-bank-copy/bank", 2L);
        assertThat(this.reported).containsExactly("rewind-bank/bank@0", "rewind-bank/bank@2");
    }

    @Test
    void appliesALogOfAnotherReferenceOnlyToThatReference() {
        assertThat(BufferedBatchApplierUseCase.databasesOf(new LoggedAsynchronousWrites.SchemaLog("branch", "bank", 1),
                Map.of("bank", List.of("rewind-bank", "rewind-bank-copy")))).containsExactly("branch");
        assertThat(BufferedBatchApplierUseCase.databasesOf(new LoggedAsynchronousWrites.SchemaLog("rewind-bank",
                "bank", 1), Map.of("bank", List.of("rewind-bank", "rewind-bank-copy"))))
                .containsExactly("rewind-bank", "rewind-bank-copy");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aFollowerRepeatsTheReferencesDecisionWhateverTheDeadlineAndAnnouncesNoDeadLetter() {
        this.lastPositions.put("rewind-bank/bank", 3L);
        this.refusedAt.add("tx-2");
        this.deadlines.put("tx-3", java.time.Instant.now().plusSeconds(60));

        final BufferedBatchApplierUseCase.Run run = exclusiveApplier().applyAll();

        assertThat(this.followed).extracting(LogApplier.Member::position).containsExactly(1L, 2L, 3L);
        assertThat(this.followed).extracting(member -> member.deadLetter().map(LogApplier.DeadLetter::sqlState))
                .containsExactly(Optional.empty(), Optional.of("23505"), Optional.empty());
        assertThat(this.announced).extracting(BufferedDeadLetter::reference).containsExactly("rewind-bank");
        assertThat(run.deadLetters()).isOne();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aFollowerWaitsForTheReferenceWhileItsOutcomesAreNotKnown() {
        this.lastPositions.put("rewind-bank/bank", 2L);
        this.unreachable.add("rewind-bank");

        exclusiveApplier().applyAll();

        assertThat(this.followed).isEmpty();
        assertThat(this.applied).doesNotContainKey("rewind-bank-copy/bank");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aDiscardedTransactionWhoseClientWaitedForItsOutcomeIsNoDeadLetter() {
        this.lastPositions.put("rewind-bank/transfers", 2L);
        this.refusedAt.add("tx-1");
        this.refusedAt.add("tx-2");
        this.answered.add("tx-1");

        final BufferedBatchApplierUseCase.Run run = this.applier.applyAll();

        assertThat(this.announced).extracting(BufferedDeadLetter::transactionId).containsExactly("tx-2");
        assertThat(run.deadLetters()).isOne();
    }

    @Test
    void appliesTheTransactionsUpToTheFirstWhoseOutcomeIsNotKnown() {
        final List<LoggedAsynchronousWrites.Logged> logged = List.of(
                new LoggedAsynchronousWrites.Logged(1, "tx-1", Optional.empty(), "bank", List.of()),
                new LoggedAsynchronousWrites.Logged(2, "tx-2", Optional.empty(), "bank", List.of()),
                new LoggedAsynchronousWrites.Logged(3, "tx-3", Optional.empty(), "bank", List.of()));
        final Map<Long, LogApplier.TransactionOutcome> decided = Map.of(1L, new LogApplier.TransactionOutcome(1, "tx-1",
                Optional.empty(), List.of(1L), Optional.empty()), 3L, new LogApplier.TransactionOutcome(3, "tx-3",
                        Optional.empty(), List.of(1L), Optional.empty()));
        assertThat(BufferedBatchApplierUseCase.decidedPrefix(logged, decided))
                .extracting(LoggedAsynchronousWrites.Logged::position).containsExactly(1L);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void keepsOneSessionForTheLeadersTermAndCommitsEachLaterWriteOnceWithoutReadingThePositionAgainWithinTheRegistrationCheckInterval() {
        this.clockStandsStill = true;
        for (long last = 1; last <= 3; ++last) {
            this.lastPositions.put("rewind-bank/transfers", last);
            this.applier.applyAll();
        }

        assertThat(this.opened).isEqualTo(1);
        assertThat(this.positionReads).isEqualTo(1);
        assertThat(this.batches).hasSize(3).allSatisfy(batch -> assertThat(batch.members()).hasSize(1));
        assertThat(this.closed).isZero();
        assertThat(this.applied).containsEntry("rewind-bank/transfers", 3L);
    }

    // [utest -> dsn~transaction-log-in-object-storage~1]
    @Test
    void readsThePositionAgainAtEachRegistrationCheckSoARestoredDatabaseReplaysFromItsRestoredPosition() {
        this.lastPositions.put("rewind-bank/transfers", 3L);
        this.applier.applyAll();
        assertThat(this.applied).containsEntry("rewind-bank/transfers", 3L);
        final int batchesBefore = this.batches.size();

        this.applied.put("rewind-bank/transfers", 1L);
        this.applier.applyAll();
        this.applier.applyAll();

        assertThat(this.opened).isEqualTo(1);
        assertThat(this.batches.subList(batchesBefore, this.batches.size())).flatExtracting(LogApplier.Batch::members)
                .extracting(LogApplier.Member::position).containsExactly(2L, 3L);
        assertThat(this.applied).containsEntry("rewind-bank/transfers", 3L);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void opensANewSessionAndReadsThePositionAgainOnceAnotherTermBegins() {
        this.lastPositions.put("rewind-bank/transfers", 1L);
        this.applier.applyAll();
        this.leaderTerm = 8;
        this.lastPositions.put("rewind-bank/transfers", 2L);

        this.applier.applyAll();

        assertThat(this.opened).isEqualTo(2);
        assertThat(this.positionReads).isEqualTo(2);
        assertThat(this.closed).isEqualTo(1);
        assertThat(this.batches.getLast().term()).isEqualTo(8);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void closesTheSessionOfAFailedRunAndReadsThePositionAgainInTheNextRun() {
        this.clockStandsStill = true;
        this.lastPositions.put("rewind-bank/transfers", 1L);
        this.applier.applyAll();
        this.lastPositions.put("rewind-bank/transfers", 2L);
        this.failNextApply = true;

        final BufferedBatchApplierUseCase.Run failed = this.applier.applyAll();
        this.applier.applyAll();

        assertThat(failed.failedReferences()).containsExactly("rewind-bank");
        assertThat(this.opened).isEqualTo(2);
        assertThat(this.positionReads).isEqualTo(2);
        assertThat(this.closed).isEqualTo(1);
        assertThat(this.applied).containsEntry("rewind-bank/transfers", 2L);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void closesTheSessionOfAFencedRunAndEverySessionItHoldsWhenItCloses() {
        this.lastPositions.put("rewind-bank/transfers", 5L);
        this.stopAtSecondBatch = Optional.of(new LogApplier.Stop(LogApplier.StopKind.FENCED, 2, "fenced"));
        this.applier.applyAll();
        final int closedByTheFence = this.closed;
        this.stopAtSecondBatch = Optional.empty();
        this.applier.applyAll();

        this.applier.close();

        assertThat(closedByTheFence).isEqualTo(1);
        assertThat(this.opened).isEqualTo(2);
        assertThat(this.closed).isEqualTo(2);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void givesAWriteInTimeItsDeadlineSoTheDatabaseKeepsItAsADeadLetterIfItsTurnComesLater() {
        this.lastPositions.put("rewind-bank/transfers", 2L);
        final java.time.Instant deadline = java.time.Instant.now().plusSeconds(60);
        this.deadlines.put("tx-1", deadline);

        this.applier.applyAll();

        assertThat(this.batches.getFirst().members()).extracting(LogApplier.Member::expiry).satisfiesExactly(
                inTime -> assertThat(inTime).hasValueSatisfying(expiry -> {
                    assertThat(expiry.deadline()).isEqualTo(deadline);
                    assertThat(expiry.deadLetter().sqlState()).isEqualTo("57014");
                    assertThat(expiry.deadLetter().message()).startsWith("W-SGC-139").contains("tx-1");
                }), withoutDeadline -> assertThat(withoutDeadline).isEmpty());
    }
}
