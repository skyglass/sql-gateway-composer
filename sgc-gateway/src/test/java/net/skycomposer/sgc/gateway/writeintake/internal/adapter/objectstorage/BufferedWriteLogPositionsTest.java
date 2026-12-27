package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage.IntakeBatchTest.transaction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;

class BufferedWriteLogPositionsTest {
    private static byte[] batch(final String objectKey, final IntakeBatch.Logged... transactions) {
        return new IntakeBatch(objectKey, List.of(transactions)).metadata();
    }

    private static IntakeBatch.Logged logged(final String id, final String schema, final String key) {
        return new IntakeBatch.Logged(id, transaction(schema, key));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void givesEachTransactionTheNextPositionOfItsSchemasLogInCommitOrder() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null), logged("t-2", "cards", null),
                logged("t-3", "transfers", null)));
        positions.apply(2, batch("intake/gw-2/1/1", logged("t-4", "transfers", null)));

        assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(3);
        assertThat(positions.lastPosition("rewind-bank", "cards")).isEqualTo(1);
        assertThat(positions.lastPosition("rewind-bank", "archive")).isZero();
        assertThat(positions.committedAfter("rewind-bank", "transfers", 0, 10)).containsExactly(
                new BufferedWriteLogPositions.Committed(1, "t-1", "intake/gw-1/1/1", 0),
                new BufferedWriteLogPositions.Committed(2, "t-3", "intake/gw-1/1/1", 2),
                new BufferedWriteLogPositions.Committed(3, "t-4", "intake/gw-2/1/1", 0));
        assertThat(positions.committedAfter("rewind-bank", "transfers", 1, 1)).extracting("transactionId")
                .containsExactly("t-3");
        assertThat(positions.committedAfter("rewind-bank", "archive", 0, 10)).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersAResendOfALoggedKeyWithTheFirstTransactionAndLogsNothing() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final CompletableFuture<List<BufferAcceptance>> first = positions.awaiting("intake/gw-1/1/1");
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-4711"),
                logged("t-2", "transfers", "pay-4711")));
        final CompletableFuture<List<BufferAcceptance>> later = positions.awaiting("intake/gw-2/1/1");
        positions.apply(2, batch("intake/gw-2/1/1", logged("t-3", "transfers", "pay-4711"),
                logged("t-4", "cards", "pay-4711")));

        assertThat(first.join()).containsExactly(new BufferAcceptance("t-1", false, 1),
                new BufferAcceptance("t-1", true, 1));
        assertThat(later.join()).containsExactly(new BufferAcceptance("t-1", true, 1),
                new BufferAcceptance("t-4", false, 1));
        assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(1);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void refusesAnotherTransactionUnderALoggedKeyOnEveryPeerInCommitOrderAndLogsNothing() {
        final IntakeBatch.Logged other = new IntakeBatch.Logged("t-2", new AsynchronousTransaction("rewind-bank",
                "transfers", List.of(new AsynchronousTransaction.Write("DELETE FROM transfer WHERE id = 2")),
                Optional.of("pay-4711"), "transfers, public", "teller"));
        final List<List<BufferAcceptance>> peers = new ArrayList<>();
        for (int peer = 0; peer < 2; ++peer) {
            final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
            final CompletableFuture<List<BufferAcceptance>> first = positions.awaiting("intake/gw-1/1/1");
            positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-4711")));
            final CompletableFuture<List<BufferAcceptance>> second = positions.awaiting("intake/gw-2/1/1");
            positions.apply(2, batch("intake/gw-2/1/1", other));
            assertThat(first.join()).containsExactly(new BufferAcceptance("t-1", false, 1));
            assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(1);
            peers.add(second.join());
        }
        assertThat(peers.getFirst()).singleElement().satisfies(refused -> {
            assertThat(refused.resend()).isTrue();
            assertThat(refused.refusal()).hasValueSatisfying(refusal -> {
                assertThat(refusal.sqlState()).isEqualTo("22023");
                assertThat(refusal.message()).startsWith("E-SGC-131:").contains("'pay-4711'").doesNotContain("t-1");
            });
        });
        assertThat(peers.get(1)).isEqualTo(peers.getFirst());
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersAKeyOfASnapshotWithoutDigestsAsAResendAndKeepsTheDigestsOfANewSnapshot() {
        final byte[] older = IntakeBatch.write(out -> {
            out.writeInt(3);
            out.writeInt(0);
            out.writeInt(1);
            IntakeBatch.writeText(out, "rewind-bank");
            IntakeBatch.writeText(out, "transfers");
            IntakeBatch.writeText(out, "pay-4711");
            IntakeBatch.writeText(out, "t-0");
            out.writeInt(0);
            out.writeLong(0);
            out.writeInt(0);
        });
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(older);
        final CompletableFuture<List<BufferAcceptance>> resend = restored.awaiting("intake/gw-1/1/1");
        restored.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-4711")));
        assertThat(resend.join()).containsExactly(new BufferAcceptance("t-0", true, 0));

        final BufferedWriteLogPositions leader = new BufferedWriteLogPositions();
        leader.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-4712")));
        final BufferedWriteLogPositions copy = new BufferedWriteLogPositions();
        copy.restore(leader.snapshot());
        final CompletableFuture<List<BufferAcceptance>> refused = copy.awaiting("intake/gw-2/1/1");
        copy.apply(2, batch("intake/gw-2/1/1", new IntakeBatch.Logged("t-2", new AsynchronousTransaction(
                "rewind-bank", "transfers", List.of(new AsynchronousTransaction.Write("DELETE FROM transfer")),
                Optional.of("pay-4712"), "transfers, public", "teller"))));
        assertThat(refused.join()).singleElement().satisfies(answer -> assertThat(answer.refusal()).isPresent());
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void recordsEachOutcomeOnceOnEveryPeerWhateverEntryCarriesItAndKeepsItInTheSnapshot() {
        final byte[] first = BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 2, 10, List.of(
                new LogApplier.TransactionOutcome(1L, "t-1", Optional.of("pay-1L"), List.of(1L), Optional.empty()), new LogApplier.TransactionOutcome(2L, "t-2", Optional.of("pay-2L"), List.of(1L, 0L), Optional.empty())));
        final byte[] second = BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 3, 20, List.of(
                new LogApplier.TransactionOutcome(2L, "t-2", Optional.of("pay-2L"), List.of(1L, 0L), Optional.empty()), new LogApplier.TransactionOutcome(3L, "t-3", Optional.of("pay-3L"), List.of(0L), Optional.empty())));
        final List<List<LogApplier.TransactionOutcome>> peers = new ArrayList<>();
        for (final List<byte[]> order : List.of(List.of(first, second), List.of(second, first, second))) {
            final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
            final BufferedWriteAppliedPositions applied = new BufferedWriteAppliedPositions(positions);
            long index = 0;
            for (final byte[] entry : order) {
                applied.apply(++index, entry);
            }
            assertThat(positions.appliedPosition("rewind-bank", "transfers")).isEqualTo(3);
            final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
            restored.restore(positions.snapshot());
            assertThat(restored.outcomes("rewind-bank", "transfers")).isEqualTo(
                    positions.outcomes("rewind-bank", "transfers"));
            peers.add(positions.outcomes("rewind-bank", "transfers"));
        }
        assertThat(peers.getFirst()).extracting(LogApplier.TransactionOutcome::transactionId)
                .containsExactly("t-1", "t-2", "t-3");
        assertThat(peers.getFirst().get(1).rowCounts()).containsExactly(1L, 0L);
        assertThat(peers.get(1)).isEqualTo(peers.getFirst());
        assertThat(new BufferedWriteLogPositions().outcomes("rewind-bank", "transfers")).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void keepsTheReferencesExclusionsBeyondTheKeptOutcomesAndInItsSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.applied("rewind-bank", "transfers", 1, 0, List.of(new LogApplier.TransactionOutcome(1, "t-1",
                Optional.empty(), List.of(), Optional.of("23505"))));
        final List<LogApplier.TransactionOutcome> later = new ArrayList<>();
        for (long position = 2; position <= LoggedAsynchronousWrites.KEPT_OUTCOMES + 1; ++position) {
            later.add(new LogApplier.TransactionOutcome(position, "t-" + position, Optional.empty(), List.of(1L),
                    Optional.empty()));
        }
        positions.applied("rewind-bank", "transfers", later.size() + 1, 0, later);
        assertThat(positions.outcome("rewind-bank", "transfers", 1)).isEmpty();
        assertThat(positions.exclusions("rewind-bank", "transfers")).containsExactly(java.util.Map.entry(1L, "23505"));

        final BufferedWriteLogPositions restarted = new BufferedWriteLogPositions();
        restarted.restore(positions.snapshot());
        assertThat(restarted.exclusions("rewind-bank", "transfers")).containsExactly(java.util.Map.entry(1L, "23505"));
        assertThat(restarted.exclusions("rewind-bank", "accounts")).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void forgetsAnExclusionOnlyOnceEveryDatabaseAppliedPastIt() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.applied("rewind-bank", "transfers", 2, 0, List.of(
                new LogApplier.TransactionOutcome(1, "t-1", Optional.empty(), List.of(), Optional.of("23505")),
                new LogApplier.TransactionOutcome(2, "t-2", Optional.empty(), List.of(), Optional.of("23505"))));
        final BufferedWriteForgottenExclusions forgetting = new BufferedWriteForgottenExclusions(positions);
        assertThat(forgetting.kind()).isEqualTo(BufferedWriteLogPositions.FORGOTTEN_KIND);

        forgetting.apply(7, BufferedWriteForgottenExclusions.entry("rewind-bank", "transfers", List.of(1L, 3L)));
        assertThat(positions.exclusions("rewind-bank", "transfers")).containsOnlyKeys(2L);
        positions.forgotten("rewind-bank", "transfers", List.of(2L));
        assertThat(positions.exclusions("rewind-bank", "transfers")).isEmpty();
        positions.forgotten("rewind-bank", "accounts", List.of(1L));
        assertThat(forgetting.snapshot()).isEmpty();
        forgetting.restore(new byte[0]);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void keepsTheOutcomesOfTheLastTransactionsOnlyAndReadsAnEntryWithoutOutcomes() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final List<LogApplier.TransactionOutcome> outcomes = new ArrayList<>();
        for (long position = 1; position <= LoggedAsynchronousWrites.KEPT_OUTCOMES + 1; ++position) {
            outcomes.add(new LogApplier.TransactionOutcome(position, "t-" + position, Optional.empty(), List.of(1L),
                    Optional.empty()));
        }
        positions.applied("rewind-bank", "transfers", outcomes.size(), 0, outcomes);
        final List<LogApplier.TransactionOutcome> kept = positions.outcomes("rewind-bank", "transfers");
        assertThat(kept).hasSize(LoggedAsynchronousWrites.KEPT_OUTCOMES);
        assertThat(kept.getFirst().position()).isEqualTo(2);

        final BufferedWriteLogPositions older = new BufferedWriteLogPositions();
        new BufferedWriteAppliedPositions(older).apply(1, IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, "rewind-bank");
            IntakeBatch.writeText(out, "transfers");
            out.writeLong(4);
            out.writeLong(10);
        }));
        assertThat(older.appliedPosition("rewind-bank", "transfers")).isEqualTo(4);
        assertThat(older.outcomes("rewind-bank", "transfers")).isEmpty();
        assertThatThrownBy(() -> new BufferedWriteAppliedPositions(older).apply(2, IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, "rewind-bank");
            IntakeBatch.writeText(out, "transfers");
            out.writeLong(5);
            out.writeLong(10);
            out.writeInt(1);
            out.writeLong(5);
            IntakeBatch.writeText(out, "t-5");
            IntakeBatch.writeOptional(out, null);
            out.writeInt(1_000);
        }))).hasMessageContaining("E-SGC-103");
    }

    // [utest -> dsn~wake-the-apply-by-an-in-memory-commit-signal~1]
    @Test
    void signalsEachSchemaWhoseLogGrewOnceABatchIsCommitted() {
        final List<String> signals = new java.util.ArrayList<>();
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions(
                (reference, schema) -> signals.add(reference + "/" + schema));
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-1"), logged("t-2", "cards", null),
                logged("t-3", "transfers", null)));
        positions.apply(2, batch("intake/gw-1/1/2", logged("t-4", "transfers", "pay-1")));
        assertThat(signals).containsExactly("rewind-bank/transfers", "rewind-bank/cards");
    }

    @Test
    void forgetsABatchNobodyWaitsFor() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final CompletableFuture<List<BufferAcceptance>> waiting = positions.awaiting("intake/gw-1/1/1");
        positions.forget("intake/gw-1/1/1");
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null)));
        assertThat(waiting).isNotDone();
    }

    @Test
    void restoresItsPositionsCommittedTransactionsAndKeysFromItsSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-1"), logged("t-2", "cards", null)));
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());

        assertThat(restored.committedAfter("rewind-bank", "transfers", 0, 10))
                .isEqualTo(positions.committedAfter("rewind-bank", "transfers", 0, 10));
        final CompletableFuture<List<BufferAcceptance>> resend = restored.awaiting("intake/gw-1/1/2");
        restored.apply(2, batch("intake/gw-1/1/2", logged("t-3", "transfers", "pay-1"), logged("t-4", "cards", null)));
        assertThat(resend.join()).containsExactly(new BufferAcceptance("t-1", true, 1),
                new BufferAcceptance("t-4", false, 2));
        assertThat(restored.lastPosition("rewind-bank", "cards")).isEqualTo(2);

        restored.restore(new byte[0]);
        assertThat(restored.lastPosition("rewind-bank", "cards")).isZero();
        assertThatThrownBy(() -> restored.restore(new byte[] { 0, 0, 0, 7 })).hasMessageContaining("E-SGC-103");
    }

    @Test
    void knowsEachSchemasBacklogFromTheAppliedPositionsAndReadsASnapshotWithoutThem() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null), logged("t-2", "transfers", null)));
        final BufferedWriteAppliedPositions applied = new BufferedWriteAppliedPositions(positions);
        assertThat(applied.kind()).isEqualTo("buffered-write-applied");
        applied.apply(2, BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 1, 0, List.of()));
        assertThat(positions.backlog("rewind-bank", "transfers")).isEqualTo(1);
        assertThat(positions.backlog("rewind-bank", "cards")).isZero();
        assertThat(applied.snapshot()).isEmpty();
        applied.restore(new byte[0]);
        assertThat(positions.backlog("rewind-bank", "transfers")).isEqualTo(1);

        positions.restore(IntakeBatch.write(out -> {
            out.writeInt(1);
            out.writeInt(0);
            out.writeInt(0);
        }));
        assertThat(positions.backlog("rewind-bank", "transfers")).isZero();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void releasesABatchOnceEveryOneOfItsTransactionsIsAppliedAndKeepsTheReleasedInItsSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-1"), logged("t-2", "cards", null)));
        positions.apply(2, batch("intake/gw-1/1/2", logged("t-3", "transfers", null)));
        positions.apply(3, batch("intake/gw-1/1/3", logged("t-4", "transfers", "pay-1")));
        assertThat(positions.releasedUpTo(Long.MAX_VALUE)).containsExactly("intake/gw-1/1/3");

        positions.applied("rewind-bank", "transfers", 2, 1_000);
        assertThat(positions.committedAfter("rewind-bank", "transfers", 0, 10)).isEmpty();
        assertThat(positions.releasedUpTo(Long.MAX_VALUE)).containsExactly("intake/gw-1/1/3", "intake/gw-1/1/2");
        assertThat(positions.known("intake/gw-1/1/1")).isTrue();
        positions.applied("rewind-bank", "cards", 1, 500);
        assertThat(positions.releasedUpTo(999)).containsExactly("intake/gw-1/1/3");
        assertThat(positions.releasedUpTo(1_000)).containsExactly("intake/gw-1/1/3", "intake/gw-1/1/2",
                "intake/gw-1/1/1");

        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.releasedUpTo(1_000)).containsExactly("intake/gw-1/1/3", "intake/gw-1/1/2",
                "intake/gw-1/1/1");
        restored.removed("intake/gw-1/1/2");
        assertThat(restored.known("intake/gw-1/1/2")).isFalse();
        assertThat(restored.known("intake/gw-9/1/1")).isFalse();
    }

    @Test
    void releasesTheBatchesOfASnapshotWithoutReleasesOnceTheyAreApplied() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null)));
        final byte[] current = positions.snapshot();
        // the same state in format 2, which had no releases
        // the transactions of format 6: their count, then t-1's reference, schema, position, ID, no key, and role;
        // the producer sessions of format 7: their count; the acceptance times of format 8: the last, and their count;
        // the ended log identities of format 9: their count; the checksums and halts of format 10: their counts; and
        // the reference's exclusions of format 11: their count; the exclusive logs and compacted ranges of format 12:
        // their counts
        final int transactions = Long.BYTES + Integer.BYTES + Integer.BYTES + Integer.BYTES + Integer.BYTES + "rewind-bank".length() + Integer.BYTES
                + "transfers".length() + Long.BYTES + Integer.BYTES + "t-1".length() + 1 + 1 + Integer.BYTES
                + "teller".length();
        final byte[] formatTwo = java.util.Arrays.copyOf(current,
                current.length - transactions - Long.BYTES - 8 * Integer.BYTES);
        formatTwo[3] = 2;
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(formatTwo);
        assertThat(restored.known("intake/gw-1/1/1")).isTrue();
        restored.applied("rewind-bank", "transfers", 1, 0);
        assertThat(restored.releasedUpTo(0)).containsExactly("intake/gw-1/1/1");
    }

    @Test
    void readsASnapshotOfFormatElevenWithoutExclusiveLogsOrCompactedRanges() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null)));
        final byte[] current = positions.snapshot();
        // format 11 ends before the counts of the exclusive logs and the compacted ranges of format 12
        final byte[] formatEleven = java.util.Arrays.copyOf(current, current.length - 2 * Integer.BYTES);
        formatEleven[3] = 11;
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(formatEleven);
        assertThat(restored.known("intake/gw-1/1/1")).isTrue();
        assertThat(restored.exclusiveLogs()).isEmpty();
        restored.applied("rewind-bank", "transfers", 1, 0);
        assertThat(restored.releasedUpTo(0)).containsExactly("intake/gw-1/1/1");
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void aRedeliveredAppliedPositionOrRemovalChangesNothing() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", null), logged("t-2", "transfers", null)));
        final BufferedWriteAppliedPositions applied = new BufferedWriteAppliedPositions(positions);
        final byte[] entry = BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 2, 1_000, List.of());
        applied.apply(2, entry);
        final byte[] once = positions.snapshot();
        applied.apply(2, entry);
        assertThat(positions.snapshot()).isEqualTo(once);
        // an older position only moves the clock on, which dates later releases
        applied.apply(3, BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 1, 2_000, List.of()));
        assertThat(positions.backlog("rewind-bank", "transfers")).isZero();
        assertThat(positions.releasedUpTo(1_000)).containsExactly("intake/gw-1/1/1");

        positions.removed("intake/gw-1/1/1");
        positions.removed("intake/gw-1/1/1");
        assertThat(positions.known("intake/gw-1/1/1")).isFalse();
        assertThat(positions.releasedUpTo(Long.MAX_VALUE)).isEmpty();
    }

    @Test
    void remembersOnlyTheNewestKeys() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        for (int number = 0; number <= BufferedWriteLogPositions.REMEMBERED_KEYS; ++number) {
            positions.apply(number, batch("intake/gw-1/1/" + number, logged("t-" + number, "transfers", "k-" + number)));
        }
        final CompletableFuture<List<BufferAcceptance>> oldest = positions.awaiting("intake/gw-1/2/1");
        positions.apply(BufferedWriteLogPositions.REMEMBERED_KEYS + 1L,
                batch("intake/gw-1/2/1", logged("t-again", "transfers", "k-0"), logged("t-new", "transfers", "k-2")));
        assertThat(oldest.join()).containsExactly(
                new BufferAcceptance("t-again", false, BufferedWriteLogPositions.REMEMBERED_KEYS + 2L),
                new BufferAcceptance("t-2", true, BufferedWriteLogPositions.REMEMBERED_KEYS + 2L));
        assertThat(positions.known("rewind-bank", "t-0")).isEmpty();
        assertThat(positions.known("rewind-bank", "t-again")).hasSize(1);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void remembersEveryNewTransactionWithItsKeyAndRoleAndFindsItByItsIdOrKeyOnItsReferenceOnly() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", logged("t-1", "transfers", "pay-1"),
                logged("t-2", "transfers", null), logged("t-3", "accounts", "pay-1")));
        positions.apply(2, batch("intake/gw-1/1/2", logged("t-again", "transfers", "pay-1")));
        assertThat(positions.known("rewind-bank", "t-2")).containsExactly(new KnownTransaction("rewind-bank",
                "transfers", 2, "t-2", Optional.empty(), Optional.of("teller")));
        assertThat(positions.known("rewind-bank", "pay-1")).extracting(KnownTransaction::transactionId)
                .containsExactly("t-3", "t-1");
        assertThat(positions.known("rewind-bank", "t-again")).isEmpty();
        assertThat(positions.known("another-reference", "t-1")).isEmpty();
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.known("rewind-bank", "pay-1")).isEqualTo(positions.known("rewind-bank", "pay-1"));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void findsWhatTheApplyRecordedOfATransactionByItsPosition() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.applied("rewind-bank", "transfers", 2, 10, List.of(
                new LogApplier.TransactionOutcome(1L, "t-1", Optional.empty(), List.of(1L, 0L), Optional.empty()),
                new LogApplier.TransactionOutcome(2L, "t-2", Optional.empty(), List.of(), Optional.of("23505"))));
        assertThat(positions.outcome("rewind-bank", "transfers", 1))
                .contains(new RecordedOutcome(List.of(1L, 0L), Optional.empty()));
        assertThat(positions.outcome("rewind-bank", "transfers", 2))
                .contains(new RecordedOutcome(List.of(), Optional.of("23505")));
        assertThat(positions.outcome("rewind-bank", "transfers", 3)).isEmpty();
    }

    // [utest -> dsn~synchronous-transaction-applied-alone~1]
    @Test
    void wakesAWaitForTheAppliedPositionOnceTheGroupsAppliedEntryReachesIt() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final BufferedWriteAppliedPositions fromTheApplier = new BufferedWriteAppliedPositions(positions);
        final java.util.concurrent.CompletableFuture<Void> second = positions.appliedUpTo("rewind-bank", "transfers", 2);
        final java.util.concurrent.CompletableFuture<Void> third = positions.appliedUpTo("rewind-bank", "transfers", 3);
        fromTheApplier.apply(1, BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 1, 10, List.of()));
        assertThat(second).isNotDone();
        fromTheApplier.apply(2, BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 2, 20, List.of()));
        assertThat(second).isCompleted();
        assertThat(third).isNotDone();
        assertThat(positions.appliedUpTo("rewind-bank", "transfers", 2)).isCompleted();
        assertThat(positions.appliedUpTo("rewind-bank", "audit", 1)).isNotDone();
    }

    @Test
    void forgetsAWaitItsCallerCancelled() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final java.util.concurrent.CompletableFuture<Void> cancelled = positions.appliedUpTo("rewind-bank", "transfers",
                2);
        final java.util.concurrent.CompletableFuture<Void> kept = positions.appliedUpTo("rewind-bank", "transfers", 2);
        cancelled.cancel(false);
        positions.applied("rewind-bank", "transfers", 2, 0);
        assertThat(kept).isCompleted();
        final java.util.concurrent.CompletableFuture<Void> alone = positions.appliedUpTo("rewind-bank", "audit", 1);
        alone.cancel(false);
        positions.applied("rewind-bank", "audit", 1, 0);
        assertThat(alone).isCancelled();
    }

    @Test
    void wakesAWaitWhoseAppliedPositionArrivesWithASnapshot() {
        final BufferedWriteLogPositions applied = new BufferedWriteLogPositions();
        applied.applied("rewind-bank", "transfers", 4, 0);
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final java.util.concurrent.CompletableFuture<Void> waiting = positions.appliedUpTo("rewind-bank", "transfers",
                3);
        positions.restore(applied.snapshot());
        assertThat(waiting).isCompleted();
    }

    @Test
    void acceptsATransactionWithItsPositionAndAResendWithTheLogsLastPosition() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final var first = positions.awaiting("o-1");
        positions.apply(1, batch("o-1", logged("t-1", "transfers", "pay-1"), logged("t-2", "transfers", null)));
        assertThat(first.join()).extracting(BufferAcceptance::position).containsExactly(1L, 2L);
        final var resend = positions.awaiting("o-2");
        positions.apply(2, batch("o-2", logged("t-3", "transfers", "pay-1")));
        assertThat(resend.join()).containsExactly(new BufferAcceptance("t-1", true, 2));
    }

    private static IntakeBatch.Logged produced(final String id, final String key, final long epoch,
            final long sequence) {
        final AsynchronousTransaction plain = transaction("transfers", key);
        return new IntakeBatch.Logged(id, new AsynchronousTransaction(plain.reference(), plain.schema(), plain.writes(),
                plain.idempotencyKey(), plain.searchPath(), plain.role(),
                Optional.of(new net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark("feed", epoch, sequence)),
                Optional.empty()));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void takesAProducersWritesOnlyInSequenceAndKeepsItsSessionInTheSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions((reference, schema) -> {
            // nobody listens
        }, 2);
        final CompletableFuture<List<BufferAcceptance>> first = positions.awaiting("intake/gw-1/1/1");
        positions.apply(1, batch("intake/gw-1/1/1", produced("t-1", "feed-1", 1, 1), produced("t-2", "feed-3", 1, 3),
                produced("t-3", "feed-1", 1, 1), produced("t-4", "feed-2", 1, 2)));

        assertThat(first.join()).extracting(BufferAcceptance::transactionId, BufferAcceptance::resend)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("t-1", false),
                        org.assertj.core.groups.Tuple.tuple("t-2", true), org.assertj.core.groups.Tuple.tuple("t-1", true),
                        org.assertj.core.groups.Tuple.tuple("t-4", false));
        assertThat(first.join().get(1).refusal()).hasValueSatisfying(refusal -> assertThat(refusal.message())
                .startsWith("E-SGC-135"));
        assertThat(positions.lastPosition("rewind-bank", "transfers")).isEqualTo(2);

        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions((reference, schema) -> {
            // nobody listens
        }, 2);
        restored.restore(positions.snapshot());
        final CompletableFuture<List<BufferAcceptance>> full = restored.awaiting("intake/gw-1/1/2");
        restored.apply(2, batch("intake/gw-1/1/2", produced("t-5", "feed-3b", 1, 3)));
        assertThat(full.join().getFirst().refusal()).hasValueSatisfying(refusal -> assertThat(refusal.message())
                .startsWith("E-SGC-138"));

        restored.applied("rewind-bank", "transfers", 1, 0);
        final CompletableFuture<List<BufferAcceptance>> freed = restored.awaiting("intake/gw-1/1/3");
        restored.apply(3, batch("intake/gw-1/1/3", produced("t-6", "feed-3c", 1, 3)));
        assertThat(freed.join().getFirst()).isEqualTo(new BufferAcceptance("t-6", false, 3));
    }

    private static BufferedWriteLogPositions peer() {
        return new BufferedWriteLogPositions((reference, schema) -> {
            // nobody listens
        }, 2);
    }

    private static List<byte[]> producerEntries() {
        // two instances took a producer's writes; the instance group committed them in this order
        return List.of(batch("intake/gw-1/1/1", produced("t-1", "feed-1", 1, 1)),
                batch("intake/gw-2/1/1", produced("t-2", "feed-2", 1, 2)),
                batch("intake/gw-1/1/2", produced("t-3", "feed-3", 1, 3)),
                BufferedWriteAppliedPositions.entry("rewind-bank", "transfers", 1, 1_000, List.of()),
                batch("intake/gw-2/1/2", produced("t-4", "feed-4", 1, 3)));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void everyPeerCountsAProducersWritesInFlightForTheWholeGroupAndDecidesAlike() {
        final List<List<BufferAcceptance>> decided = new ArrayList<>();
        final List<byte[]> snapshots = new ArrayList<>();
        for (int peer = 0; peer < 2; ++peer) {
            final BufferedWriteLogPositions positions = peer();
            final BufferedWriteAppliedPositions applied = new BufferedWriteAppliedPositions(positions);
            final List<BufferAcceptance> acceptances = new ArrayList<>();
            long index = 0;
            for (final byte[] entry : producerEntries()) {
                ++index;
                if (index == 4) {
                    applied.apply(index, entry);
                } else {
                    final String objectKey = IntakeBatch.readMetadata(entry).objectKey();
                    final CompletableFuture<List<BufferAcceptance>> answer = positions.awaiting(objectKey);
                    positions.apply(index, entry);
                    acceptances.addAll(answer.join());
                }
            }
            decided.add(acceptances);
            snapshots.add(positions.snapshot());
        }
        // the third write is refused by the limit of 2, whichever instance took the two before it
        assertThat(decided.getFirst().get(2).refusal()).hasValueSatisfying(refusal -> assertThat(refusal.message())
                .startsWith("E-SGC-138"));
        // the applied position freed one, so the fourth write takes the place of the refused third
        assertThat(decided.getFirst().get(3)).isEqualTo(new BufferAcceptance("t-4", false, 3));
        assertThat(decided.get(1)).isEqualTo(decided.getFirst());
        assertThat(snapshots.get(1)).isEqualTo(snapshots.getFirst());
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void replaysTheProducerSessionsOfAnyEarlierEntryFromTheCommittedEntries() {
        final BufferedWriteLogPositions live = peer();
        final List<byte[]> asOf = new ArrayList<>();
        long index = 0;
        for (final byte[] entry : producerEntries()) {
            ++index;
            if (index == 4) {
                new BufferedWriteAppliedPositions(live).apply(index, entry);
            } else {
                live.apply(index, entry);
            }
            asOf.add(live.snapshot());
        }
        // travel back to the second entry: a peer that replays the first two entries is in that state
        final BufferedWriteLogPositions replayed = peer();
        replayed.apply(1, producerEntries().get(0));
        replayed.apply(2, producerEntries().get(1));
        assertThat(replayed.snapshot()).isEqualTo(asOf.get(1));
        // and a peer that restores that state and replays the rest reaches the live state
        final BufferedWriteLogPositions restored = peer();
        restored.restore(asOf.get(1));
        restored.apply(3, producerEntries().get(2));
        new BufferedWriteAppliedPositions(restored).apply(4, producerEntries().get(3));
        restored.apply(5, producerEntries().get(4));
        assertThat(restored.snapshot()).isEqualTo(asOf.getLast());
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void givesEachTransactionAnAcceptanceTimeThatGrowsInTheLogsOrderAndKeepsItInTheSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, new IntakeBatch("intake/gw-1/1/1", List.of(logged("t-1", "bank", null),
                logged("t-2", "bank", null)), 5_000L).metadata());
        positions.apply(2, new IntakeBatch("intake/gw-2/1/1", List.of(logged("t-3", "bank", null)), 4_000L)
                .metadata());
        positions.apply(3, batch("intake/gw-3/1/1", logged("t-4", "bank", null)));

        assertThat(positions.committedAfter("rewind-bank", "bank", 0, 10))
                .extracting(BufferedWriteLogPositions.Committed::acceptedAt).containsExactly(5_000L, 5_001L, 5_002L, 0L);
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.committedAfter("rewind-bank", "bank", 0, 10))
                .extracting(BufferedWriteLogPositions.Committed::acceptedAt).containsExactly(5_000L, 5_001L, 5_002L, 0L);
        restored.apply(4, new IntakeBatch("intake/gw-1/1/2", List.of(logged("t-5", "bank", null)), 1_000L)
                .metadata());
        assertThat(restored.committedAfter("rewind-bank", "bank", 4, 10))
                .extracting(BufferedWriteLogPositions.Committed::acceptedAt).containsExactly(5_003L);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void completesAWaitForAnOutcomeOnceTheInstanceGroupRecordsIt() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        final java.util.concurrent.CompletableFuture<net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome>
                waiting = positions.outcomeRecorded("rewind-bank", "bank", 1);
        final java.util.concurrent.CompletableFuture<net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome>
                given = positions.outcomeRecorded("rewind-bank", "bank", 2);
        given.cancel(false);
        assertThat(waiting).isNotDone();

        positions.applied("rewind-bank", "bank", 0, 0, List.of(new net.skycomposer.sgc.database.spi.LogApplier
                .TransactionOutcome(1, "t-1", Optional.empty(), List.of(1L), Optional.empty()),
                new net.skycomposer.sgc.database.spi.LogApplier.TransactionOutcome(2, "t-2", Optional.empty(),
                        List.of(), Optional.of("23505"))));

        assertThat(waiting).isCompletedWithValue(new net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome(
                List.of(1L), Optional.empty()));
        assertThat(positions.outcomeRecorded("rewind-bank", "bank", 2)).isCompletedWithValue(
                new net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome(List.of(), Optional.of("23505")));
    }

    private static IntakeBatch.Logged declared(final String id, final String key, final String identity) {
        final AsynchronousTransaction plain = IntakeBatchTest.transaction("bank", key);
        return new IntakeBatch.Logged(id, new AsynchronousTransaction(plain.reference(), plain.schema(),
                plain.writes(), plain.idempotencyKey(), plain.searchPath(), plain.role(), plain.producer(),
                plain.deadline(), true, Optional.of(identity)));
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void endsADroppedDeclarationsLogAndGoesOnFromItsLastPositionWithTheNextDeclaration() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", declared("t-1", "pay-1", "log-1"),
                declared("t-2", null, "log-1")));
        positions.applied("rewind-bank", "bank", 1, 1_000);

        positions.ended("rewind-bank", "bank", "log-1", 2_000);
        positions.ended("rewind-bank", "bank", "log-1", 3_000);

        assertThat(positions.committedAfter("rewind-bank", "bank", 0, 10)).isEmpty();
        assertThat(positions.appliedPosition("rewind-bank", "bank")).isEqualTo(2);
        assertThat(positions.backlog("rewind-bank", "bank")).isZero();
        assertThat(positions.releasedUpTo(2_000)).containsExactly("intake/gw-1/1/1");
        positions.apply(2, batch("intake/gw-1/1/2", declared("t-3", null, "log-1"), declared("t-4", "pay-1", "log-2")));
        assertThat(positions.committedAfter("rewind-bank", "bank", 0, 10)).containsExactly(
                new BufferedWriteLogPositions.Committed(3, "t-4", "intake/gw-1/1/2", 1));
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void refusesATransactionOfAnEndedLogWithTheErrorThatNamesTheDrop() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.ended("rewind-bank", "bank", "log-1", 1_000);
        final java.util.concurrent.CompletableFuture<List<net.skycomposer.sgc.gateway.writeintake.domain
                .BufferAcceptance>> accepted = positions.awaiting("intake/gw-1/1/1");

        positions.apply(1, batch("intake/gw-1/1/1", declared("t-1", null, "log-1")));

        assertThat(accepted.join().getFirst().refusal()).hasValueSatisfying(refusal -> {
            assertThat(refusal.check()).isEqualTo(BufferedWriteLogPositions.ENDED_CHECK);
            assertThat(refusal.sqlState()).isEqualTo("55000");
            assertThat(refusal.message()).startsWith("E-SGC-175:").contains("bank");
        });
        assertThat(positions.lastPosition("rewind-bank", "bank")).isZero();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void keepsTheEndedLogIdentitiesInItsSnapshot() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.ended("rewind-bank", "bank", "log-1", 1_000);
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        final java.util.concurrent.CompletableFuture<List<net.skycomposer.sgc.gateway.writeintake.domain
                .BufferAcceptance>> accepted = restored.awaiting("intake/gw-1/1/1");

        new BufferedWriteLogEnds(restored).apply(1, BufferedWriteLogEnds.entry("rewind-bank", "bank", "log-1", 2_000));
        restored.apply(2, batch("intake/gw-1/1/1", declared("t-1", null, "log-1"), declared("t-2", null, "log-2")));

        assertThat(accepted.join()).extracting(acceptance -> acceptance.refusal().isPresent())
                .containsExactly(true, false);
        assertThat(new BufferedWriteLogEnds(restored).kind()).isEqualTo(BufferedWriteLogPositions.ENDED_KIND);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void readsNothingAfterAPositionPastTheHaltOfALog() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, new IntakeBatch("intake/gw-1/1/1", List.of(declared("t-1", null, "log-1")))
                .metadata("ab".repeat(32)));
        positions.apply(2, batch("intake/gw-1/1/2", declared("t-2", null, "log-1")));
        positions.halted(new BufferedWriteLogPositions.Halt("rewind-bank", "bank", 2, "intake/gw-1/1/2", "missing"),
                false);

        assertThat(positions.committedAfter("rewind-bank", "bank", 3, 10)).isEmpty();
        assertThat(positions.committedAfter("rewind-bank", "bank", 2, 10)).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void readsNothingAtOrAfterAHaltKeepsItInTheSnapshotAndForgetsItWithTheEndedLog() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, new IntakeBatch("intake/gw-1/1/1", List.of(declared("t-1", null, "log-1")))
                .metadata("ab".repeat(32)));
        positions.apply(2, batch("intake/gw-1/1/2", declared("t-2", null, "log-1")));
        final BufferedWriteLogPositions.Halt halt = new BufferedWriteLogPositions.Halt("rewind-bank", "bank", 2,
                "intake/gw-1/1/2", "missing");

        positions.halted(halt, false);
        positions.halted(new BufferedWriteLogPositions.Halt("rewind-bank", "bank", 3, "intake/gw-1/1/3", "changed"),
                false);

        assertThat(positions.digest("intake/gw-1/1/1")).contains("ab".repeat(32));
        assertThat(positions.digest("intake/gw-1/1/2")).isEmpty();
        assertThat(positions.firstPosition("rewind-bank", "bank", "intake/gw-1/1/2")).contains(2L);
        assertThat(positions.committedAfter("rewind-bank", "bank", 0, 10)).extracting("position")
                .containsExactly(1L);
        final BufferedWriteLogPositions restored = new BufferedWriteLogPositions();
        restored.restore(positions.snapshot());
        assertThat(restored.halts()).containsExactly(halt);
        assertThat(restored.digest("intake/gw-1/1/1")).contains("ab".repeat(32));
        restored.halted(new BufferedWriteLogPositions.Halt("rewind-bank", "bank", 3, "intake/gw-1/1/3", "changed"),
                true);
        assertThat(restored.halts()).as("a lift of another object changes nothing").containsExactly(halt);
        restored.halted(halt, true);
        assertThat(restored.committedAfter("rewind-bank", "bank", 0, 10)).extracting("position")
                .containsExactly(1L, 2L);

        positions.ended("rewind-bank", "bank", "log-1", 1_000);
        assertThat(positions.halt("rewind-bank", "bank")).isEmpty();
        positions.removed("intake/gw-1/1/1");
        assertThat(positions.digest("intake/gw-1/1/1")).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void changesNothingWhenTheEntryThatEndsOrHaltsALogIsDeliveredAgain() {
        final BufferedWriteLogPositions positions = new BufferedWriteLogPositions();
        positions.apply(1, batch("intake/gw-1/1/1", declared("t-1", null, "log-1")));
        positions.apply(2, batch("intake/gw-1/1/2", declared("t-2", null, "log-2")));
        final BufferedWriteLogPositions.Halt halt = new BufferedWriteLogPositions.Halt("rewind-bank", "bank", 2,
                "intake/gw-1/1/2", "missing");
        final BufferedWriteLogHalts halts = new BufferedWriteLogHalts(positions);
        final BufferedWriteLogEnds ends = new BufferedWriteLogEnds(positions);

        halts.apply(3, BufferedWriteLogHalts.entry(halt, false));
        final byte[] halted = positions.snapshot();
        halts.apply(4, BufferedWriteLogHalts.entry(halt, false));
        assertThat(positions.snapshot()).as("a halt delivered again").isEqualTo(halted);

        final byte[] end = BufferedWriteLogEnds.entry("rewind-bank", "bank", "log-1", 1_000);
        ends.apply(5, end);
        final byte[] ended = positions.snapshot();
        ends.apply(6, end);
        assertThat(positions.snapshot()).as("an end delivered again").isEqualTo(ended);
    }
}
