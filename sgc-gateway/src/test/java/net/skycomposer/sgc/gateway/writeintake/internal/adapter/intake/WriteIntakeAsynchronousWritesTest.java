package net.skycomposer.sgc.gateway.writeintake.internal.adapter.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousWriteAcceptorUseCase;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;

class WriteIntakeAsynchronousWritesTest {
    private static final String SQL = "/* sgc: async key='pay-4711' */ INSERT INTO transfer (id) VALUES ($1)";
    private static final AsynchronousWrites.AsynchronousTransaction WRITE = new AsynchronousWrites.AsynchronousTransaction(
            "rewind-bank", "transfers", List.of(new AsynchronousWrites.Write(SQL, List.of("7"))),
            Optional.of("pay-4711"), new SessionSearchPath("transfers", List.of("transfers", "public")), "teller");

    private static GatewayAnswer append(
            final Function<AsynchronousTransaction, CompletableFuture<BufferAcceptance>> log,
            final AsynchronousWrites.AsynchronousTransaction write) {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        when(acceptor.accept(any())).thenAnswer(call -> log.apply(call.getArgument(0)));
        return new WriteIntakeAsynchronousWrites(acceptor, new SimpleMeterRegistry()).append(write).answer();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersAWriteInTheLogWithZeroRowsAndItsTransactionId() {
        final AsynchronousTransaction[] logged = new AsynchronousTransaction[1];
        final GatewayAnswer answer = append(transaction -> {
            logged[0] = transaction;
            return CompletableFuture.completedFuture(new BufferAcceptance("tx-1", false));
        }, WRITE);
        assertThat(answer).isInstanceOfSatisfying(GatewayAnswer.Accepted.class, accepted -> {
            assertThat(accepted.commandTag()).isEqualTo("INSERT 0 0");
            assertThat(accepted.warning()).startsWith("W-SGC-96:").contains("'tx-1'", "'transfers'", "applies it");
        });
        assertThat(logged[0]).isEqualTo(new AsynchronousTransaction("rewind-bank", "transfers",
                List.of(new AsynchronousTransaction.Write(SQL, List.of("7"))), Optional.of("pay-4711"),
                "\"transfers\", \"public\"", "teller"));
    }

    @Test
    void answersAResendWithTheFirstTransactionId() {
        assertThat(append(transaction -> CompletableFuture.completedFuture(new BufferAcceptance("tx-1", true)), WRITE))
                .isInstanceOfSatisfying(GatewayAnswer.Accepted.class,
                        accepted -> assertThat(accepted.warning()).contains("'tx-1'", "resend", "adds nothing"));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void refusesATransactionUnderAnotherOnesKeyAndCountsIt() {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        when(acceptor.accept(any())).thenReturn(CompletableFuture.completedFuture(BufferAcceptance.refused("tx-1", 3,
                new net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal("idempotency-key", "pay-4711", "22023",
                        "E-SGC-131: taken"))));
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final AsynchronousWrites.Appended appended = new WriteIntakeAsynchronousWrites(acceptor, registry).append(WRITE);
        assertThat(appended).isEqualTo(AsynchronousWrites.Appended.refused(
                new GatewayAnswer.Refused("22023", "E-SGC-131: taken")));
        assertThat(registry.get(WriteIntakeAsynchronousWrites.REFUSED_RESENDS).tag("schema", "transfers").counter()
                .count()).isEqualTo(1);
    }

    @Test
    void refusesAWriteTheLogDidNotTake() {
        assertThat(append(transaction -> CompletableFuture.failedFuture(new IllegalStateException("E-SGC-105: lost")),
                WRITE)).isEqualTo(new GatewayAnswer.Refused("58000", "E-SGC-105: lost"));
        assertThat(append(transaction -> CompletableFuture.failedFuture(new IllegalArgumentException("E-SGC-106: big")),
                WRITE)).isEqualTo(new GatewayAnswer.Refused("54000", "E-SGC-106: big"));
        assertThat(append(transaction -> CompletableFuture.failedFuture(new IllegalStateException("E-SGC-115: wrapped",
                new net.skycomposer.sgc.storage.ObjectStorageUnavailableException(
                        net.skycomposer.sgc.storage.ObjectStorage.BucketState.UNREACHABLE, "E-OBJ-2: gone"))), WRITE))
                .isEqualTo(new GatewayAnswer.Refused("08001", "E-SGC-115: wrapped"));
        assertThat(append(transaction -> CompletableFuture.failedFuture(new IllegalStateException("E-SGC-105: claimed",
                new net.skycomposer.sgc.storage.ObjectStorageUnavailableException(
                        net.skycomposer.sgc.storage.ObjectStorage.BucketState.CLAIMED_BY_ANOTHER_INSTALLATION,
                        "E-SGC-116: another installation"))), WRITE))
                .isEqualTo(new GatewayAnswer.Refused("58000", "E-SGC-105: claimed"));
    }

    @Test
    void namesTheCommandOfEachFormWithZeroRows() {
        assertThat(AsynchronousWrites.commandTag("/* sgc: async */ insert into t values (1)"))
                .isEqualTo("INSERT 0 0");
        assertThat(AsynchronousWrites.commandTag("/* sgc: async */\n UPDATE t SET a = 1")).isEqualTo("UPDATE 0");
        assertThat(AsynchronousWrites.commandTag("DELETE FROM t")).isEqualTo("DELETE 0");
        assertThat(AsynchronousWrites.commandTag("/* a */ /* sgc: async */ MERGE INTO t USING s ON true"))
                .isEqualTo("MERGE 0");
    }

    // [utest -> dsn~synchronous-transaction-applied-alone~1]
    @Test
    void waitsForTheAppliedPositionAndMeasuresTheWait() {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        final CompletableFuture<Void> applied = new CompletableFuture<>();
        when(acceptor.appliedUpTo("rewind-bank", "transfers", 7)).thenReturn(applied);
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final WriteIntakeAsynchronousWrites writes = new WriteIntakeAsynchronousWrites(acceptor, registry);
        Thread.ofVirtual().start(() -> applied.complete(null));
        assertThat(writes.awaitApplied("rewind-bank", "transfers", 7, Duration.ofSeconds(5))).isTrue();
        assertThat(registry.get(WriteIntakeAsynchronousWrites.READ_YOUR_WRITES_WAIT).tag("outcome", "applied").timer()
                .count()).isEqualTo(1);
    }

    @Test
    void stopsWaitingAtTheTimeoutOrAFailureAndForgetsTheWait() {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        final CompletableFuture<Void> never = new CompletableFuture<>();
        when(acceptor.appliedUpTo("rewind-bank", "transfers", 7)).thenReturn(never);
        when(acceptor.appliedUpTo("rewind-bank", "transfers", 8))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("lost")));
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final WriteIntakeAsynchronousWrites writes = new WriteIntakeAsynchronousWrites(acceptor, registry);
        assertThat(writes.awaitApplied("rewind-bank", "transfers", 7, Duration.ofMillis(20))).isFalse();
        assertThat(never).isCancelled();
        assertThat(writes.awaitApplied("rewind-bank", "transfers", 8, Duration.ofMillis(20))).isFalse();
        assertThat(registry.get(WriteIntakeAsynchronousWrites.READ_YOUR_WRITES_WAIT).tag("outcome", "late").timer()
                .count()).isEqualTo(2);
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void waitsForTheOutcomeOfATransactionAndStopsAtTheTimeoutOrAnInterrupt() {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        when(acceptor.outcomeRecorded("rewind-bank", "bank", 7)).thenReturn(CompletableFuture.completedFuture(
                new net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome(List.of(1L), Optional.empty())));
        final CompletableFuture<net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome> never =
                new CompletableFuture<>();
        when(acceptor.outcomeRecorded("rewind-bank", "bank", 8)).thenReturn(never);
        final WriteIntakeAsynchronousWrites writes = new WriteIntakeAsynchronousWrites(acceptor,
                new SimpleMeterRegistry());

        assertThat(writes.awaitOutcome("rewind-bank", "bank", 7, Duration.ofSeconds(5)))
                .contains(new AsynchronousWrites.Outcome(List.of(1L), Optional.empty()));
        assertThat(writes.awaitOutcome("rewind-bank", "bank", 8, Duration.ofMillis(20))).isEmpty();
        assertThat(never).isCancelled();
        when(acceptor.outcomeRecorded("rewind-bank", "bank", 9)).thenReturn(new CompletableFuture<>());
        Thread.currentThread().interrupt();
        try {
            assertThat(writes.awaitOutcome("rewind-bank", "bank", 9, Duration.ofSeconds(5))).isEmpty();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void stopsWaitingWhenItsThreadIsInterrupted() {
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        when(acceptor.appliedUpTo("rewind-bank", "transfers", 7)).thenReturn(new CompletableFuture<>());
        final WriteIntakeAsynchronousWrites writes = new WriteIntakeAsynchronousWrites(acceptor,
                new SimpleMeterRegistry());
        Thread.currentThread().interrupt();
        try {
            assertThat(writes.awaitApplied("rewind-bank", "transfers", 7, Duration.ofSeconds(5))).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void passesTheProducerAndTheDeadlineAndCountsAProducerRefusalApart() {
        final AsynchronousTransaction[] logged = new AsynchronousTransaction[1];
        final AsynchronousWriteAcceptorUseCase acceptor = mock(AsynchronousWriteAcceptorUseCase.class);
        when(acceptor.accept(any())).thenAnswer(call -> {
            logged[0] = call.getArgument(0);
            return CompletableFuture.completedFuture(BufferAcceptance.refused("tx-1", 3,
                    new net.skycomposer.sgc.gateway.writeintake.domain.IntakeRefusal("producer-sequence", "feed",
                            "55000", "E-SGC-135: gap")));
        });
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final java.time.Instant before = java.time.Instant.now();
        final AsynchronousWrites.Appended appended = new WriteIntakeAsynchronousWrites(acceptor, registry).append(
                new AsynchronousWrites.AsynchronousTransaction(WRITE.reference(), WRITE.schema(), WRITE.writes(),
                        WRITE.idempotencyKey(), WRITE.searchPath(), WRITE.role(),
                        Optional.of(new AsynchronousWrites.Producer("feed", 1, 3)), Optional.of(Duration.ofSeconds(5))));

        assertThat(appended.answer()).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                refused -> assertThat(refused.sqlState()).isEqualTo("55000"));
        assertThat(logged[0].producer()).contains(new net.skycomposer.sgc.gateway.writeintake.domain.ProducerMark(
                "feed", 1, 3));
        assertThat(logged[0].deadline()).hasValueSatisfying(deadline -> assertThat(deadline)
                .isBetween(before.plusSeconds(5), java.time.Instant.now().plusSeconds(5)));
        assertThat(registry.counter(WriteIntakeAsynchronousWrites.PRODUCER_REFUSALS, "reference", "rewind-bank",
                "schema", "transfers", "reason", "producer-sequence").count()).isEqualTo(1);
        assertThat(registry.find(WriteIntakeAsynchronousWrites.REFUSED_RESENDS).counters()).isEmpty();
    }
}
