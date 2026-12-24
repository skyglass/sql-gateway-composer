package net.skycomposer.sgc.gateway.logapply.application.service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;

/**
 * Retries a dead letter of an exclusive replicable virtual schema's transaction log
 * ({@code uc~log-apply.dead-letter-retrier~1}): it finds the dead letter on the reference and appends its writes as a new transaction at the end of the log, under a
 * key derived from the dead letter, so every database applies the retry once, in log order, and a second retry adds
 * nothing. The dead letter itself is unchanged.
 */
@Service
@ApplicationService
public class DeadLetterRetrierUseCase {
    /** The command tag of a retry. */
    public static final String COMMAND = "RETRY GATEWAY DEAD LETTER";
    private static final System.Logger LOGGER = System.getLogger(DeadLetterRetrierUseCase.class.getName());

    private final ReferenceLogAppliers appliers;
    private final ExclusiveSchemaDatabases exclusives;

    /**
     * @param appliers   opens the apply sessions of the references, which keep the dead letters
     * @param exclusives the databases of each exclusive replicable virtual schema
     */
    public DeadLetterRetrierUseCase(final ReferenceLogAppliers appliers, final ExclusiveSchemaDatabases exclusives) {
        this.appliers = appliers;
        this.exclusives = exclusives;
    }

    /**
     * @param reference     the reference of the administrator's session
     * @param transactionId the dead letter's transaction ID
     * @param login         the administrator's own login
     * @param writes        admits and appends the retry's writes
     * @return the answer that names the retry's transaction ID, or the refusal
     */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    public GatewayAnswer retry(final String reference, final String transactionId, final String login,
            final DeadLetterRetries.RetryWrites writes) {
        final Optional<Found> found;
        try {
            found = find(reference, transactionId);
        } catch (final ProviderException failed) {
            return new GatewayAnswer.Refused(failed.sqlState(), failed.getMessage());
        }
        if (found.isEmpty()) {
            return new GatewayAnswer.Refused("42704", ErrorMessage.error("E-SGC-181")
                    .message("The reference {{reference}} keeps no dead letter of the transaction {{id}}.", reference,
                            transactionId)
                    .mitigation("Name the transaction ID of a dead letter as SHOW GATEWAY OUTCOME shows it, on a session "
                            + "of the schema's reference.")
                    .toString());
        }
        final LogApplier.Member deadLetter = found.get().member();
        final AsynchronousWrites.Appended appended = writes.append(found.get().schema(), deadLetter.searchPath(),
                deadLetter.writes(), DeadLetterRetries.retryKey(transactionId));
        if (appended.transactionId().isEmpty()) {
            return appended.answer();
        }
        final String retry = appended.transactionId().get();
        LOGGER.log(System.Logger.Level.INFO, "{0} retried the dead letter {1} of schema {2} as transaction {3}", login,
                transactionId, found.get().schema(), retry);
        return new GatewayAnswer.Completed(COMMAND, ErrorMessage.warning("W-SGC-182")
                .message("The dead letter {{id}} of schema {{schema}} is retried as the transaction {{retry}}, which "
                        + "every database applies once, in log order; another retry of it adds nothing.",
                        transactionId, found.get().schema(), retry)
                .mitigation("Follow the retry with SHOW GATEWAY OUTCOME {{retry}}; a retry that fails again is a dead "
                        + "letter of its own.", retry)
                .toString());
    }

    private Optional<Found> find(final String reference, final String transactionId) throws ProviderException {
        for (final Map.Entry<String, List<String>> exclusive : this.exclusives.databases().entrySet()) {
            if (!exclusive.getValue().contains(reference)) {
                continue;
            }
            final Optional<LogApplier.ApplySession> opened = this.appliers.open(reference);
            if (opened.isEmpty()) {
                continue;
            }
            try (LogApplier.ApplySession session = opened.get()) {
                final Optional<LogApplier.Member> member = session.deadLetter(exclusive.getKey(), transactionId);
                if (member.isPresent()) {
                    return Optional.of(new Found(exclusive.getKey(), member.get()));
                }
            }
        }
        return Optional.empty();
    }

    private record Found(String schema, LogApplier.Member member) {
    }
}
