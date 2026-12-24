package net.skycomposer.sgc.gateway.logapply.internal.adapter.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.logapply.application.service.DeadLetterRetrierUseCase;

class IntakeDeadLetterRetriesTest {
    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void answersTheRetryWithTheRetrier() {
        final DeadLetterRetrierUseCase retrier = mock(DeadLetterRetrierUseCase.class);
        final DeadLetterRetries.RetryWrites writes = mock(DeadLetterRetries.RetryWrites.class);
        final GatewayAnswer answer = new GatewayAnswer.Completed("RETRY GATEWAY DEAD LETTER");
        when(retrier.retry("rewind-bank", "t-1", "admin", writes)).thenReturn(answer);

        assertThat(new IntakeDeadLetterRetries(retrier).retry("rewind-bank", "t-1", "admin", writes)).isSameAs(answer);
    }
}
