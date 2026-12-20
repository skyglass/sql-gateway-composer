package net.skycomposer.sgc.database.spi;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Reads the committed transactions of a schema from the database's own log (ADR-160, ADR-213): every row change,
 * also one made directly on the database and not through the gateway, with the mark of the session that committed it
 * (ADR-212). A provider whose database may be the reference of a captured replicable schema, or a database of an
 * exclusive replicable virtual schema that the gateway watches for direct writes, implements it.
 */
public interface NativeTransactionLogReader {

    /**
     * Opens a session of the capture login; nothing is created until {@link CaptureSession#start()}.
     *
     * @param endpoint     the database
     * @param captureLogin the gateway's capture login, which may read the database's log and nothing else
     * @param capture      the schema and the name of its capture
     * @return the session
     * @throws ProviderException when the database refuses the login
     */
    CaptureSession open(ProviderEndpoint endpoint, LoginCredentials captureLogin, Capture capture)
            throws ProviderException;

    /** One capture login's session on one capture; used by one thread at a time. */
    interface CaptureSession extends AutoCloseable {
        /**
         * Starts the capture when it is not started yet; two instances may start it at once.
         *
         * @throws ProviderException when the database refuses it
         */
        void start() throws ProviderException;

        /**
         * Reads the transactions committed after the acknowledged position, without acknowledging them, so that the
         * next read, also after a restart, delivers them again until {@link #acknowledge(String)}.
         *
         * @param maxChanges about how many row changes to read; whole transactions are read, so a large one may pass it
         * @return the complete transactions that changed the schema's tables, in commit order
         * @throws ProviderException when the database refuses it, as when the capture was lost
         */
        List<CapturedTransaction> read(int maxChanges) throws ProviderException;

        /**
         * Acknowledges every transaction up to a position, which is then never delivered again.
         *
         * @param position the position of a transaction a read delivered
         * @throws ProviderException when the database refuses it
         */
        void acknowledge(String position) throws ProviderException;

        /**
         * @return whether the capture runs, and how much of the database's log it keeps
         * @throws ProviderException when the database cannot answer
         */
        CaptureHealth health() throws ProviderException;

        /**
         * @return a fingerprint of the schema's tables and columns, which changes with every table change, so that a
         *         change the log does not report is seen by comparing it
         * @throws ProviderException when the database cannot answer
         */
        String structure() throws ProviderException;

        /**
         * Stops the capture and removes what {@link #start()} created; the database keeps no log for it afterwards.
         *
         * @throws ProviderException when the database refuses it
         */
        void stop() throws ProviderException;

        @Override
        void close();
    }

    /**
     * A schema and the name of its capture.
     *
     * @param schema the captured schema
     * @param name   the capture's name, unique in the database
     */
    record Capture(String schema, String name) {
        private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

        /** Validates the names, which reach the database's statements. */
        public Capture {
            requireIdentifier(schema, "schema");
            requireIdentifier(name, "name");
        }

        private static void requireIdentifier(final String value, final String what) {
            Objects.requireNonNull(value, what + " must not be null");
            if (!IDENTIFIER.matcher(value).matches()) {
                throw new IllegalArgumentException("The capture's " + what + " '" + value
                        + "' is not a lower-case identifier of at most 63 letters, digits, and underscores.");
            }
        }
    }

    /**
     * A committed transaction.
     *
     * @param position   its position in the database's log, which {@link CaptureSession#acknowledge(String)} takes
     * @param commitTime when it was committed
     * @param mark       the mark of the session that committed it, empty for a session without one
     * @param changes    its row changes in the schema, in order
     */
    record CapturedTransaction(String position, Instant commitTime, Optional<String> mark,
            List<CapturedChange> changes) {
        /** Validates the transaction and copies its changes. */
        public CapturedTransaction {
            Objects.requireNonNull(position, "position must not be null");
            Objects.requireNonNull(commitTime, "commitTime must not be null");
            Objects.requireNonNull(mark, "mark must not be null");
            changes = List.copyOf(changes);
        }

        /**
         * @param ownMark the mark of the gateway's own sessions
         * @return whether a session with that mark committed it
         */
        public boolean madeBy(final String ownMark) {
            return this.mark.filter(ownMark::equals).isPresent();
        }
    }

    /** What a row change did. */
    enum ChangeKind {
        /** a row was added; its values are the new row */
        INSERT,
        /** a row was changed; its values are the new row */
        UPDATE,
        /** a row was removed; its values are the row's key */
        DELETE,
        /** every row of the table was removed; it has no values */
        TRUNCATE
    }

    /**
     * One row change.
     *
     * @param kind   what it did
     * @param schema the table's schema
     * @param table  the table's name
     * @param values its column values, in the table's order; a large value that did not change may be left out
     */
    record CapturedChange(ChangeKind kind, String schema, String table, List<CapturedValue> values) {
        /** Validates the change and copies its values. */
        public CapturedChange {
            Objects.requireNonNull(kind, "kind must not be null");
            Objects.requireNonNull(schema, "schema must not be null");
            Objects.requireNonNull(table, "table must not be null");
            values = Collections.unmodifiableList(new ArrayList<>(values));
        }
    }

    /**
     * A column's value.
     *
     * @param column the column's name
     * @param text   the value as the database writes it as text, {@code null} for SQL {@code NULL}
     */
    record CapturedValue(String column, String text) {
        /** Validates the value. */
        public CapturedValue {
            Objects.requireNonNull(column, "column must not be null");
        }
    }

    /** Whether a capture runs. */
    enum CaptureState {
        /** it runs and keeps the log it has not delivered */
        ACTIVE,
        /** the database dropped the log it kept, past its bound; the database needs a new baseline */
        LOST,
        /** it was not started, or it was stopped */
        MISSING
    }

    /**
     * A capture's health.
     *
     * @param state         whether it runs
     * @param retainedBytes how many bytes of the database's log it keeps; 0 unless it is active
     */
    record CaptureHealth(CaptureState state, long retainedBytes) {
        /** Validates the health. */
        public CaptureHealth {
            Objects.requireNonNull(state, "state must not be null");
        }
    }
}
