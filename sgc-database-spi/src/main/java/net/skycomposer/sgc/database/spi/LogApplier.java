package net.skycomposer.sgc.database.spi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Applies a buffered schema's write log to its reference database in batches (ADR-149, ADR-210): many log
 * transactions in one database transaction, each in a savepoint of its own, with the applied position and the fence of
 * the leader's term in the same commit. A provider without it buffers nothing.
 */
public interface LogApplier {

    /**
     * @param endpoint    the reference database
     * @param login       the gateway's apply login, which acts for no one
     * @param applySchema the schema of the apply tables, which the DBA created for the apply login
     * @return a session that applies batches, one at a time
     * @throws ProviderException when the database refuses the login or the apply schema is missing
     */
    ApplySession open(ProviderEndpoint endpoint, LoginCredentials login, String applySchema) throws ProviderException;

    /** One apply login's session: one batch at a time. */
    interface ApplySession extends AutoCloseable {
        /**
         * Creates the apply tables when they are missing and gives a schema its position 0 when it has none.
         *
         * @param schema the buffered schema
         * @return the schema's applied position
         * @throws ProviderException when the database refuses it
         */
        long position(String schema) throws ProviderException;

        /**
         * Reads a schema's applied position as it is committed now, without creating anything, and ends the read's
         * transaction, so a read routed to this database right after includes at least this position.
         *
         * @param schema the schema
         * @return the schema's applied position, 0 when it has none
         * @throws ProviderException when the database refuses it
         */
        default long appliedPosition(final String schema) throws ProviderException {
            return position(schema);
        }

        /**
         * Applies a batch in one database transaction: first the fence of the leader's term, then each member after the
         * applied position in a savepoint of its own; a data error rolls the member back to its savepoint and keeps it
         * as a dead letter, a conflict commits the members before it and stops; the position moves to the last
         * committed member in the same commit.
         *
         * @param batch the batch
         * @return what its members did
         * @throws ProviderException when it failed as a whole, a lost connection or a failed commit; then nothing of it
         *                           was committed and the batch is retried
         */
        BatchApplied apply(Batch batch) throws ProviderException;

        /**
         * Asks the database, in the apply login's own session, which of the schemas it may still use; a schema that no
         * longer exists is not usable.
         *
         * @param schemas the buffered schemas to ask about
         * @return the schemas the apply login may use
         * @throws ProviderException when the database refuses the question
         */
        java.util.Set<String> usable(java.util.Set<String> schemas) throws ProviderException;

        /**
         * Reads the outcomes the apply schema kept with each commit after a position, so that a report the instance
         * group never received is made good by the next one (ADR-210).
         *
         * @param schema the buffered schema
         * @param after  the applied position the instance group knows
         * @return the outcomes of the transactions after it, in position order
         * @throws ProviderException when the database refuses the question
         */
        default List<TransactionOutcome> outcomes(final String schema, final long after) throws ProviderException {
            return List.of();
        }

        /**
         * @param schema        the schema whose log the transaction is in
         * @param transactionId the transaction's ID
         * @return the transaction as this database kept it as a dead letter, with its writes and their values; empty
         *         when the database kept no dead letter of it
         * @throws ProviderException when the database cannot answer
         */
        default java.util.Optional<Member> deadLetter(final String schema, final String transactionId)
                throws ProviderException {
            return java.util.Optional.empty();
        }

        /**
         * @param schema the schema whose dead letters to delete
         * @param before the time before which a dead letter failed to be deleted
         * @return the positions of the dead letters it deleted
         * @throws ProviderException when the database cannot answer
         */
        default List<Long> deleteDeadLetters(final String schema, final java.time.Instant before)
                throws ProviderException {
            return List.of();
        }

        /**
         * @param schema the schema
         * @param before the time before which a dead letter failed to be counted
         * @return how many dead letters of the schema failed before the time
         * @throws ProviderException when the database cannot answer
         */
        default long countDeadLetters(final String schema, final java.time.Instant before) throws ProviderException {
            return 0;
        }

        @Override
        void close();
    }

    /**
     * A batch of a schema's log transactions.
     *
     * @param schema  the buffered schema
     * @param term    the leader's term, the fence
     * @param members the log transactions, in position order, at least one
     * @param asOwner whether its writes run as the schema's owner role, as the writes of an exclusive replicable
     *                virtual schema do, so a structure change creates what the owner role owns (ADR-154)
     * @param maxChangedRows the most rows one log transaction may change; one that changes more is kept as a dead
     *                letter, as a failing one is
     */
    record Batch(String schema, long term, List<Member> members, boolean asOwner, long maxChangedRows,
            boolean followsReference) {
        /**
         * A batch of a database that decides its members' outcomes itself.
         *
         * @param schema         the buffered schema
         * @param term           the leader's term, the fence
         * @param members        the log transactions, in position order, at least one
         * @param asOwner        whether its writes run as the schema's owner role
         * @param maxChangedRows the most rows one member may change
         */
        public Batch(final String schema, final long term, final List<Member> members, final boolean asOwner,
                final long maxChangedRows) {
            this(schema, term, members, asOwner, maxChangedRows, false);
        }

        /**
         * A batch whose writes run as the apply login.
         *
         * @param schema  the buffered schema
         * @param term    the leader's term, the fence
         * @param members the log transactions, in position order, at least one
         */
        public Batch(final String schema, final long term, final List<Member> members) {
            this(schema, term, members, false);
        }

        /**
         * A batch without a limit of changed rows.
         *
         * @param schema  the buffered schema
         * @param term    the leader's term, the fence
         * @param members the log transactions, in position order, at least one
         * @param asOwner whether its writes run as the schema's owner role
         */
        public Batch(final String schema, final long term, final List<Member> members, final boolean asOwner) {
            this(schema, term, members, asOwner, Long.MAX_VALUE);
        }

        /** Validates the batch and copies its members. */
        public Batch {
            Objects.requireNonNull(schema, "schema must not be null");
            members = List.copyOf(members);
            if (members.isEmpty()) {
                throw new IllegalArgumentException("A batch holds at least one log transaction.");
            }
            if (maxChangedRows < 1) {
                throw new IllegalArgumentException("A batch's limit of changed rows must be positive.");
            }
        }
    }

    /**
     * One log transaction of a batch.
     *
     * @param position       its position in the schema's log
     * @param transactionId  its ID
     * @param idempotencyKey the client's key, empty for none
     * @param searchPath     the session's {@code search_path} at intake, as the database writes it
     * @param writes         its writes, in order
     * @param deadLetter     why the gateway keeps it as a dead letter without running it, as a deadline that passed;
     *                       empty for a member to apply
     * @param expiry         the deadline after which the database keeps it as a dead letter at its turn instead of
     *                       running it, also when its batch waited on a lock; empty for a member without a deadline
     */
    record Member(long position, String transactionId, Optional<String> idempotencyKey, String searchPath,
            List<Write> writes, Optional<DeadLetter> deadLetter, Optional<Expiry> expiry) {
        /**
         * A member to apply.
         *
         * @param position       its position in the schema's log
         * @param transactionId  its ID
         * @param idempotencyKey the client's key, empty for none
         * @param searchPath     the session's {@code search_path} at intake, as the database writes it
         * @param writes         its writes, in order
         */
        public Member(final long position, final String transactionId, final Optional<String> idempotencyKey,
                final String searchPath, final List<Write> writes) {
            this(position, transactionId, idempotencyKey, searchPath, writes, Optional.empty());
        }

        /**
         * A member without a deadline.
         *
         * @param position       its position in the schema's log
         * @param transactionId  its ID
         * @param idempotencyKey the client's key, empty for none
         * @param searchPath     the session's {@code search_path} at intake, as the database writes it
         * @param writes         its writes, in order
         * @param deadLetter     why the gateway keeps it as a dead letter without running it; empty to apply it
         */
        public Member(final long position, final String transactionId, final Optional<String> idempotencyKey,
                final String searchPath, final List<Write> writes, final Optional<DeadLetter> deadLetter) {
            this(position, transactionId, idempotencyKey, searchPath, writes, deadLetter, Optional.empty());
        }

        /** Validates the member and copies its writes. */
        public Member {
            Objects.requireNonNull(deadLetter, "deadLetter must not be null");
            Objects.requireNonNull(expiry, "expiry must not be null");
            Objects.requireNonNull(transactionId, "transactionId must not be null");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
            Objects.requireNonNull(searchPath, "searchPath must not be null");
            writes = List.copyOf(writes);
        }
    }

    /**
     * The deadline of a member: once it passed, the database keeps the member as the given dead letter at its turn
     * instead of running it.
     *
     * @param deadline   the last moment the member may still run
     * @param deadLetter the dead letter it is kept as after it
     */
    record Expiry(java.time.Instant deadline, DeadLetter deadLetter) {
        /** Validates the expiry. */
        public Expiry {
            Objects.requireNonNull(deadline, "deadline must not be null");
            Objects.requireNonNull(deadLetter, "deadLetter must not be null");
        }
    }

    /**
     * Why the gateway keeps a member as a dead letter without running it.
     *
     * @param sqlState the dead letter's SQLSTATE
     * @param message  its message, with its error code and mitigation
     */
    record DeadLetter(String sqlState, String message) {
        /** Validates the dead letter. */
        public DeadLetter {
            requireSqlState(sqlState);
            Objects.requireNonNull(message, "message must not be null");
        }
    }

    /**
     * One write.
     *
     * @param sql        the statement as the client sent it
     * @param parameters the text values of its parameters, {@code null} for SQL {@code NULL}
     */
    record Write(String sql, List<String> parameters) {
        /** Validates the write and copies its parameters, which may be {@code null}. */
        public Write {
            Objects.requireNonNull(sql, "sql must not be null");
            parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
        }
    }

    /** What a member's apply did. */
    enum Outcome {
        /** its writes were committed */
        APPLIED,
        /** the database refused it; it was rolled back to its savepoint and kept as a dead letter */
        DEAD_LETTER,
        /** it was applied before; nothing of it ran */
        ALREADY_APPLIED
    }

    /**
     * What one member did.
     *
     * @param position    its position
     * @param outcome     what happened to it
     * @param changedRows the rows its writes changed
     * @param sqlState    the database's SQLSTATE of a dead letter, empty otherwise
     * @param message     the database's message of a dead letter, empty otherwise
     * @param rowCounts   the rows each of its statements changed, in order; empty when nothing of it ran
     */
    record MemberApplied(long position, Outcome outcome, long changedRows, Optional<String> sqlState,
            Optional<String> message, List<Long> rowCounts) {
        /** Validates the result and copies the row counts. */
        public MemberApplied {
            Objects.requireNonNull(outcome, "outcome must not be null");
            requireSqlState(sqlState);
            Objects.requireNonNull(message, "message must not be null");
            rowCounts = List.copyOf(rowCounts);
        }

        /**
         * A result without row counts per statement.
         *
         * @param position    its position
         * @param outcome     what happened to it
         * @param changedRows the rows its writes changed
         * @param sqlState    the database's SQLSTATE of a dead letter, empty otherwise
         * @param message     the database's message of a dead letter, empty otherwise
         */
        public MemberApplied(final long position, final Outcome outcome, final long changedRows,
                final Optional<String> sqlState, final Optional<String> message) {
            this(position, outcome, changedRows, sqlState, message, List.of());
        }

        /** @return how many of its statements changed no row */
        public long unchangedWrites() {
            return this.outcome == Outcome.APPLIED ? this.rowCounts.stream().filter(count -> count == 0).count() : 0;
        }
    }

    /**
     * What an applied or dead-lettered log transaction did, as the apply schema and the instance group keep it: no
     * bound value and no message of the database, only positions, IDs, keys, and counts.
     *
     * @param position       its position in its schema's log
     * @param transactionId  its ID
     * @param idempotencyKey the client's key, empty for none
     * @param rowCounts      the rows each of its statements changed, in order; empty for a dead letter
     * @param sqlState       the database's SQLSTATE of a dead letter, empty when it was applied
     */
    record TransactionOutcome(long position, String transactionId, Optional<String> idempotencyKey,
            List<Long> rowCounts, Optional<String> sqlState) {
        /** Validates the outcome and copies the row counts. */
        public TransactionOutcome {
            Objects.requireNonNull(transactionId, "transactionId must not be null");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
            requireSqlState(sqlState);
            rowCounts = List.copyOf(rowCounts);
        }

    }

    /** Why a batch stopped before its end. */
    enum StopKind {
        /** a conflict ({@code 40001}, {@code 40P01}) at the member; it and the ones after it run again */
        CONFLICT,
        /** a newer leader wrote the schema's position; nothing was committed */
        FENCED,
        /**
         * a database that follows its reference refused the member, which the reference applied; nothing of it was
         * kept, and the next run tries it again
         */
        REFUSED
    }

    /**
     * A stop before the batch's end.
     *
     * @param kind     why it stopped
     * @param position the member it stopped at, the next run starts there
     * @param detail   the database's SQLSTATE and message of a conflict, the newer term of a fence, the SQLSTATE of a
     *                 refusal
     */
    record Stop(StopKind kind, long position, String detail) {
        /** Validates the stop. */
        public Stop {
            Objects.requireNonNull(kind, "kind must not be null");
            Objects.requireNonNull(detail, "detail must not be null");
        }
    }

    /**
     * What a batch did.
     *
     * @param members    what each member before the stop did, in position order
     * @param stop       why it stopped before its end, if it did
     * @param position   the schema's applied position after the batch
     * @param commitTime how long its commit took, zero when nothing was committed
     */
    record BatchApplied(List<MemberApplied> members, Optional<Stop> stop, long position, Duration commitTime) {
        /** Validates the result and copies its members. */
        public BatchApplied {
            members = List.copyOf(members);
            Objects.requireNonNull(stop, "stop must not be null");
            Objects.requireNonNull(commitTime, "commitTime must not be null");
        }
    }

    private static void requireSqlState(final Object sqlState) {
        Objects.requireNonNull(sqlState, "sqlState must not be null");
    }
}
