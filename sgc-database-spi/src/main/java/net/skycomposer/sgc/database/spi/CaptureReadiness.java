package net.skycomposer.sgc.database.spi;

import java.util.List;
import java.util.Objects;

/**
 * Checks before a capture starts that the database can capture a schema (ADR-212, ADR-213), so that a captured
 * replicable schema starts only on a working capture, and names each problem with what to do about it.
 */
public interface CaptureReadiness {
    /**
     * @param endpoint     the database
     * @param captureLogin the gateway's capture login
     * @param capture      the schema and the name of its capture
     * @return every problem found; empty when the capture can start
     * @throws ProviderException when the database refuses the login or cannot answer
     */
    List<CaptureProblem> check(ProviderEndpoint endpoint, LoginCredentials captureLogin,
            NativeTransactionLogReader.Capture capture) throws ProviderException;

    /** What keeps a capture from working. */
    enum CaptureProblemKind {
        /** the database writes no log a capture can read */
        LOGICAL_DECODING_OFF,
        /** the capture login may not read the database's log */
        NO_RIGHT_TO_CAPTURE,
        /** a capture nobody reads would keep the database's log without a bound */
        UNBOUNDED_LOG_RETENTION,
        /** what the capture reads from is missing, and the capture login may not create it */
        PUBLICATION_MISSING,
        /** a table has no key, so its updates and deletes cannot be captured */
        TABLE_WITHOUT_KEY
    }

    /**
     * One problem.
     *
     * @param kind    what it is
     * @param subject what it is about: the setting, the login, or the table
     * @param message what happened and what to do, with its error code
     */
    record CaptureProblem(CaptureProblemKind kind, String subject, String message) {
        /** Validates the problem. */
        public CaptureProblem {
            Objects.requireNonNull(kind, "kind must not be null");
            Objects.requireNonNull(subject, "subject must not be null");
            Objects.requireNonNull(message, "message must not be null");
        }
    }
}
