package net.skycomposer.sgc.gateway;

import java.util.List;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LogApplier;

/**
 * The retry of a dead letter of the transaction log, which the log apply owns: the statement intake answers
 * {@code RETRY GATEWAY DEAD LETTER} with it and admits and appends the retry's writes as the client's own, so neither
 * module depends on the other.
 */
public interface DeadLetterRetries {
    /**
     * @param transactionId the dead letter's transaction ID
     * @return the idempotency key of its retry, the same for every retry, so a second one adds nothing
     */
    static String retryKey(final String transactionId) {
        return "sgc-retry:" + transactionId;
    }

    /**
     * @param reference     the reference of the administrator's session
     * @param transactionId the dead letter's transaction ID
     * @param login         the administrator's own login, which the retry is logged with
     * @param writes        admits the retry's writes as the administrator's own and appends them to the schema's log
     * @return the answer that names the retry's transaction ID, or the refusal
     */
    GatewayAnswer retry(String reference, String transactionId, String login, RetryWrites writes);

    /** Admits a retry's writes as the administrator's own writes into the schema, and appends them as one transaction. */
    @FunctionalInterface
    interface RetryWrites {
        /**
         * @param schema         the schema the dead letter wrote
         * @param searchPath     the search path the dead letter's writes ran with
         * @param writes         the dead letter's writes, with their values
         * @param idempotencyKey the retry's key
         * @return the append, or the refusal the administrator's own write would get
         */
        AsynchronousWrites.Appended append(String schema, String searchPath, List<LogApplier.Write> writes,
                String idempotencyKey);
    }
}
