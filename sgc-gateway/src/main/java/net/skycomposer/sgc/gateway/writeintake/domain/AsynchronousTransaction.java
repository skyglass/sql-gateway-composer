package net.skycomposer.sgc.gateway.writeintake.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.database.spi.SlotKind;

/**
 * What intake takes of one asynchronous transaction of a buffered schema (ADR-149): its writes with their bound
 * parameters, the idempotency key if any, and the session's {@code search_path} and role at intake, so that the apply
 * finds an unqualified name where the session found it.
 *
 * @param reference      the reference its schema belongs to
 * @param schema         the buffered schema it writes
 * @param writes         its writes, in order, at least one
 * @param idempotencyKey the client's idempotency key, which makes a resend take effect once; empty for none
 * @param searchPath     the session's {@code search_path} at intake
 * @param role           the session's role at intake, for the audit and the digest; the apply login acts for no one
 * @param producer       the producer that names it in its sequence ({@code dom~producer-sessions~1}); empty for none
 * @param deadline       the moment after which it must not be applied ({@code dom~write-deadline~1}); empty for none
 * @param answered       whether its client waits for its outcome, which then answers a failure, so the apply keeps no
 *                       dead letter of it
 * @param logIdentity    the log identity of its exclusive replicable virtual schema's declaration, which a dropped
 *                       declaration's log refuses (ADR-154); empty for a buffered schema
 */
@ValueObject
public record AsynchronousTransaction(String reference, String schema, List<Write> writes,
        Optional<String> idempotencyKey, String searchPath, String role, Optional<ProducerMark> producer,
        Optional<java.time.Instant> deadline, boolean answered, Optional<String> logIdentity) {

    /**
     * A transaction of a schema without a log identity.
     *
     * @param reference      the reference its schema belongs to
     * @param schema         the buffered schema it writes
     * @param writes         its writes, in order, at least one
     * @param idempotencyKey the client's idempotency key; empty for none
     * @param searchPath     the session's {@code search_path} at intake
     * @param role           the session's role at intake
     * @param producer       the producer that names it in its sequence; empty for none
     * @param deadline       the moment after which it must not be applied; empty for none
     * @param answered       whether its client waits for its outcome
     */
    public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
            final Optional<String> idempotencyKey, final String searchPath, final String role,
            final Optional<ProducerMark> producer, final Optional<java.time.Instant> deadline, final boolean answered) {
        this(reference, schema, writes, idempotencyKey, searchPath, role, producer, deadline, answered,
                Optional.empty());
    }

    /**
     * A transaction whose client does not wait for its outcome.
     *
     * @param reference      the reference its schema belongs to
     * @param schema         the buffered schema it writes
     * @param writes         its writes, in order, at least one
     * @param idempotencyKey the client's idempotency key; empty for none
     * @param searchPath     the session's {@code search_path} at intake
     * @param role           the session's role at intake
     * @param producer       the producer that names it in its sequence; empty for none
     * @param deadline       the moment after which it must not be applied; empty for none
     */
    public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
            final Optional<String> idempotencyKey, final String searchPath, final String role,
            final Optional<ProducerMark> producer, final Optional<java.time.Instant> deadline) {
        this(reference, schema, writes, idempotencyKey, searchPath, role, producer, deadline, false);
    }

    /**
     * A transaction without a producer and a deadline.
     *
     * @param reference      the reference its schema belongs to
     * @param schema         the buffered schema it writes
     * @param writes         its writes, in order, at least one
     * @param idempotencyKey the client's idempotency key; empty for none
     * @param searchPath     the session's {@code search_path} at intake
     * @param role           the session's role at intake
     */
    public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
            final Optional<String> idempotencyKey, final String searchPath, final String role) {
        this(reference, schema, writes, idempotencyKey, searchPath, role, Optional.empty(), Optional.empty());
    }

    /** Validates the transaction and copies its writes. */
    public AsynchronousTransaction {
        Objects.requireNonNull(producer, "producer must not be null");
        Objects.requireNonNull(deadline, "deadline must not be null");
        Objects.requireNonNull(reference, "reference must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(searchPath, "searchPath must not be null");
        Objects.requireNonNull(role, "role must not be null");
        Objects.requireNonNull(logIdentity, "logIdentity must not be null");
        writes = List.copyOf(writes);
        if (writes.isEmpty()) {
            throw new IllegalArgumentException("An asynchronous transaction holds at least one write.");
        }
    }

    /**
     * @return the digest of what makes it this transaction: its statements as the client sent them, their bound values
     *         in their text form, the search path, and the role, as hexadecimal SHA-256 ({@code dom~remembered-key~1})
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    public String digest() {
        final MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Every Java runtime provides SHA-256.", exception);
        }
        field(sha256, this.searchPath);
        field(sha256, this.role);
        for (final Write write : this.writes) {
            field(sha256, write.sql());
            sha256.update(ByteBuffer.allocate(4).putInt(write.parameters().size()).array());
            for (int index = 0; index < write.parameters().size(); ++index) {
                parameter(sha256, write, index);
            }
        }
        return HexFormat.of().formatHex(sha256.digest());
    }

    private static void parameter(final MessageDigest sha256, final Write write, final int index) {
        final String parameter = write.parameters().get(index);
        final SlotKind decided = write.decided().get(index);
        if (decided != null) {
            // a value the gateway decides differs on a resend, which is still the same transaction
            sha256.update((byte) 2);
            field(sha256, decided.name());
        } else {
            sha256.update((byte) (parameter == null ? 0 : 1));
            if (parameter != null) {
                field(sha256, parameter);
            }
        }
    }

    private static void field(final MessageDigest sha256, final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        sha256.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        sha256.update(bytes);
    }

    /** @return its size in bytes: the UTF-8 bytes of its writes and their parameters */
    public long sizeInBytes() {
        return this.writes.stream().mapToLong(Write::sizeInBytes).sum();
    }

    /**
     * One write of the transaction.
     *
     * @param sql        the statement as the client sent it, or as the gateway pinned it
     * @param parameters the text values of its bound parameters, in marker order, {@code null} for SQL {@code NULL}
     * @param decided    the parameters the gateway decided, by their index from 0, with what fills them: a drawn value
     *                   is in its parameter, and the acceptance time fills its parameter when the log is read (ADR-214)
     */
    public record Write(String sql, List<String> parameters, SortedMap<Integer, SlotKind> decided) {
        /** Validates the write and copies its parameters, which may be {@code null}. */
        public Write {
            Objects.requireNonNull(sql, "sql must not be null");
            parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
            decided = Collections.unmodifiableSortedMap(new TreeMap<>(decided));
            if (!decided.isEmpty() && (decided.firstKey() < 0 || decided.lastKey() >= parameters.size())) {
                throw new IllegalArgumentException("A decided parameter is outside the write's parameters.");
            }
        }

        /**
         * @param sql        the statement as the client sent it
         * @param parameters the text values of its bound parameters, in marker order, {@code null} for SQL {@code NULL}
         */
        public Write(final String sql, final List<String> parameters) {
            this(sql, parameters, new TreeMap<>());
        }

        /** @param sql the statement, without parameters */
        public Write(final String sql) {
            this(sql, List.of());
        }

        long sizeInBytes() {
            return utf8(this.sql) + this.parameters.stream().filter(Objects::nonNull)
                    .mapToLong(Write::utf8).sum();
        }

        private static long utf8(final String text) {
            return text.getBytes(StandardCharsets.UTF_8).length;
        }
    }
}
