package net.skycomposer.sgc.database.postgresql;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedChange;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedTransaction;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedValue;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.ChangeKind;

/**
 * Decodes the messages of PostgreSQL's {@code pgoutput}, protocol version 1, in text format, into committed
 * transactions (ADR-213): a transaction ends with its commit, carries the replication origin of the session that
 * committed it (ADR-212), and is left out when it changed no table of the publication.
 */
final class PgoutputDecoder {
    private static final Instant POSTGRES_EPOCH = Instant.parse("2000-01-01T00:00:00Z");
    private static final long LOWER_HALF = 0xFFFF_FFFFL;
    private final Map<Integer, Relation> relations = new HashMap<>();
    private final List<CapturedTransaction> transactions = new ArrayList<>();
    private Instant commitTime = POSTGRES_EPOCH;
    private String mark;
    private List<CapturedChange> changes = new ArrayList<>();

    /**
     * @param message one message, in the order the slot gave them
     */
    void accept(final byte[] message) {
        final ByteBuffer in = ByteBuffer.wrap(message);
        switch (in.get()) {
            case 'B' -> begin(in);
            case 'O' -> origin(in);
            case 'R' -> relation(in);
            case 'I' -> insert(in);
            case 'U' -> update(in);
            case 'D' -> delete(in);
            case 'T' -> truncate(in);
            case 'C' -> commit(in);
            default -> {
                // a type or a logical message: no row change
            }
        }
    }

    /** @return the complete transactions decoded so far, in commit order */
    List<CapturedTransaction> transactions() {
        return List.copyOf(this.transactions);
    }

    /**
     * @param lsn a position of PostgreSQL's write-ahead log
     * @return the position as PostgreSQL writes a {@code pg_lsn}
     */
    static String position(final long lsn) {
        return Long.toHexString(lsn >>> 32).toUpperCase(java.util.Locale.ROOT) + "/"
                + Long.toHexString(lsn & LOWER_HALF).toUpperCase(java.util.Locale.ROOT);
    }

    private void begin(final ByteBuffer in) {
        in.getLong();
        this.commitTime = POSTGRES_EPOCH.plus(Duration.ofNanos(in.getLong() * 1_000));
        this.mark = null;
        this.changes = new ArrayList<>();
    }

    private void origin(final ByteBuffer in) {
        in.getLong();
        this.mark = text(in);
    }

    private void relation(final ByteBuffer in) {
        final int id = in.getInt();
        final String schema = text(in);
        final String table = text(in);
        in.get();
        final int count = in.getShort();
        final List<Column> columns = new ArrayList<>(count);
        for (int column = 0; column < count; column++) {
            final boolean key = (in.get() & 1) == 1;
            columns.add(new Column(text(in), key));
            in.getInt();
            in.getInt();
        }
        this.relations.put(id, new Relation(schema, table, columns));
    }

    private void insert(final ByteBuffer in) {
        final Relation relation = relation(in.getInt());
        in.get();
        this.changes.add(relation.change(ChangeKind.INSERT, values(in, relation, false)));
    }

    private void update(final ByteBuffer in) {
        final Relation relation = relation(in.getInt());
        final byte tuple = in.get();
        if (tuple == 'K' || tuple == 'O') {
            values(in, relation, false);
            in.get();
        }
        this.changes.add(relation.change(ChangeKind.UPDATE, values(in, relation, false)));
    }

    private void delete(final ByteBuffer in) {
        final Relation relation = relation(in.getInt());
        final boolean keyOnly = in.get() == 'K';
        this.changes.add(relation.change(ChangeKind.DELETE, values(in, relation, keyOnly)));
    }

    private void truncate(final ByteBuffer in) {
        final int count = in.getInt();
        in.get();
        for (int relation = 0; relation < count; relation++) {
            this.changes.add(relation(in.getInt()).change(ChangeKind.TRUNCATE, List.of()));
        }
    }

    private void commit(final ByteBuffer in) {
        in.get();
        in.getLong();
        final long end = in.getLong();
        if (!this.changes.isEmpty()) {
            this.transactions.add(new CapturedTransaction(position(end), this.commitTime,
                    Optional.ofNullable(this.mark), this.changes));
        }
        this.changes = new ArrayList<>();
        this.mark = null;
    }

    private Relation relation(final int id) {
        final Relation relation = this.relations.get(id);
        if (relation == null) {
            throw new IllegalStateException("pgoutput sent a row of relation " + id + " before describing it.");
        }
        return relation;
    }

    /** Reads a tuple; an unchanged large value is left out, and a key tuple keeps only the key's columns. */
    private static List<CapturedValue> values(final ByteBuffer in, final Relation relation, final boolean keyOnly) {
        final int count = in.getShort();
        final List<CapturedValue> values = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            final Column column = relation.columns().get(index);
            final byte kind = in.get();
            final String value = switch (kind) {
                case 'n', 'u' -> null;
                default -> {
                    final byte[] bytes = new byte[in.getInt()];
                    in.get(bytes);
                    yield new String(bytes, StandardCharsets.UTF_8);
                }
            };
            if (kind != 'u' && (!keyOnly || column.key())) {
                values.add(new CapturedValue(column.name(), value));
            }
        }
        return values;
    }

    private static String text(final ByteBuffer in) {
        final int start = in.position();
        int end = start;
        while (in.get(end) != 0) {
            end++;
        }
        final String text = new String(in.array(), start, end - start, StandardCharsets.UTF_8);
        in.position(end + 1);
        return text;
    }

    private record Column(String name, boolean key) {
    }

    private record Relation(String schema, String table, List<Column> columns) {
        CapturedChange change(final ChangeKind kind, final List<CapturedValue> values) {
            return new CapturedChange(kind, this.schema, this.table, values);
        }
    }
}
