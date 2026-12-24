package net.skycomposer.sgc.gateway;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.LogApplier;

/**
 * The buffered schemas' write logs as the instance group committed them (ADR-149), read in log order by the applier.
 * It is shared support: the write intake writes and implements it, the log apply reads it.
 */
@Port
public interface LoggedAsynchronousWrites {

    /** @return every buffered schema's log with its last committed position */
    List<SchemaLog> logs();

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position after which to read
     * @param limit     how many transactions to read at most
     * @return the committed transactions after the position, in log order
     */
    List<Logged> after(String reference, String schema, long position, int limit);

    /**
     * Tells every instance up to which position the applier committed a schema's log, which bounds its backlog; a lost
     * report is made good by the next one.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position the database committed
     */
    default void applied(final String reference, final String schema, final long position) {
        applied(reference, schema, position, List.of());
    }

    /**
     * Tells every instance up to which position the applier committed a schema's log, with the outcomes of the
     * transactions the instance group does not know yet, each recorded once (ADR-210); a lost report is made good by
     * the next one.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position the database committed
     * @param outcomes  the outcomes of the transactions after the group's applied position, in position order
     */
    void applied(String reference, String schema, long position, List<LogApplier.TransactionOutcome> outcomes);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the applied position the instance group knows, 0 while it knows none
     */
    long appliedPosition(String reference, String schema);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the outcomes the instance group keeps of the schema's transactions, in position order: the last
     *         {@value #KEPT_OUTCOMES} of the instance group
     */
    List<LogApplier.TransactionOutcome> outcomes(String reference, String schema);

    /**
     * Ends the log of a dropped declaration of an exclusive replicable virtual schema on every instance (ADR-154): its
     * transactions no database applied yet are never applied, its objects stay for the retention, and every later
     * transaction of its log identity is refused. Ending it again changes nothing more.
     *
     * @param reference   the schema's reference
     * @param schema      the schema
     * @param logIdentity the log identity of the dropped declaration
     * @return completes once the instance group committed the end; without a write log there is nothing to end
     */
    default java.util.concurrent.CompletableFuture<Void> end(final String reference, final String schema,
            final String logIdentity) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /**
     * Reads the committed transactions after a position from object storage, each batch checked against the SHA-256
     * its commit entry recorded, as every database but an exclusive schema's reference reads them (ADR-154).
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position after which to read
     * @param limit     how many transactions to read at most
     * @return the committed transactions after the position, in log order, up to a halt of the schema's log
     */
    default List<Logged> afterFromStorage(final String reference, final String schema, final long position,
            final int limit) {
        return after(reference, schema, position, limit);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return when the instance group accepted the oldest log transaction of the schema that its reference has not
     *         applied; empty when every one is applied or the log does not know the time
     */
    default Optional<java.time.Instant> oldestUnapplied(final String reference, final String schema) {
        return Optional.empty();
    }

    /**
     * @return a message with its error code for each schema's log that halted at a missing or changed batch object,
     *         which the gateway's readiness names
     */
    default List<String> halts() {
        return List.of();
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the SQLSTATE of each transaction of the schema's log that its reference kept as a dead letter, by
     *         position, however long ago, until the dead letter's retention
     */
    default java.util.Map<Long, String> exclusions(final String reference, final String schema) {
        return java.util.Map.of();
    }

    /**
     * Forgets the reference's exclusions of dead letters deleted after their retention, in the instance group.
     *
     * @param reference the schema's reference
     * @param schema    the schema
     * @param positions the positions of the deleted dead letters
     */
    default void forgetExclusions(final String reference, final String schema, final List<Long> positions) {
        // a log that keeps no exclusions forgets none
    }

    /** How many transactions' outcomes the instance group keeps. */
    int KEPT_OUTCOMES = 100_000;

    /**
     * A buffered schema's log.
     *
     * @param reference    the schema's reference
     * @param schema       the schema
     * @param lastPosition its last committed position, 0 while it is empty
     */
    record SchemaLog(String reference, String schema, long lastPosition) {
        /** Validates the log. */
        public SchemaLog {
            Objects.requireNonNull(reference, "reference must not be null");
            Objects.requireNonNull(schema, "schema must not be null");
        }
    }

    /**
     * A committed asynchronous transaction.
     *
     * @param position       its position in its schema's log
     * @param transactionId  its ID
     * @param idempotencyKey the client's key, empty for none
     * @param searchPath     the session's {@code search_path} at intake
     * @param writes         its writes, in order
     * @param deadline       the moment after which it must not be applied; empty for none
     * @param answered       whether its client waits for its outcome, which then answers a failure
     */
    record Logged(long position, String transactionId, Optional<String> idempotencyKey, String searchPath,
            List<LogApplier.Write> writes, Optional<java.time.Instant> deadline, boolean answered) {
        /**
         * A transaction whose client does not wait for its outcome.
         *
         * @param position       its position in its schema's log
         * @param transactionId  its ID
         * @param idempotencyKey the client's key, empty for none
         * @param searchPath     the session's {@code search_path} at intake
         * @param writes         its writes, in order
         * @param deadline       the moment after which it must not be applied; empty for none
         */
        public Logged(final long position, final String transactionId, final Optional<String> idempotencyKey,
                final String searchPath, final List<LogApplier.Write> writes,
                final Optional<java.time.Instant> deadline) {
            this(position, transactionId, idempotencyKey, searchPath, writes, deadline, false);
        }

        /**
         * A transaction without a deadline.
         *
         * @param position       its position in its schema's log
         * @param transactionId  its ID
         * @param idempotencyKey the client's key, empty for none
         * @param searchPath     the session's {@code search_path} at intake
         * @param writes         its writes, in order
         */
        public Logged(final long position, final String transactionId, final Optional<String> idempotencyKey,
                final String searchPath, final List<LogApplier.Write> writes) {
            this(position, transactionId, idempotencyKey, searchPath, writes, Optional.empty());
        }

        /** Validates the transaction and copies its writes. */
        public Logged {
            Objects.requireNonNull(deadline, "deadline must not be null");
            Objects.requireNonNull(transactionId, "transactionId must not be null");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
            Objects.requireNonNull(searchPath, "searchPath must not be null");
            writes = List.copyOf(writes);
        }

        /** @return its size in bytes: the UTF-8 bytes of its writes and their parameters */
        public long sizeInBytes() {
            return this.writes.stream().mapToLong(write -> utf8(write.sql())
                    + write.parameters().stream().filter(Objects::nonNull).mapToLong(Logged::utf8).sum()).sum();
        }

        private static long utf8(final String text) {
            return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }
    }
}
