package net.skycomposer.sgc.gateway.writeintake.internal.adapter.objectstorage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark;

/**
 * One batch of asynchronous transactions of any schemas, as GH-54's format writes it (ADR-149): the whole transactions
 * go into one immutable object under {@code intake/}, and the instance group commits only the batch's metadata, the
 * object's key with each transaction's ID, schema, idempotency key, role, and log identity, from which every peer gives
 * the transactions their positions, recognizes a resend, and refuses a transaction of an ended log.
 *
 * @param objectKey    the key of the batch's object
 * @param transactions the transactions with their IDs, in the order they were taken
 * @param proposedAt   the proposing instance's time in epoch microseconds, from which the instance group gives each
 *                     transaction its acceptance time; 0 in metadata written before acceptance times were kept
 */
record IntakeBatch(String objectKey, List<Logged> transactions, long proposedAt) {
    private static final int CONTENT_FORMAT = 4;
    private static final int DIGEST_BYTES = 64;
    private static final int METADATA_FORMAT = 7;

    IntakeBatch {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        transactions = List.copyOf(transactions);
    }

    IntakeBatch(final String objectKey, final List<Logged> transactions) {
        this(objectKey, transactions, 0);
    }

    /**
     * A transaction of the batch with its ID.
     *
     * @param transactionId its ID in the write log
     * @param transaction   the transaction
     */
    record Logged(String transactionId, AsynchronousTransaction transaction) {
        Logged {
            Objects.requireNonNull(transactionId, "transactionId must not be null");
            Objects.requireNonNull(transaction, "transaction must not be null");
        }

        /** @return how many bytes it adds to the batch's metadata */
        int metadataBytes() {
            return 4 + utf8(this.transactionId) + 4 + utf8(this.transaction.reference()) + 4
                    + utf8(this.transaction.schema()) + 2
                    + this.transaction.idempotencyKey().map(key -> 4 + utf8(key) + 4 + DIGEST_BYTES).orElse(0) + 1 + 4
                    + utf8(this.transaction.role()) + 1
                    + this.transaction.producer().map(producer -> 4 + utf8(producer.producer()) + 16).orElse(0) + 1
                    + this.transaction.logIdentity().map(identity -> 4 + utf8(identity)).orElse(0);
        }
    }

    /**
     * What the instance group commits of a batch.
     *
     * @param objectKey    the key of the batch's object
     * @param transactions each transaction's ID, schema, idempotency key, and digest, in the batch's order
     * @param proposedAt   the proposing instance's time in epoch microseconds; 0 when the metadata carries none
     */
    record Metadata(String objectKey, List<Entry> transactions, long proposedAt, Optional<String> contentDigest) {
        Metadata {
            Objects.requireNonNull(objectKey, "objectKey must not be null");
            Objects.requireNonNull(contentDigest, "contentDigest must not be null");
            transactions = List.copyOf(transactions);
        }

        Metadata(final String objectKey, final List<Entry> transactions, final long proposedAt) {
            this(objectKey, transactions, proposedAt, Optional.empty());
        }

        Metadata(final String objectKey, final List<Entry> transactions) {
            this(objectKey, transactions, 0);
        }
    }

    /**
     * One transaction in a batch's metadata.
     *
     * @param transactionId  its ID
     * @param reference      its schema's reference
     * @param schema         its schema
     * @param idempotencyKey its idempotency key, empty for none
     * @param digest         the digest of a transaction with a key ({@code dom~remembered-key~1}); empty without a key,
     *                       and in metadata written before digests were kept
     * @param role           the role that wrote it; empty in metadata written before roles were kept
     * @param producer       the producer that names it in its sequence; empty for none, and in metadata written before
     *                       producers were kept
     */
    record Entry(String transactionId, String reference, String schema, Optional<String> idempotencyKey,
            Optional<String> digest, Optional<String> role, Optional<ProducerMark> producer,
            Optional<String> logIdentity) {
        Entry(final String transactionId, final String reference, final String schema,
                final Optional<String> idempotencyKey, final Optional<String> digest, final Optional<String> role,
                final Optional<ProducerMark> producer) {
            this(transactionId, reference, schema, idempotencyKey, digest, role, producer, Optional.empty());
        }

        Entry(final String transactionId, final String reference, final String schema,
                final Optional<String> idempotencyKey, final Optional<String> digest, final Optional<String> role) {
            this(transactionId, reference, schema, idempotencyKey, digest, role, Optional.empty());
        }

        Entry(final String transactionId, final String reference, final String schema,
                final Optional<String> idempotencyKey) {
            this(transactionId, reference, schema, idempotencyKey, Optional.empty());
        }

        Entry(final String transactionId, final String reference, final String schema,
                final Optional<String> idempotencyKey, final Optional<String> digest) {
            this(transactionId, reference, schema, idempotencyKey, digest, Optional.empty());
        }
    }

    /** @return how many bytes the metadata of a batch without transactions holds, for its object key */
    static int metadataBytes(final String objectKey) {
        return 4 + 4 + utf8(objectKey) + 8 + 4 + 1 + 4 + DIGEST_BYTES;
    }

    /** @return the bytes of the batch's object */
    byte[] content() {
        return write(out -> {
            out.writeInt(CONTENT_FORMAT);
            out.writeInt(this.transactions.size());
            for (final Logged logged : this.transactions) {
                final AsynchronousTransaction transaction = logged.transaction();
                writeText(out, logged.transactionId());
                writeText(out, transaction.reference());
                writeText(out, transaction.schema());
                writeOptional(out, transaction.idempotencyKey().orElse(null));
                writeText(out, transaction.searchPath());
                writeText(out, transaction.role());
                out.writeInt(transaction.writes().size());
                for (final AsynchronousTransaction.Write write : transaction.writes()) {
                    writeWrite(out, write);
                }
                out.writeBoolean(transaction.deadline().isPresent());
                if (transaction.deadline().isPresent()) {
                    out.writeLong(transaction.deadline().get().toEpochMilli());
                }
                out.writeBoolean(transaction.answered());
            }
        });
    }

    private static void writeWrite(final DataOutputStream out, final AsynchronousTransaction.Write write)
            throws IOException {
        writeText(out, write.sql());
        out.writeInt(write.parameters().size());
        for (final String parameter : write.parameters()) {
            writeOptional(out, parameter);
        }
        out.writeInt(write.decided().size());
        for (final java.util.Map.Entry<Integer, SlotKind> decided : write.decided().entrySet()) {
            out.writeInt(decided.getKey());
            writeText(out, decided.getValue().name());
        }
    }

    /** @return the bytes of the batch's metadata, which the instance group commits */
    byte[] metadata() {
        return metadata(null);
    }

    /**
     * @param contentDigest the SHA-256 of the batch's object, in hexadecimal, which every read of the object checks;
     *                      {@code null} for none
     * @return the batch's metadata, which the instance group commits
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    byte[] metadata(final String contentDigest) {
        return write(out -> {
            out.writeInt(METADATA_FORMAT);
            writeText(out, this.objectKey);
            out.writeLong(this.proposedAt);
            out.writeInt(this.transactions.size());
            for (final Logged logged : this.transactions) {
                writeText(out, logged.transactionId());
                writeText(out, logged.transaction().reference());
                writeText(out, logged.transaction().schema());
                writeOptional(out, logged.transaction().idempotencyKey().orElse(null));
                writeOptional(out, logged.transaction().idempotencyKey().map(key -> logged.transaction().digest())
                        .orElse(null));
                writeOptional(out, logged.transaction().role());
                writeOptional(out, logged.transaction().producer().map(ProducerMark::producer).orElse(null));
                if (logged.transaction().producer().isPresent()) {
                    out.writeLong(logged.transaction().producer().get().epoch());
                    out.writeLong(logged.transaction().producer().get().sequence());
                }
                writeOptional(out, logged.transaction().logIdentity().orElse(null));
            }
            writeOptional(out, contentDigest);
        });
    }

    /**
     * @param content the bytes of a batch's object
     * @return their SHA-256 in hexadecimal
     */
    static String sha256(final byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content));
        } catch (final java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Every Java runtime provides SHA-256.", exception);
        }
    }

    /**
     * @param objectKey the key the bytes were read from
     * @param content   the bytes of a batch's object
     * @return the batch
     * @throws IllegalStateException with {@code E-SGC-103} when the bytes are no batch
     */
    static IntakeBatch readContent(final String objectKey, final byte[] content) {
        return read(content, in -> {
            final int format = in.readInt();
            if (format < 1 || format > CONTENT_FORMAT) {
                throw malformed(null);
            }
            final int count = in.readInt();
            final List<Logged> transactions = new ArrayList<>(count);
            for (int number = 0; number < count; ++number) {
                final String transactionId = readText(in);
                final String reference = readText(in);
                final String schema = readText(in);
                final Optional<String> key = Optional.ofNullable(readOptional(in));
                final String searchPath = readText(in);
                final String role = readText(in);
                final List<AsynchronousTransaction.Write> writes = readWrites(in, format);
                final Optional<java.time.Instant> deadline = format >= 2 && in.readBoolean()
                        ? Optional.of(java.time.Instant.ofEpochMilli(in.readLong())) : Optional.empty();
                final boolean answered = format >= 4 && in.readBoolean();
                transactions.add(new Logged(transactionId, new AsynchronousTransaction(reference, schema, writes, key,
                        searchPath, role, Optional.empty(), deadline, answered)));
            }
            return new IntakeBatch(objectKey, transactions);
        });
    }

    private static List<AsynchronousTransaction.Write> readWrites(final DataInputStream in, final int format)
            throws IOException {
        final int writeCount = in.readInt();
        final List<AsynchronousTransaction.Write> writes = new ArrayList<>(writeCount);
        for (int write = 0; write < writeCount; ++write) {
            final String sql = readText(in);
            final int parameterCount = in.readInt();
            final List<String> parameters = new ArrayList<>(parameterCount);
            for (int parameter = 0; parameter < parameterCount; ++parameter) {
                parameters.add(readOptional(in));
            }
            final java.util.SortedMap<Integer, SlotKind> decided = new java.util.TreeMap<>();
            final int decidedCount = format >= 3 ? in.readInt() : 0;
            for (int number = 0; number < decidedCount; ++number) {
                final int index = in.readInt();
                try {
                    decided.put(index, SlotKind.valueOf(readText(in)));
                } catch (final IllegalArgumentException _) {
                    throw malformed(null);
                }
            }
            try {
                writes.add(new AsynchronousTransaction.Write(sql, parameters, decided));
            } catch (final IllegalArgumentException _) {
                throw malformed(null);
            }
        }
        return writes;
    }

    /**
     * @param metadata the bytes of a batch's metadata
     * @return the metadata
     * @throws IllegalStateException with {@code E-SGC-103} when the bytes are no batch's metadata
     */
    static Metadata readMetadata(final byte[] metadata) {
        return read(metadata, in -> {
            final int format = in.readInt();
            if (format < 1 || format > METADATA_FORMAT) {
                throw malformed(null);
            }
            final String objectKey = readText(in);
            final long proposedAt = format >= 5 ? in.readLong() : 0;
            final int count = in.readInt();
            final List<Entry> entries = new ArrayList<>(count);
            for (int number = 0; number < count; ++number) {
                entries.add(readEntry(in, format));
            }
            final Optional<String> contentDigest = format < 7 ? Optional.empty()
                    : Optional.ofNullable(readOptional(in));
            return new Metadata(objectKey, entries, proposedAt, contentDigest);
        });
    }

    private static Entry readEntry(final DataInputStream in, final int format) throws IOException {
        final String transactionId = readText(in);
        final String reference = readText(in);
        final String schema = readText(in);
        final Optional<String> key = Optional.ofNullable(readOptional(in));
        final Optional<String> digest = format == 1 ? Optional.empty() : Optional.ofNullable(readOptional(in));
        final Optional<String> role = format < 3 ? Optional.empty() : Optional.ofNullable(readOptional(in));
        final Optional<ProducerMark> mark = readMark(in, format);
        final Optional<String> identity = format < 6 ? Optional.empty() : Optional.ofNullable(readOptional(in));
        return new Entry(transactionId, reference, schema, key, digest, role, mark, identity);
    }

    private static Optional<ProducerMark> readMark(final DataInputStream in, final int format) throws IOException {
        final String producer = format < 4 ? null : readOptional(in);
        return producer == null ? Optional.empty()
                : Optional.of(new ProducerMark(producer, in.readLong(), in.readLong()));
    }

    static void writeText(final DataOutputStream out, final String text) throws IOException {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readText(final DataInputStream in) throws IOException {
        final int length = in.readInt();
        if (length < 0 || length > in.available()) {
            throw malformed(null);
        }
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    static void writeOptional(final DataOutputStream out, final String text) throws IOException {
        out.writeBoolean(text != null);
        if (text != null) {
            writeText(out, text);
        }
    }

    static String readOptional(final DataInputStream in) throws IOException {
        return in.readBoolean() ? readText(in) : null;
    }

    private static int utf8(final String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Writes values to a stream. */
    @FunctionalInterface
    interface Writing {
        void to(DataOutputStream out) throws IOException;
    }

    /** Reads a value from a stream. */
    @FunctionalInterface
    interface Reading<T> {
        T from(DataInputStream in) throws IOException;
    }

    static byte[] write(final Writing writing) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writing.to(out);
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return bytes.toByteArray();
    }

    static <T> T read(final byte[] bytes, final Reading<T> reading) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final T value = reading.from(in);
            if (in.available() > 0) {
                throw malformed(null);
            }
            return value;
        } catch (final IOException exception) {
            throw malformed(exception);
        }
    }

    static IllegalStateException malformed(final IOException cause) {
        return new IllegalStateException(ErrorMessage.error("E-SGC-103")
                .message("A batch of the buffered write log is truncated, has trailing data, or has an unknown format.")
                .mitigation("Restore the peer's storage, or let it rejoin the instance group as a listener with empty "
                        + "storage; keep the batch's object in object storage for the analysis.")
                .toString(), cause);
    }
}
