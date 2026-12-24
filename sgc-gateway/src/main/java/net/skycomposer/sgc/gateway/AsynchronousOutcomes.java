package net.skycomposer.sgc.gateway;

import java.util.List;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.GatewayAnswer;

/**
 * The outcomes of asynchronous transactions, which the write intake owns: the statement intake answers
 * {@code SHOW GATEWAY OUTCOME} with it, and the write intake implements it, so neither module depends on the other.
 */
public interface AsynchronousOutcomes {
    /** The columns of the answer. */
    List<String> COLUMNS = List.of("schema", "position", "transaction_id", "state", "row_counts", "sqlstate",
            "error_code", "retried_as");

    /**
     * @param reference the reference of the client's session
     * @param asked     the transaction ID or idempotency key the client asked for
     * @param wait      the wait the client asked for, as it wrote it, such as {@code 1 s}
     * @param access    the client's own session, which tells its role and the schemas it may use
     * @return one row per transaction the client may see, or the refusal of the statement
     */
    GatewayAnswer outcome(String reference, String asked, Optional<String> wait, ClientSessionAccess access);
}
