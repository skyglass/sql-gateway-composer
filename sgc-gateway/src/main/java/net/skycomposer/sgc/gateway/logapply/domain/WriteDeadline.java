package net.skycomposer.sgc.gateway.logapply.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.DeadLetterNotices;

/**
 * The deadline of an asynchronous write: its acceptance time plus the duration its marker gave, as the write log holds
 * it, so every leader decides alike ({@code dom~write-deadline~1}).
 *
 * @param transactionId the write's transaction ID
 * @param deadline      the moment after which it must not be applied; empty for a write without a deadline
 */
@ValueObject
public record WriteDeadline(String transactionId, Optional<Instant> deadline) {
    /** Validates the deadline. */
    public WriteDeadline {
        Objects.requireNonNull(transactionId, "transactionId must not be null");
        Objects.requireNonNull(deadline, "deadline must not be null");
    }

    /**
     * @param started when the apply started
     * @return empty when the write may be applied, else the message of its dead letter, with SQLSTATE
     *         {@value DeadLetterNotices#DEADLINE_SQLSTATE}
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    public Optional<String> passed(final Instant started) {
        return this.deadline.filter(started::isAfter).map(passed -> ErrorMessage.warning(DeadLetterNotices.DEADLINE_CODE)
                .message("The asynchronous transaction {{transaction}} was not applied: its deadline {{deadline}} "
                        + "passed before its apply started at {{started}}.", this.transactionId, passed, started)
                .mitigation("Send the change again with a new idempotency key if it is still wanted, or give it a "
                        + "longer deadline.")
                .toString());
    }

    /**
     * @return the dead letter's message for a write whose deadline passes after its apply started, while its batch
     *         waits to run it, which the database keeps at the write's turn; empty for a write without a deadline
     */
    // [impl -> dsn~buffered-asynchronous-writes~1]
    public Optional<String> passedBeforeItsTurn() {
        return this.deadline.map(passed -> ErrorMessage.warning(DeadLetterNotices.DEADLINE_CODE)
                .message("The asynchronous transaction {{transaction}} was not applied: its deadline {{deadline}} "
                        + "passed while its batch waited to apply it.", this.transactionId, passed)
                .mitigation("Send the change again with a new idempotency key if it is still wanted, or give it a "
                        + "longer deadline.")
                .toString());
    }
}
