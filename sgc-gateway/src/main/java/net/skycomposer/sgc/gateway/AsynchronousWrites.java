package net.skycomposer.sgc.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SlotKind;

/**
 * The write log of asynchronous writes, which the write intake owns (ADR-149). It is shared support: the statement
 * intake calls it, and the write intake implements it, so neither module depends on the other.
 */
public interface AsynchronousWrites {

    /**
     * Takes an asynchronous transaction into its schema's write log and waits until it is there.
     *
     * @param transaction the transaction, bound, after its writes passed the intake checks
     * @return {@link GatewayAnswer.Accepted} once it is in the log, with the command tag of its first write, a resend of
     *         a logged key with the first transaction's ID; {@link GatewayAnswer.Refused} when it is not in the log;
     *         with the transaction's ID when it is in the log
     */
    Appended append(AsynchronousTransaction transaction);

    /**
     * Waits until the applier committed a schema's log up to a position, also when another instance applies it, so a
     * session reads its own asynchronous writes and keeps its order (ADR-180). The wait holds no connection.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position of the session's last asynchronous write into the schema
     * @param timeout   how long to wait at most
     * @return whether the log was applied up to the position within the timeout
     */
    boolean awaitApplied(String reference, String schema, long position, Duration timeout);

    /**
     * Waits for the outcome the apply records of a transaction whose client waits for it, also when another instance
     * applies it (ADR-154). The wait holds no connection.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the transaction's position in its schema's log
     * @param timeout   how long to wait at most
     * @return its outcome; empty when none arrived within the timeout
     */
    Optional<Outcome> awaitOutcome(String reference, String schema, long position, Duration timeout);

    /**
     * What the apply recorded of a transaction: the row count of each statement, or the SQLSTATE that discarded it;
     * never the database's message, which may hold values.
     *
     * @param rowCounts the row count of each statement, in order; empty when it was discarded
     * @param sqlState  the SQLSTATE that discarded it, empty when it was applied
     */
    record Outcome(List<Long> rowCounts, Optional<String> sqlState) {
        /** Copies the row counts. */
        public Outcome {
            rowCounts = List.copyOf(rowCounts);
            Objects.requireNonNull(sqlState, "sqlState must not be null");
        }
    }

    /**
     * The answer to an asynchronous transaction.
     *
     * @param answer        the client's answer
     * @param transactionId the transaction's ID in the write log; empty when it is not in the log
     * @param position      its position in its schema's log, which the session waits for to read it; 0 when it is not
     *                      in the log
     */
    record Appended(GatewayAnswer answer, Optional<String> transactionId, long position) {
        /** Validates the answer. */
        public Appended {
            Objects.requireNonNull(answer, "answer must not be null");
            Objects.requireNonNull(transactionId, "transactionId must not be null");
        }

        /**
         * @param answer        the client's answer
         * @param transactionId the transaction's ID in the write log; empty when it is not in the log
         */
        public Appended(final GatewayAnswer answer, final Optional<String> transactionId) {
            this(answer, transactionId, 0);
        }

        /**
         * @param refused why the transaction is not in the log
         * @return the refusal, without a transaction
         */
        public static Appended refused(final GatewayAnswer.Refused refused) {
            return new Appended(refused, Optional.empty());
        }
    }

    /**
     * @param sql an asynchronous write as the client sent it
     * @return the command tag of its answer, with 0 rows because its rows are known only at apply, such as
     *         {@code INSERT 0 0}
     */
    static String commandTag(final String sql) {
        int start = 0;
        while (start < sql.length() && (Character.isWhitespace(sql.charAt(start)) || sql.startsWith("/*", start))) {
            final int end = sql.startsWith("/*", start) ? sql.indexOf("*/", start + 2) : start;
            if (end < 0) {
                break;
            }
            start = end == start ? start + 1 : end + 2;
        }
        int end = start;
        while (end < sql.length() && (sql.charAt(end) >= 'A' && sql.charAt(end) <= 'Z'
                || sql.charAt(end) >= 'a' && sql.charAt(end) <= 'z')) {
            ++end;
        }
        final String name = end > start ? sql.substring(start, end).toUpperCase(Locale.ROOT) : "INSERT";
        return "INSERT".equals(name) ? "INSERT 0 0" : name + " 0";
    }

    /**
     * An asynchronous transaction of a client's session: one write in autocommit, or the writes of a transaction block.
     *
     * @param reference      the reference its schema belongs to
     * @param schema         the buffered schema it writes
     * @param writes         its writes, in order
     * @param idempotencyKey the client's idempotency key; empty for none
     * @param searchPath     the session's search path at intake
     * @param role           the role the session runs as, part of what makes a resend the same transaction
     * @param producer       the producer that names it in its sequence; empty for none
     * @param deadline       how long after its acceptance it may still be applied; empty for no deadline
     * @param answered       whether its client waits for its outcome, which then answers a failure, so the apply keeps
     *                       no dead letter of it
     * @param logIdentity    the log identity of its exclusive replicable virtual schema's declaration; empty for a
     *                       buffered schema
     */
    record AsynchronousTransaction(String reference, String schema, List<Write> writes, Optional<String> idempotencyKey,
            SessionSearchPath searchPath, String role, Optional<Producer> producer, Optional<Duration> deadline,
            boolean answered, Optional<String> logIdentity) {
        /**
         * A transaction of a schema without a log identity.
         *
         * @param reference      the reference its schema belongs to
         * @param schema         the buffered schema it writes
         * @param writes         its writes, in order
         * @param idempotencyKey the client's idempotency key; empty for none
         * @param searchPath     the session's search path at intake
         * @param role           the role the session runs as
         * @param producer       the producer that names it in its sequence; empty for none
         * @param deadline       how long after its acceptance it may still be applied; empty for no deadline
         * @param answered       whether its client waits for its outcome
         */
        public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
                final Optional<String> idempotencyKey, final SessionSearchPath searchPath, final String role,
                final Optional<Producer> producer, final Optional<Duration> deadline, final boolean answered) {
            this(reference, schema, writes, idempotencyKey, searchPath, role, producer, deadline, answered,
                    Optional.empty());
        }

        /**
         * A transaction whose client does not wait for its outcome.
         *
         * @param reference      the reference its schema belongs to
         * @param schema         the buffered schema it writes
         * @param writes         its writes, in order
         * @param idempotencyKey the client's idempotency key; empty for none
         * @param searchPath     the session's search path at intake
         * @param role           the role the session runs as
         * @param producer       the producer that names it in its sequence; empty for none
         * @param deadline       how long after its acceptance it may still be applied; empty for no deadline
         */
        public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
                final Optional<String> idempotencyKey, final SessionSearchPath searchPath, final String role,
                final Optional<Producer> producer, final Optional<Duration> deadline) {
            this(reference, schema, writes, idempotencyKey, searchPath, role, producer, deadline, false);
        }

        /**
         * A transaction without a producer and a deadline.
         *
         * @param reference      the reference its schema belongs to
         * @param schema         the buffered schema it writes
         * @param writes         its writes, in order
         * @param idempotencyKey the client's idempotency key; empty for none
         * @param searchPath     the session's search path at intake
         * @param role           the role the session runs as
         */
        public AsynchronousTransaction(final String reference, final String schema, final List<Write> writes,
                final Optional<String> idempotencyKey, final SessionSearchPath searchPath, final String role) {
            this(reference, schema, writes, idempotencyKey, searchPath, role, Optional.empty(), Optional.empty());
        }

        /** Validates the transaction and copies its writes. */
        public AsynchronousTransaction {
            Objects.requireNonNull(producer, "producer must not be null");
            Objects.requireNonNull(deadline, "deadline must not be null");
            Objects.requireNonNull(role, "role must not be null");
            Objects.requireNonNull(reference, "reference must not be null");
            Objects.requireNonNull(schema, "schema must not be null");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
            Objects.requireNonNull(searchPath, "searchPath must not be null");
            Objects.requireNonNull(logIdentity, "logIdentity must not be null");
            writes = List.copyOf(writes);
            if (writes.isEmpty()) {
                throw new IllegalArgumentException("An asynchronous transaction has at least one write.");
            }
        }
    }

    /**
     * The producer of an asynchronous transaction, which orders its writes into a schema.
     *
     * @param name     the producer's name
     * @param epoch    its epoch, from 1
     * @param sequence the transaction's sequence number in the epoch, from 1
     */
    record Producer(String name, long epoch, long sequence) {
        /** Validates the producer. */
        public Producer {
            Objects.requireNonNull(name, "name must not be null");
        }
    }

    /**
     * One asynchronous write.
     *
     * @param sql        the statement as the client sent it, or as the gateway pinned it
     * @param parameters the text values of its bound parameters, {@code null} for SQL {@code NULL}
     * @param decided    the parameters the gateway decided, by their index from 0, with what fills them (ADR-214)
     */
    record Write(String sql, List<String> parameters, java.util.SortedMap<Integer, SlotKind> decided) {
        /** Validates the write and copies its parameters, which may be {@code null}. */
        public Write {
            Objects.requireNonNull(sql, "sql must not be null");
            parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
            decided = Collections.unmodifiableSortedMap(new java.util.TreeMap<>(decided));
        }

        /**
         * @param sql        the statement as the client sent it
         * @param parameters the text values of its bound parameters, in marker order, {@code null} for SQL {@code NULL}
         */
        public Write(final String sql, final List<String> parameters) {
            this(sql, parameters, new java.util.TreeMap<>());
        }
    }
}
