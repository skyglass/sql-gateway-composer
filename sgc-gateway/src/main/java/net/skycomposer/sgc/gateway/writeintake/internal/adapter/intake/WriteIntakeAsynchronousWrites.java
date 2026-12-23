package net.skycomposer.sgc.gateway.writeintake.internal.adapter.intake;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousWriteAcceptorUseCase;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal;
import net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark;

/**
 * Serves the statement intake's asynchronous writes with the write intake's acceptor (ADR-149): each write is one
 * transaction, and its answer reports 0 rows and the warning {@code W-SGC-96} with the transaction's ID, because its
 * rows are known only at apply.
 */
@PrimaryAdapter
@Component
class WriteIntakeAsynchronousWrites implements AsynchronousWrites {
    private static final String SYSTEM_ERROR = "58000";
    /** PostgreSQL's {@code sqlclient_unable_to_establish_sqlconnection}: the object storage does not answer. */
    private static final String UNREACHABLE = "08001";
    private static final String LIMIT_EXCEEDED = "54000";

    /** The time a session waited for its own asynchronous writes, by its outcome {@code applied} or {@code late}. */
    static final String READ_YOUR_WRITES_WAIT = "sgc.gateway.buffer.read-your-writes.wait";

    /** The transactions refused under an idempotency key of another one, by reference and schema. */
    static final String REFUSED_RESENDS = "sgc.gateway.buffer.refused-resends";

    /** The producers' writes refused out of sequence, from a fenced epoch, or beyond the in-flight limit. */
    static final String PRODUCER_REFUSALS = "sgc.gateway.buffer.producer-refusals";

    private final AsynchronousWriteAcceptorUseCase acceptor;
    private final MeterRegistry registry;
    private final java.time.Clock clock = java.time.Clock.systemUTC();

    WriteIntakeAsynchronousWrites(final AsynchronousWriteAcceptorUseCase acceptor, final MeterRegistry registry) {
        this.acceptor = acceptor;
        this.registry = registry;
    }

    // [impl -> dsn~synchronous-transaction-applied-alone~1]
    @Override
    public boolean awaitApplied(final String reference, final String schema, final long position,
            final Duration timeout) {
        final long start = System.nanoTime();
        final CompletableFuture<Void> applied = this.acceptor.appliedUpTo(reference, schema, position);
        boolean inTime;
        try {
            applied.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            inTime = true;
        } catch (final TimeoutException | ExecutionException _) {
            inTime = false;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            inTime = false;
        } finally {
            applied.cancel(false);
        }
        Timer.builder(READ_YOUR_WRITES_WAIT).description("The time a session waited for its own asynchronous writes")
                .tag("outcome", inTime ? "applied" : "late").register(this.registry)
                .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return inTime;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Optional<Outcome> awaitOutcome(final String reference, final String schema, final long position,
            final Duration timeout) {
        final CompletableFuture<net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome> recorded =
                this.acceptor.outcomeRecorded(reference, schema, position);
        try {
            final net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome outcome = recorded
                    .get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return Optional.of(new Outcome(outcome.rowCounts(), outcome.sqlState()));
        } catch (final TimeoutException | ExecutionException _) {
            recorded.cancel(false);
            return Optional.empty();
        } catch (final InterruptedException _) {
            recorded.cancel(false);
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    // [impl -> dsn~buffered-asynchronous-writes~1]
    @Override
    public Appended append(final AsynchronousTransaction write) {
        final Optional<IntakeRefusal> full = this.acceptor.backlogRefusal(write.reference(), write.schema());
        if (full.isPresent()) {
            return Appended.refused(new GatewayAnswer.Refused(full.get().sqlState(), full.get().message()));
        }
        final net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction transaction =
                new net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction(write.reference(),
                        write.schema(), write.writes().stream().map(each -> new net.skycomposer.sgc.gateway.writeintake
                                .domain.AsynchronousTransaction.Write(each.sql(), each.parameters(), each.decided())).toList(),
                write.idempotencyKey(), searchPath(write.searchPath().schemas()), write.role(),
                write.producer().map(producer -> new ProducerMark(producer.name(), producer.epoch(),
                        producer.sequence())),
                write.deadline().map(this.clock.instant()::plus), write.answered(), write.logIdentity());
        final BufferAcceptance accepted;
        try {
            accepted = this.acceptor.accept(transaction).join();
        } catch (final CompletionException | CancellationException failed) {
            final Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            return Appended.refused(new GatewayAnswer.Refused(failureState(cause), String.valueOf(cause.getMessage())));
        }
        final Optional<IntakeRefusal> refusal = accepted.refusal();
        if (refusal.isPresent() && refusal.get().check().startsWith("producer-")) {
            Counter.builder(PRODUCER_REFUSALS).description("Producer writes refused out of sequence, from a fenced "
                    + "epoch, or beyond the in-flight limit").tag("reference", write.reference())
                    .tag("schema", write.schema()).tag("reason", refusal.get().check()).register(this.registry)
                    .increment();
            return Appended.refused(new GatewayAnswer.Refused(refusal.get().sqlState(), refusal.get().message()));
        }
        if (refusal.isPresent() && "log-ended".equals(refusal.get().check())) {
            return Appended.refused(new GatewayAnswer.Refused(refusal.get().sqlState(), refusal.get().message()));
        }
        if (refusal.isPresent()) {
            Counter.builder(REFUSED_RESENDS).description("Transactions refused under an idempotency key of another one")
                    .tag("reference", write.reference()).tag("schema", write.schema()).register(this.registry)
                    .increment();
            return Appended.refused(new GatewayAnswer.Refused(refusal.get().sqlState(), refusal.get().message()));
        }
        return new Appended(new GatewayAnswer.Accepted(AsynchronousWrites.commandTag(write.writes().getFirst().sql()),
                warning(accepted, write.schema())), Optional.of(accepted.transactionId()), accepted.position());
    }

    private static String warning(final BufferAcceptance accepted, final String schema) {
        return ErrorMessage.warning("W-SGC-96")
                .message(accepted.resend()
                        ? "The transaction {{id}} was in the write log of the schema {{schema}} already: this resend "
                                + "of its idempotency key adds nothing, and the gateway applies it once."
                        : "The transaction {{id}} is in the write log of the schema {{schema}}: the gateway applies it "
                                + "to the database later, and its rows are not counted.",
                        accepted.transactionId(), schema)
                .mitigation("Write synchronously (/* sgc: sync */) when the client needs the row count or reads the "
                        + "rows at once.")
                .toString();
    }

    /**
     * @param cause why the write log did not take a transaction
     * @return its SQLSTATE: a limit, a retryable connection failure while the object storage does not answer, or a
     *         system error
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    static String failureState(final Throwable cause) {
        if (cause instanceof IllegalArgumentException) {
            return LIMIT_EXCEEDED;
        }
        for (Throwable each = cause; each != null; each = each.getCause()) {
            if (each instanceof net.skycomposer.sgc.storage.ObjectStorageUnavailableException unavailable
                    && unavailable.reason() == net.skycomposer.sgc.storage.ObjectStorage.BucketState.UNREACHABLE) {
                return UNREACHABLE;
            }
        }
        return SYSTEM_ERROR;
    }

    private static String searchPath(final List<String> schemas) {
        return schemas.stream().map(schema -> "\"" + schema.replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(", "));
    }
}
