package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One per-log object of an exclusive schema's transaction log under {@code logs/<log-id>/<first-position>}: a range of
 * its transactions in log order, each with its position, its acceptance time, and a checksum chained to the one before,
 * so a reader sees a changed, missing, or reordered transaction (ADR-80, ADR-156).
 *
 * @param objectKey the object's key
 * @param previous  the chained checksum of the transaction before the range, empty for the log's first range
 * @param entries   the range's transactions, in log order
 */
record TransactionLogObject(String objectKey, String previous, List<Entry> entries) {
    /** The prefix of every per-log object. */
    static final String PREFIX = "logs/";
    private static final int FORMAT = 1;

    TransactionLogObject {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(previous, "previous must not be null");
        entries = List.copyOf(entries);
    }

    /**
     * One transaction of a per-log object.
     *
     * @param position    its position in the log
     * @param acceptedAt  its acceptance time in epoch microseconds, 0 when the instance group gave none
     * @param logged      the transaction with its identifier
     * @param checksum    its chained checksum
     */
    record Entry(long position, long acceptedAt, IntakeBatch.Logged logged, String checksum) {
    }

    /**
     * @param identity the log identity of the exclusive schema
     * @param first    the range's first position
     * @return the key of the range's per-log object
     */
    static String key(final String identity, final long first) {
        return PREFIX + identity + "/" + String.format(java.util.Locale.ROOT, "%020d", first);
    }

    /**
     * Chains a range of transactions to the checksum before it.
     *
     * @param objectKey    the object's key
     * @param previous     the chained checksum before the range
     * @param transactions the transactions with their position and acceptance time, in log order
     * @return the per-log object
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    static TransactionLogObject chain(final String objectKey, final String previous,
            final List<Entry> transactions) {
        final List<Entry> chained = new ArrayList<>(transactions.size());
        String last = previous;
        for (final Entry entry : transactions) {
            last = checksum(last, entry.position(), entry.acceptedAt(), entry.logged());
            chained.add(new Entry(entry.position(), entry.acceptedAt(), entry.logged(), last));
        }
        return new TransactionLogObject(objectKey, previous, chained);
    }

    /** @return the range's first position */
    long first() {
        return this.entries.getFirst().position();
    }

    /** @return the range's last position */
    long last() {
        return this.entries.getLast().position();
    }

    /** @return the chained checksum of the range's last transaction */
    String checksum() {
        return this.entries.isEmpty() ? this.previous : this.entries.getLast().checksum();
    }

    /** @return the object's bytes */
    byte[] content() {
        final byte[] transactions = new IntakeBatch(this.objectKey,
                this.entries.stream().map(Entry::logged).toList()).content();
        return IntakeBatch.write(out -> {
            out.writeInt(FORMAT);
            IntakeBatch.writeText(out, this.previous);
            out.writeInt(this.entries.size());
            for (final Entry entry : this.entries) {
                out.writeLong(entry.position());
                out.writeLong(entry.acceptedAt());
                IntakeBatch.writeText(out, entry.checksum());
            }
            out.writeInt(transactions.length);
            out.write(transactions);
        });
    }

    /**
     * Reads a per-log object and checks its chain from its first transaction to its last.
     *
     * @param objectKey the object's key
     * @param content   the object's bytes
     * @return the object, or empty when it is malformed or a checksum does not match its transaction
     */
    // [impl -> dsn~transaction-log-in-object-storage~1]
    static Optional<TransactionLogObject> read(final String objectKey, final byte[] content) {
        try {
            final TransactionLogObject read = IntakeBatch.read(content, in -> {
                if (in.readInt() != FORMAT) {
                    throw IntakeBatch.malformed(null);
                }
                final String previous = IntakeBatch.readText(in);
                final int count = in.readInt();
                final List<long[]> positions = new ArrayList<>(count);
                final List<String> checksums = new ArrayList<>(count);
                for (int number = 0; number < count; ++number) {
                    positions.add(new long[] {in.readLong(), in.readLong()});
                    checksums.add(IntakeBatch.readText(in));
                }
                final byte[] transactions = in.readNBytes(in.readInt());
                final List<IntakeBatch.Logged> logged = IntakeBatch.readContent(objectKey, transactions)
                        .transactions();
                if (logged.size() != count) {
                    throw IntakeBatch.malformed(null);
                }
                final List<Entry> entries = new ArrayList<>(count);
                for (int number = 0; number < count; ++number) {
                    entries.add(new Entry(positions.get(number)[0], positions.get(number)[1], logged.get(number),
                            checksums.get(number)));
                }
                return new TransactionLogObject(objectKey, previous, entries);
            });
            return read.chained() ? Optional.of(read) : Optional.empty();
        } catch (final IllegalStateException _) {
            return Optional.empty();
        }
    }

    /** @return whether every checksum follows from the one before and its transaction, in consecutive positions */
    private boolean chained() {
        String last = this.previous;
        long position = this.entries.isEmpty() ? 0 : this.entries.getFirst().position() - 1;
        for (final Entry entry : this.entries) {
            if (entry.position() != position + 1
                    || !checksum(last, entry.position(), entry.acceptedAt(), entry.logged()).equals(entry.checksum())) {
                return false;
            }
            last = entry.checksum();
            position = entry.position();
        }
        return true;
    }

    private static String checksum(final String previous, final long position, final long acceptedAt,
            final IntakeBatch.Logged logged) {
        final byte[] transaction = new IntakeBatch("", List.of(logged)).content();
        return IntakeBatch.sha256(IntakeBatch.write(out -> {
            IntakeBatch.writeText(out, previous);
            out.writeLong(position);
            out.writeLong(acceptedAt);
            out.write(transaction);
        }));
    }

}
