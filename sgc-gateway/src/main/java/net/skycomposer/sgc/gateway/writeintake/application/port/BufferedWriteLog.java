package net.skycomposer.sgc.gateway.writeintake.application.port;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;

/**
 * The write log of the buffered schemas (ADR-149, GH-54's format): it gathers asynchronous transactions of any schemas
 * into a batch, writes the batch as one immutable object in object storage, and commits the batch's metadata in the
 * instance group, which gives each transaction its position in its schema's log in commit order. Intake opens no
 * connection to the database on this path.
 */
@Port
public interface BufferedWriteLog {

    /**
     * @param transaction an asynchronous transaction that passed the intake checks
     * @return completes with its acceptance once its batch is in object storage and its metadata committed in the
     *         instance group, a resend of a logged key with the first acceptance; fails when its batch was not logged,
     *         and then nothing of it is in the log
     */
    CompletableFuture<BufferAcceptance> append(AsynchronousTransaction transaction);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  a position of the schema's log
     * @return completes once the applier committed the schema's log up to the position, as far as this instance knows
     *         from the instance group; a caller that stops waiting cancels it
     */
    CompletableFuture<Void> appliedUpTo(String reference, String schema, long position);

    /**
     * @param reference the reference of the client's session
     * @param asked     a transaction ID or idempotency key
     * @return the transactions of the reference that carry it, of the last 100,000 the instance group remembers, in
     *         the order of their schemas and positions
     */
    List<KnownTransaction> known(String reference, String asked);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the position up to which the applier committed the schema's log, as the instance group tells this instance
     */
    long appliedPosition(String reference, String schema);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  a transaction's position
     * @return what the apply recorded of the transaction with its commit, empty when it is not applied or no longer kept
     */
    Optional<RecordedOutcome> outcome(String reference, String schema, long position);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  a transaction's position
     * @return completes with what the apply recorded of the transaction once the instance group tells this instance; a
     *         caller that stops waiting cancels it
     */
    default CompletableFuture<RecordedOutcome> outcomeRecorded(final String reference, final String schema,
            final long position) {
        return outcome(reference, schema, position).map(CompletableFuture::completedFuture)
                .orElseGet(CompletableFuture::new);
    }
}
