package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedChange;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedTransaction;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedValue;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.ChangeKind;

/** The decoding of {@code pgoutput}'s messages, protocol version 1, into committed transactions (ADR-213). */
class PgoutputDecoderTest {
    private static final long TEN_O_CLOCK = 851_853_600_000_000L;
    private static final Instant COMMIT = Instant.parse("2026-12-29T10:00:00Z");

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void decodesEveryKindOfRowChangeOfATransactionWithItsCommitTimeAndEndPosition() {
        final PgoutputDecoder decoder = new PgoutputDecoder();
        decoder.accept(begin());
        decoder.accept(relation());
        decoder.accept(message('I', out -> {
            out.writeInt(7);
            out.writeByte('N');
            tuple(out, "1", "100", null);
        }));
        decoder.accept(message('U', out -> {
            out.writeInt(7);
            out.writeByte('K');
            tuple(out, "1", null, null);
            out.writeByte('N');
            out.writeShort(3);
            text(out, "1");
            text(out, "150");
            out.writeByte('u');
        }));
        decoder.accept(message('D', out -> {
            out.writeInt(7);
            out.writeByte('K');
            tuple(out, "1", null, null);
        }));
        decoder.accept(message('T', out -> {
            out.writeInt(1);
            out.writeByte(0);
            out.writeInt(7);
        }));
        decoder.accept(message('Y', out -> out.writeInt(99)));
        decoder.accept(commit(0x1_0000_00A0L));

        assertThat(decoder.transactions()).containsExactly(new CapturedTransaction("1/A0", COMMIT, Optional.empty(),
                List.of(change(ChangeKind.INSERT, new CapturedValue("id", "1"), new CapturedValue("balance", "100"),
                        new CapturedValue("note", null)),
                        change(ChangeKind.UPDATE, new CapturedValue("id", "1"), new CapturedValue("balance", "150")),
                        change(ChangeKind.DELETE, new CapturedValue("id", "1")), change(ChangeKind.TRUNCATE))));
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void keepsTheOriginOfATransactionAndForgetsItAtTheNext() {
        final PgoutputDecoder decoder = new PgoutputDecoder();
        decoder.accept(relation());
        decoder.accept(begin());
        decoder.accept(message('O', out -> {
            out.writeLong(5);
            cstring(out, "sgc_gateway");
        }));
        decoder.accept(insert());
        decoder.accept(commit(0x10));
        decoder.accept(begin());
        decoder.accept(insert());
        decoder.accept(commit(0x20));

        assertThat(decoder.transactions()).extracting(CapturedTransaction::mark).containsExactly(
                Optional.of("sgc_gateway"), Optional.empty());
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void leavesOutATransactionWithoutRowChangesAndReadsAnUpdateWithItsOldRow() {
        final PgoutputDecoder decoder = new PgoutputDecoder();
        decoder.accept(begin());
        decoder.accept(commit(0x10));
        decoder.accept(begin());
        decoder.accept(relation());
        decoder.accept(message('U', out -> {
            out.writeInt(7);
            out.writeByte('O');
            tuple(out, "1", "100", "old");
            out.writeByte('N');
            tuple(out, "1", "150", "new");
        }));
        decoder.accept(commit(0x20));

        assertThat(decoder.transactions()).singleElement().satisfies(transaction -> assertThat(transaction.changes()
                .getFirst().values()).containsExactly(new CapturedValue("id", "1"), new CapturedValue("balance", "150"),
                        new CapturedValue("note", "new")));
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void refusesARowOfAnUndescribedRelationAndWritesPositionsAsPostgresqlDoes() {
        final PgoutputDecoder decoder = new PgoutputDecoder();
        decoder.accept(begin());
        final byte[] undescribed = insert();
        assertThatThrownBy(() -> decoder.accept(undescribed)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("relation 7");
        assertThat(PgoutputDecoder.position(0x16B3748L)).isEqualTo("0/16B3748");
        assertThat(PgoutputDecoder.position(0xAB_0000_0001L)).isEqualTo("AB/1");
    }

    private static CapturedChange change(final ChangeKind kind, final CapturedValue... values) {
        return new CapturedChange(kind, "bank", "account", List.of(values));
    }

    private static byte[] begin() {
        return message('B', out -> {
            out.writeLong(0x99);
            out.writeLong(TEN_O_CLOCK);
            out.writeInt(42);
        });
    }

    private static byte[] relation() {
        return message('R', out -> {
            out.writeInt(7);
            cstring(out, "bank");
            cstring(out, "account");
            out.writeByte('d');
            out.writeShort(3);
            column(out, 1, "id");
            column(out, 0, "balance");
            column(out, 0, "note");
        });
    }

    private static byte[] insert() {
        return message('I', out -> {
            out.writeInt(7);
            out.writeByte('N');
            tuple(out, "2", "200", null);
        });
    }

    private static byte[] commit(final long end) {
        return message('C', out -> {
            out.writeByte(0);
            out.writeLong(end - 8);
            out.writeLong(end);
            out.writeLong(TEN_O_CLOCK);
        });
    }

    private static void column(final DataOutputStream out, final int flags, final String name) throws IOException {
        out.writeByte(flags);
        cstring(out, name);
        out.writeInt(23);
        out.writeInt(-1);
    }

    private static void tuple(final DataOutputStream out, final String... values) throws IOException {
        out.writeShort(values.length);
        for (final String value : values) {
            if (value == null) {
                out.writeByte('n');
            } else {
                text(out, value);
            }
        }
    }

    private static void text(final DataOutputStream out, final String value) throws IOException {
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeByte('t');
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void cstring(final DataOutputStream out, final String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.writeByte(0);
    }

    private static byte[] message(final char kind, final Body body) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(kind);
            body.write(out);
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return bytes.toByteArray();
    }

    @FunctionalInterface
    private interface Body {
        void write(DataOutputStream out) throws IOException;
    }
}
