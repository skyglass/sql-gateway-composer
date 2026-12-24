package net.skycomposer.sgc.gateway.writeintake.application.service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousOutcome;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.OutcomeReport;

/**
 * Tells a client the outcome of its asynchronous transactions by transaction ID or idempotency key
 * ({@code uc~write-intake.asynchronous-outcome-reporter~1}): from the instance group only, on any instance, for schemas
 * its role may use, a key only to the role that wrote it; with a wait, it answers once every transaction it shows is
 * applied or a dead letter, or after the wait, holding no connection.
 */
@ApplicationService
@Service
public class AsynchronousOutcomeReporterUseCase {
    private final BufferedWriteLog log;
    private final Duration longestWait;

    /**
     * @param log         the buffered write log in the instance group
     * @param longestWait the longest wait a client may ask for, the read-your-writes timeout
     */
    public AsynchronousOutcomeReporterUseCase(final BufferedWriteLog log,
            @Value("${sgc.gateway.buffer.read-your-writes-timeout:5s}") final Duration longestWait) {
        this.log = log;
        this.longestWait = longestWait;
    }

    /**
     * What the client's session tells about itself.
     *
     * @param role          the role it runs as
     * @param inTransaction whether it is inside a transaction
     * @param usable        the schemas of those asked about that its role may use
     */
    public record AskingSession(String role, boolean inTransaction, Set<String> usable) {
        /** Copies the schemas. */
        public AskingSession {
            usable = Set.copyOf(usable);
        }
    }

    /**
     * @param reference the reference of the client's session
     * @param asked     the transaction ID or idempotency key the client asked for
     * @param wait      the wait the client asked for, as it wrote it
     * @param session   asks the client's own session about itself and the given schemas
     * @return the outcomes the client may see, or why it may not ask
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    public OutcomeReport report(final String reference, final String asked, final Optional<String> wait,
            final Function<Set<String>, AskingSession> session) {
        Optional<Duration> waiting = Optional.empty();
        if (wait.isPresent()) {
            waiting = OutcomeReport.wait(wait.get(), this.longestWait);
            if (waiting.isEmpty()) {
                return OutcomeReport.invalidWait(wait.get());
            }
        }
        final List<KnownTransaction> known = this.log.known(reference, asked);
        if (known.isEmpty()) {
            return new OutcomeReport.Listed(List.of());
        }
        final AskingSession asking = session.apply(known.stream().map(KnownTransaction::schema)
                .collect(Collectors.toUnmodifiableSet()));
        if (asking.inTransaction()) {
            return OutcomeReport.insideATransaction();
        }
        final List<KnownTransaction> visible = known.stream()
                .filter(transaction -> transaction.visibleTo(asked, asking.role(), asking.usable())).toList();
        waiting.ifPresent(duration -> awaitApplied(visible, duration));
        return new OutcomeReport.Listed(visible.stream().map(this::outcome).toList());
    }

    private AsynchronousOutcome outcome(final KnownTransaction transaction) {
        return AsynchronousOutcome.of(transaction,
                this.log.appliedPosition(transaction.reference(), transaction.schema()),
                this.log.outcome(transaction.reference(), transaction.schema(), transaction.position()));
    }

    /**
     * @param reference     the reference of the client's session
     * @param transactionId a dead letter's transaction ID
     * @return the transaction ID of its retry; empty when it was not retried
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    public Optional<String> retriedAs(final String reference, final String transactionId) {
        return this.log.known(reference, net.skycomposer.sgc.gateway.DeadLetterRetries.retryKey(transactionId)).stream()
                .map(KnownTransaction::transactionId).findFirst();
    }

    private void awaitApplied(final List<KnownTransaction> transactions, final Duration wait) {
        final List<CompletableFuture<Void>> applied = transactions.stream()
                .map(transaction -> this.log.appliedUpTo(transaction.reference(), transaction.schema(),
                        transaction.position()))
                .toList();
        try {
            CompletableFuture.allOf(applied.toArray(CompletableFuture[]::new)).get(wait.toNanos(),
                    TimeUnit.NANOSECONDS);
        } catch (final TimeoutException | ExecutionException _) {
            // answered with the state it has now
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            applied.forEach(future -> future.cancel(false));
        }
    }
}
