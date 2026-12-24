package net.skycomposer.sgc.gateway.writeintake.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.gateway.writeintake.application.port.BufferedWriteLog;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousOutcome;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.BufferAcceptance;
import net.skycomposer.sgc.gateway.writeintake.domain.KnownTransaction;
import net.skycomposer.sgc.gateway.writeintake.domain.OutcomeReport;
import net.skycomposer.sgc.gateway.writeintake.domain.RecordedOutcome;

class AsynchronousOutcomeReporterUseCaseTest {
    private static final KnownTransaction PAY_1 = new KnownTransaction("rewind-bank", "transfers", 3, "t-1",
            Optional.of("pay-1"), Optional.of("teller"));
    private static final KnownTransaction RETRY = new KnownTransaction("rewind-bank", "transfers", 9, "t-9",
            Optional.of("sgc-retry:t-0"), Optional.of("ada"));
    private static final Function<Set<String>, AsynchronousOutcomeReporterUseCase.AskingSession> TELLER =
            schemas -> new AsynchronousOutcomeReporterUseCase.AskingSession("teller", false, schemas);

    private final Log log = new Log();
    private final AsynchronousOutcomeReporterUseCase reporter = new AsynchronousOutcomeReporterUseCase(this.log,
            Duration.ofMillis(300));

    /** A write log that knows one transaction and applies its schema when told. */
    private static final class Log implements BufferedWriteLog {
        private long applied;
        private final Map<Long, RecordedOutcome> recorded = new HashMap<>();
        private final List<CompletableFuture<Void>> waits = new ArrayList<>();

        @Override
        public CompletableFuture<BufferAcceptance> append(final AsynchronousTransaction transaction) {
            throw new UnsupportedOperationException();
        }

        @Override
        public synchronized CompletableFuture<Void> appliedUpTo(final String reference, final String schema,
                final long position) {
            final CompletableFuture<Void> wait = new CompletableFuture<>();
            if (this.applied >= position) {
                wait.complete(null);
            }
            this.waits.add(wait);
            return wait;
        }

        synchronized void apply(final long position, final RecordedOutcome outcome) {
            this.applied = position;
            this.recorded.put(position, outcome);
            this.waits.forEach(wait -> wait.complete(null));
        }

        @Override
        public List<KnownTransaction> known(final String reference, final String asked) {
            if (RETRY.reference().equals(reference) && RETRY.answers(asked)) {
                return List.of(RETRY);
            }
            return PAY_1.reference().equals(reference) && PAY_1.answers(asked) ? List.of(PAY_1) : List.of();
        }

        @Override
        public synchronized long appliedPosition(final String reference, final String schema) {
            return this.applied;
        }

        @Override
        public synchronized Optional<RecordedOutcome> outcome(final String reference, final String schema,
                final long position) {
            return Optional.ofNullable(this.recorded.get(position));
        }
    }

    private static List<AsynchronousOutcome> listed(final OutcomeReport report) {
        assertThat(report).isInstanceOf(OutcomeReport.Listed.class);
        return ((OutcomeReport.Listed) report).outcomes();
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void namesTheRetryOfADeadLetterByItsKey() {
        assertThat(this.reporter.retriedAs("rewind-bank", "t-0")).contains("t-9");
        assertThat(this.reporter.retriedAs("rewind-bank", "t-1")).isEmpty();
        assertThat(this.reporter.retriedAs("other", "t-0")).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersAnUnknownKeyWithoutAskingTheSession() {
        assertThat(listed(this.reporter.report("rewind-bank", "pay-unknown", Optional.empty(), schemas -> {
            throw new AssertionError("the session is not asked");
        }))).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void answersTheOwnRoleByKeyAnotherRoleOnlyByIdAndNoRoleWithoutTheSchema() {
        assertThat(listed(this.reporter.report("rewind-bank", "pay-1", Optional.empty(), TELLER)))
                .extracting(AsynchronousOutcome::state).containsExactly(AsynchronousOutcome.State.BUFFERED);
        assertThat(listed(this.reporter.report("rewind-bank", "pay-1", Optional.empty(),
                schemas -> new AsynchronousOutcomeReporterUseCase.AskingSession("auditor", false, schemas))))
                .isEmpty();
        assertThat(listed(this.reporter.report("rewind-bank", "t-1", Optional.empty(),
                schemas -> new AsynchronousOutcomeReporterUseCase.AskingSession("auditor", false, schemas))))
                .hasSize(1);
        assertThat(listed(this.reporter.report("rewind-bank", "t-1", Optional.empty(),
                schemas -> new AsynchronousOutcomeReporterUseCase.AskingSession("teller", false, Set.of()))))
                .isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void refusesAnInvalidWaitAndAQuestionInsideATransaction() {
        assertThat(this.reporter.report("rewind-bank", "pay-1", Optional.of("soon"), TELLER))
                .isInstanceOfSatisfying(OutcomeReport.Refused.class,
                        refused -> assertThat(refused.sqlState()).isEqualTo("22007"));
        assertThat(this.reporter.report("rewind-bank", "pay-1", Optional.empty(),
                schemas -> new AsynchronousOutcomeReporterUseCase.AskingSession("teller", true, Set.of())))
                .isInstanceOfSatisfying(OutcomeReport.Refused.class,
                        refused -> assertThat(refused.sqlState()).isEqualTo("25001"));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void waitsAtMostTheLongestWaitAndAnswersAsSoonAsTheTransactionIsApplied() {
        final long start = System.nanoTime();
        assertThat(listed(this.reporter.report("rewind-bank", "pay-1", Optional.of("1 min"), TELLER)))
                .extracting(AsynchronousOutcome::state).containsExactly(AsynchronousOutcome.State.BUFFERED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(250),
                Duration.ofSeconds(5));
        final CompletableFuture<OutcomeReport> waiting = CompletableFuture
                .supplyAsync(() -> this.reporter.report("rewind-bank", "pay-1", Optional.of("1 min"), TELLER));
        this.log.apply(3, new RecordedOutcome(List.of(1L), Optional.empty()));
        assertThat(listed(waiting.join())).singleElement().satisfies(outcome -> {
            assertThat(outcome.state()).isEqualTo(AsynchronousOutcome.State.APPLIED);
            assertThat(outcome.rowCounts()).containsExactly(1L);
        });
    }
}
