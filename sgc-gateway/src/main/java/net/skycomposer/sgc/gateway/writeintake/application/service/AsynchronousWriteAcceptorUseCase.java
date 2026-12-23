package net.skycomposer.sgc.gateway.writeintake.application.service;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferBacklogs;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferableSchemas;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousWriteAcceptanceDomainService;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal;

/**
 * Takes a client's asynchronous writes into the gateway's write log (ADR-149): it decides whether a schema that the
 * gateway has not buffered before may take them, before the gateway registers it, and appends each transaction to the
 * write log, which answers it once it is durable there.
 */
@ApplicationService
@Service
public class AsynchronousWriteAcceptorUseCase {
    private static final String CHECK = "registration";

    private final BufferableSchemas schemas;
    private final BufferedWriteLog log;
    private final BufferBacklogs backlogs;
    private final long maxBacklog;
    private final AsynchronousWriteAcceptanceDomainService acceptance = new AsynchronousWriteAcceptanceDomainService();

    AsynchronousWriteAcceptorUseCase(final BufferableSchemas schemas, final BufferedWriteLog log,
            final BufferBacklogs backlogs, @Value("${sgc.gateway.buffer.max-backlog:100000}") final long maxBacklog) {
        this.schemas = schemas;
        this.log = log;
        this.backlogs = backlogs;
        this.maxBacklog = maxBacklog;
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema a new asynchronous transaction writes
     * @return the retryable refusal while the schema's backlog is full; empty when the log takes it
     */
    public Optional<IntakeRefusal> backlogRefusal(final String reference, final String schema) {
        return this.acceptance.backlogRefusal(schema, this.backlogs.backlog(reference, schema), this.maxBacklog);
    }

    /**
     * @param transaction an asynchronous transaction that passed the intake checks
     * @return completes with its acceptance once it is in its schema's write log, a resend with the first acceptance;
     *         fails when it is not in the log
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    public CompletableFuture<BufferAcceptance> accept(final AsynchronousTransaction transaction) {
        return this.log.append(transaction);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  the position of a session's last asynchronous write into the schema
     * @return completes once the schema's log is applied up to the position; the caller cancels it when it stops waiting
     */
    public CompletableFuture<Void> appliedUpTo(final String reference, final String schema, final long position) {
        return this.log.appliedUpTo(reference, schema, position);
    }

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param position  a transaction's position
     * @return completes with what the apply recorded of the transaction; a caller that stops waiting cancels it
     */
    public CompletableFuture<RecordedOutcome> outcomeRecorded(final String reference, final String schema,
            final long position) {
        return this.log.outcomeRecorded(reference, schema, position);
    }

    /**
     * @param analysis the write's analysis
     * @return why the write cannot be taken asynchronously by its form; empty when it can
     */
    public Optional<IntakeRefusal> formRefusal(final StatementAnalysis analysis) {
        return this.acceptance.refusal(analysis);
    }

    /**
     * @param reference the schema's reference
     * @param schema    a schema the gateway has not buffered before
     * @return why the schema may not take asynchronous writes; empty when the gateway may register it
     */
    public Optional<IntakeRefusal> registrationRefusal(final String reference, final String schema) {
        return switch (this.schemas.check(reference, schema)) {
            case BUFFERABLE -> Optional.empty();
            case NOT_BUFFERABLE -> Optional.of(new IntakeRefusal(CHECK, schema, "42501", ErrorMessage.error("E-SGC-98")
                    .message("The schema {{schema}} cannot take asynchronous writes: it does not exist, or the "
                            + "gateway's apply login may not write it.", schema)
                    .mitigation("Ask the DBA to create the schema and to grant the gateway's apply login the writes on "
                            + "its tables (the user guide's page \"Set up the database\"), or write synchronously.")
                    .toString()));
            case UNKNOWN -> Optional.of(new IntakeRefusal(CHECK, schema, "57P03", ErrorMessage.error("E-SGC-100")
                    .message("The gateway cannot check now whether the schema {{schema}} may take asynchronous "
                            + "writes.", schema)
                    .mitigation("Retry the transaction; if it keeps failing, ask the operator to check the reference's "
                            + "catalog login.").toString()));
        };
    }
}
