package net.skycomposer.sgc.gateway.logapply.internal.adapter.intake;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterRetrierUseCase;

/** Answers the statement intake's {@code RETRY GATEWAY DEAD LETTER} with the log apply's retrier. */
@PrimaryAdapter
@Component
class IntakeDeadLetterRetries implements DeadLetterRetries {
    private final DeadLetterRetrierUseCase retrier;

    IntakeDeadLetterRetries(final DeadLetterRetrierUseCase retrier) {
        this.retrier = retrier;
    }

    @Override
    public GatewayAnswer retry(final String reference, final String transactionId, final String login,
            final RetryWrites writes) {
        return this.retrier.retry(reference, transactionId, login, writes);
    }
}
