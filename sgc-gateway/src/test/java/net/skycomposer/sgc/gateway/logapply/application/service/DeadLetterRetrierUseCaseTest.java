package net.skycomposer.sgc.gateway.logapply.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.DeadLetterRetries;

class DeadLetterRetrierUseCaseTest {
    private static final LogApplier.Member DEAD = new LogApplier.Member(4, "tx-4", Optional.empty(), "\"bank\"",
            List.of(new LogApplier.Write("INSERT INTO transfers VALUES ($1)", List.of("7"))), Optional.empty());

    private final List<String> appended = new ArrayList<>();
    private boolean unreachable;

    private final DeadLetterRetrierUseCase retrier = new DeadLetterRetrierUseCase(reference -> {
        if (this.unreachable) {
            throw new ProviderException("08001", "connection refused", null);
        }
        return reference.equals("archive") ? Optional.empty() : Optional.of(new LogApplier.ApplySession() {
            @Override
            public long position(final String schema) {
                return 0;
            }

            @Override
            public LogApplier.BatchApplied apply(final LogApplier.Batch batch) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Set<String> usable(final Set<String> schemas) {
                return schemas;
            }

            @Override
            public Optional<LogApplier.Member> deadLetter(final String schema, final String transactionId) {
                return schema.equals("bank") && transactionId.equals("tx-4") ? Optional.of(DEAD) : Optional.empty();
            }

            @Override
            public void close() {
                // nothing to close
            }
        });
    }, () -> Map.of("bank", List.of("rewind-bank", "rewind-bank-copy"), "shop", List.of("archive")));

    private final DeadLetterRetries.RetryWrites writes = (schema, searchPath, retried, key) -> {
        this.appended.add(schema + " " + searchPath + " " + retried.getFirst().sql() + " " + key);
        return new AsynchronousWrites.Appended(new GatewayAnswer.Accepted("INSERT 0 0", ""), Optional.of("tx-9"), 9);
    };

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void appendsTheDeadLettersWritesUnderTheRetryKeyAndNamesTheRetry() {
        final GatewayAnswer answer = this.retrier.retry("rewind-bank", "tx-4", "ada", this.writes);

        assertThat(this.appended).containsExactly("bank \"bank\" INSERT INTO transfers VALUES ($1) sgc-retry:tx-4");
        assertThat(answer).isInstanceOfSatisfying(GatewayAnswer.Completed.class, completed -> {
            assertThat(completed.commandTag()).isEqualTo(DeadLetterRetrierUseCase.COMMAND);
            assertThat(completed.warning()).startsWith("W-SGC-182:").contains("tx-4", "tx-9", "bank");
        });
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void refusesATransactionThatIsNoDeadLetterAndPassesARefusedAppendOn() {
        assertThat(this.retrier.retry("rewind-bank", "tx-5", "ada", this.writes)).isInstanceOfSatisfying(
                GatewayAnswer.Refused.class, refused -> {
                    assertThat(refused.sqlState()).isEqualTo("42704");
                    assertThat(refused.message()).startsWith("E-SGC-181:").contains("tx-5", "rewind-bank");
                });
        assertThat(this.retrier.retry("elsewhere", "tx-4", "ada", this.writes))
                .isInstanceOf(GatewayAnswer.Refused.class);
        final GatewayAnswer.Refused denied = new GatewayAnswer.Refused("42501", "may not write");
        assertThat(this.retrier.retry("rewind-bank", "tx-4", "eve",
                (schema, searchPath, retried, key) -> AsynchronousWrites.Appended.refused(denied))).isEqualTo(denied);
        assertThat(this.appended).isEmpty();
        this.unreachable = true;
        assertThat(this.retrier.retry("rewind-bank", "tx-4", "ada", this.writes)).isInstanceOfSatisfying(
                GatewayAnswer.Refused.class, refused -> assertThat(refused.sqlState()).isEqualTo("08001"));
    }
}
