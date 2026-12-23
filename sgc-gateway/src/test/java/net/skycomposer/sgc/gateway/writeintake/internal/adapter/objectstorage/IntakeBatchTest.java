package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;

class IntakeBatchTest {
    static AsynchronousTransaction transaction(final String schema, final String key) {
        return new AsynchronousTransaction("rewind-bank", schema,
                List.of(new AsynchronousTransaction.Write("INSERT INTO transfer (id, amount) VALUES ($1, $2)",
                        Arrays.asList("7", null)), new AsynchronousTransaction.Write("DELETE FROM transfer WHERE id = 1")),
                Optional.ofNullable(key), "transfers, public", "teller");
    }

    private static IntakeBatch batch() {
        return new IntakeBatch("intake/gw-1/1/1", List.of(new IntakeBatch.Logged("t-1", transaction("transfers", "pay-1")),
                new IntakeBatch.Logged("t-2", transaction("cards", null))));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void keepsEveryTransactionWithItsWritesParametersKeyAndSearchPathInItsObject() {
        final IntakeBatch batch = batch();
        assertThat(IntakeBatch.readContent(batch.objectKey(), batch.content())).isEqualTo(batch);
    }

    @Test
    void commitsOnlyTheObjectKeyAndEachTransactionsIdSchemaAndKey() {
        final IntakeBatch batch = batch();
        final byte[] metadata = batch.metadata(IntakeBatch.sha256(new byte[0]));
        assertThat(IntakeBatch.readMetadata(metadata)).isEqualTo(new IntakeBatch.Metadata("intake/gw-1/1/1",
                List.of(new IntakeBatch.Entry("t-1", "rewind-bank", "transfers", Optional.of("pay-1"),
                        Optional.of(transaction("transfers", "pay-1").digest()), Optional.of("teller")),
                        new IntakeBatch.Entry("t-2", "rewind-bank", "cards", Optional.empty(), Optional.empty(),
                                Optional.of("teller"))), 0, Optional.of(IntakeBatch.sha256(new byte[0]))));
        assertThat(metadata).hasSize(IntakeBatch.metadataBytes(batch.objectKey())
                + batch.transactions().stream().mapToInt(IntakeBatch.Logged::metadataBytes).sum());
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void keepsTheProducerInTheMetadataAndTheDeadlineInTheObject() {
        final AsynchronousTransaction plain = transaction("transfers", "feed-1");
        final java.time.Instant deadline = java.time.Instant.parse("2026-12-18T12:00:05Z");
        final AsynchronousTransaction marked = new AsynchronousTransaction(plain.reference(), plain.schema(),
                plain.writes(), plain.idempotencyKey(), plain.searchPath(), plain.role(),
                Optional.of(new net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark("feed", 2, 17)),
                Optional.of(deadline));
        final IntakeBatch batch = new IntakeBatch("intake/gw-1/1/2", List.of(new IntakeBatch.Logged("t-1", marked)));

        assertThat(IntakeBatch.readContent(batch.objectKey(), batch.content()).transactions().getFirst().transaction()
                .deadline()).contains(deadline);
        assertThat(IntakeBatch.readMetadata(batch.metadata()).transactions().getFirst().producer())
                .contains(new net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark("feed", 2, 17));
        assertThat(batch.metadata(IntakeBatch.sha256(new byte[0])))
                .hasSize(IntakeBatch.metadataBytes(batch.objectKey())
                + batch.transactions().getFirst().metadataBytes());
    }

    @Test
    void readsTheObjectsOfBatchesWrittenBeforeDeadlinesWereKept() {
        final byte[] older = IntakeBatch.write(out -> {
            out.writeInt(1);
            out.writeInt(1);
            IntakeBatch.writeText(out, "t-0");
            IntakeBatch.writeText(out, "rewind-bank");
            IntakeBatch.writeText(out, "transfers");
            IntakeBatch.writeOptional(out, null);
            IntakeBatch.writeText(out, "transfers");
            IntakeBatch.writeText(out, "teller");
            out.writeInt(1);
            IntakeBatch.writeText(out, "DELETE FROM transfer");
            out.writeInt(0);
        });
        assertThat(IntakeBatch.readContent("intake/gw-1/0/1", older).transactions().getFirst().transaction()
                .deadline()).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void readsTheMetadataOfBatchesWrittenBeforeDigestsWereKept() {
        final byte[] older = IntakeBatch.write(out -> {
            out.writeInt(1);
            IntakeBatch.writeText(out, "intake/gw-1/0/1");
            out.writeInt(1);
            IntakeBatch.writeText(out, "t-0");
            IntakeBatch.writeText(out, "rewind-bank");
            IntakeBatch.writeText(out, "transfers");
            IntakeBatch.writeOptional(out, "pay-0");
        });
        assertThat(IntakeBatch.readMetadata(older).transactions()).containsExactly(
                new IntakeBatch.Entry("t-0", "rewind-bank", "transfers", Optional.of("pay-0"), Optional.empty()));
    }

    @Test
    void refusesATruncatedBatch() {
        final byte[] content = batch().content();
        assertThatThrownBy(() -> IntakeBatch.readContent("intake/gw-1/1/1", Arrays.copyOf(content, content.length - 3)))
                .hasMessageContaining("E-SGC-103");
        final byte[] metadata = batch().metadata();
        assertThatThrownBy(() -> IntakeBatch.readMetadata(Arrays.copyOf(metadata, metadata.length + 1)))
                .hasMessageContaining("E-SGC-103");
    }

    @Test
    void refusesAnUnknownFormat() {
        assertThatThrownBy(() -> IntakeBatch.readMetadata(new byte[] { 0, 0, 0, 9 })).hasMessageContaining("E-SGC-103");
        assertThatThrownBy(() -> IntakeBatch.readContent("k", new byte[] { 0, 0, 0, 9 }))
                .hasMessageContaining("E-SGC-103");
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void keepsTheDecidedSlotsOfEachWriteAndTheProposalTime() {
        final java.util.SortedMap<Integer, net.skycomposer.sgc.database.spi.SlotKind> decided = new java.util.TreeMap<>(
                java.util.Map.of(0, net.skycomposer.sgc.database.spi.SlotKind.DRAWN_UUID, 1,
                        net.skycomposer.sgc.database.spi.SlotKind.ACCEPTANCE_TIME));
        final AsynchronousTransaction pinned = new AsynchronousTransaction("rewind-bank", "bank",
                List.of(new AsynchronousTransaction.Write("INSERT INTO bank.transfers VALUES ($1, $2)",
                        Arrays.asList("7a0c5f5e-1d1b-4c55-9f43-1e0c6d1d2b77", null), decided)),
                Optional.empty(), "bank", "teller");
        final IntakeBatch batch = new IntakeBatch("intake/gw-1/1/3", List.of(new IntakeBatch.Logged("t-1", pinned)),
                1_766_400_000_000_000L);

        assertThat(IntakeBatch.readContent(batch.objectKey(), batch.content()).transactions().getFirst().transaction()
                .writes().getFirst().decided()).isEqualTo(decided);
        assertThat(IntakeBatch.readMetadata(batch.metadata()).proposedAt()).isEqualTo(1_766_400_000_000_000L);
        assertThat(batch.metadata(IntakeBatch.sha256(new byte[0])))
                .hasSize(IntakeBatch.metadataBytes(batch.objectKey())
                + batch.transactions().getFirst().metadataBytes());
    }

    @Test
    void refusesAWriteWhoseDecidedSlotIsOutsideItsParameters() {
        final java.util.SortedMap<Integer, net.skycomposer.sgc.database.spi.SlotKind> decided = new java.util.TreeMap<>(
                java.util.Map.of(3, net.skycomposer.sgc.database.spi.SlotKind.DRAWN_NUMBER));
        final List<String> parameters = List.of("1");
        assertThatThrownBy(() -> new AsynchronousTransaction.Write("DELETE FROM t WHERE id = $1", parameters, decided))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void comparesAResendWithoutItsDrawnValuesAndTimes() {
        final java.util.SortedMap<Integer, net.skycomposer.sgc.database.spi.SlotKind> decided = new java.util.TreeMap<>(
                java.util.Map.of(0, net.skycomposer.sgc.database.spi.SlotKind.DRAWN_UUID));
        final AsynchronousTransaction first = new AsynchronousTransaction("rewind-bank", "bank", List.of(
                new AsynchronousTransaction.Write("INSERT INTO t VALUES ($1, $2)", Arrays.asList("a", "10"), decided)),
                Optional.of("transfer-7"), "bank", "teller");
        final AsynchronousTransaction resent = new AsynchronousTransaction("rewind-bank", "bank", List.of(
                new AsynchronousTransaction.Write("INSERT INTO t VALUES ($1, $2)", Arrays.asList("b", "10"), decided)),
                Optional.of("transfer-7"), "bank", "teller");
        final AsynchronousTransaction changed = new AsynchronousTransaction("rewind-bank", "bank", List.of(
                new AsynchronousTransaction.Write("INSERT INTO t VALUES ($1, $2)", Arrays.asList("a", "11"), decided)),
                Optional.of("transfer-7"), "bank", "teller");

        assertThat(resent.digest()).isEqualTo(first.digest());
        assertThat(changed.digest()).isNotEqualTo(first.digest());
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void keepsWhetherTheClientWaitsForTheOutcome() {
        final AsynchronousTransaction plain = transaction("transfers", null);
        final AsynchronousTransaction waited = new AsynchronousTransaction(plain.reference(), plain.schema(),
                plain.writes(), plain.idempotencyKey(), plain.searchPath(), plain.role(), Optional.empty(),
                Optional.of(java.time.Instant.parse("2026-12-22T12:00:30Z")), true);
        final IntakeBatch batch = new IntakeBatch("intake/gw-1/1/4", List.of(new IntakeBatch.Logged("t-1", waited),
                new IntakeBatch.Logged("t-2", plain)));

        assertThat(IntakeBatch.readContent(batch.objectKey(), batch.content()).transactions())
                .extracting(logged -> logged.transaction().answered()).containsExactly(true, false);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void keepsTheChecksumOfTheBatchsObjectInItsMetadata() {
        final IntakeBatch batch = batch();
        final String digest = IntakeBatch.sha256(batch.content());

        assertThat(IntakeBatch.readMetadata(batch.metadata(digest)).contentDigest()).contains(digest);
        assertThat(IntakeBatch.readMetadata(batch.metadata()).contentDigest()).isEmpty();
        assertThat(digest).hasSize(64).isEqualTo(IntakeBatch.sha256(batch.content()));
    }
}
