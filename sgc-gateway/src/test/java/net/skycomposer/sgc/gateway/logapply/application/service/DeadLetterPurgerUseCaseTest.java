package net.skycomposer.sgc.gateway.logapply.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;

class DeadLetterPurgerUseCaseTest {
    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    private final List<String> asked = new ArrayList<>();
    private final List<String> forgotten = new ArrayList<>();
    private final Map<String, Long> measured = new HashMap<>();
    private final Set<String> unreachable = new java.util.HashSet<>();

    private final LoggedAsynchronousWrites log = new LoggedAsynchronousWrites() {
        @Override
        public List<Logged> after(final String reference, final String schema, final long position,
                final int limit) {
            return List.of();
        }

        @Override
        public void applied(final String reference, final String schema, final long position,
                final List<LogApplier.TransactionOutcome> outcomes) {
            // not applied here
        }

        @Override
        public long appliedPosition(final String reference, final String schema) {
            return 0;
        }

        @Override
        public List<LogApplier.TransactionOutcome> outcomes(final String reference, final String schema) {
            return List.of();
        }

        @Override
        public List<SchemaLog> logs() {
            return List.of(new SchemaLog("rewind-bank", "bank", 9), new SchemaLog("rewind-bank", "ledger", 3));
        }

        @Override
        public void forgetExclusions(final String reference, final String schema, final List<Long> positions) {
            DeadLetterPurgerUseCaseTest.this.forgotten.add(reference + "/" + schema + " " + positions);
        }
    };

    private final ApplyMetrics metrics = new ApplyMetrics() {
        @Override
        public void batch(final String reference, final String schema, final LogApplier.BatchApplied applied,
                final Duration duration) {
            // no batches here
        }

        @Override
        public void overdueDeadLetters(final String database, final long count) {
            DeadLetterPurgerUseCaseTest.this.measured.put(database, count);
        }
    };

    private DeadLetterPurgerUseCase purger() {
        return new DeadLetterPurgerUseCase(this.log, database -> {
            if (this.unreachable.contains(database)) {
                throw new ProviderException("08001", "connection refused", null);
            }
            return database.equals("archive") ? Optional.empty() : Optional.of(session(database));
        }, () -> Map.of("bank", List.of("rewind-bank", "rewind-bank-copy", "archive")), this.metrics,
                new DeadLetterPurgerUseCase.Ages(Duration.ofDays(7), Duration.ofDays(3)),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private LogApplier.ApplySession session(final String database) {
        return new LogApplier.ApplySession() {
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
            public List<Long> deleteDeadLetters(final String schema, final Instant before) {
                DeadLetterPurgerUseCaseTest.this.asked.add("delete " + database + "/" + schema + " " + before);
                return schema.equals("bank") ? List.of(4L) : List.of();
            }

            @Override
            public long countDeadLetters(final String schema, final Instant before) {
                DeadLetterPurgerUseCaseTest.this.asked.add("count " + database + "/" + schema + " " + before);
                return schema.equals("bank") ? 2 : 1;
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void deletesOnEveryDatabaseCountsTheOverdueAndForgetsOnlyTheReferencesExclusions() {
        final DeadLetterPurgerUseCase.Purge purge = purger().purge();

        assertThat(purge.deleted()).isEqualTo(2);
        assertThat(purge.failures()).isEmpty();
        assertThat(purge.overdue()).containsExactlyInAnyOrderEntriesOf(Map.of("rewind-bank", 3L,
                "rewind-bank-copy", 2L));
        assertThat(this.measured).isEqualTo(purge.overdue());
        assertThat(this.forgotten).containsExactly("rewind-bank/bank [4]");
        assertThat(this.asked).contains("delete rewind-bank/bank 2026-12-17T10:00:00Z",
                "count rewind-bank-copy/bank 2026-12-21T10:00:00Z", "delete rewind-bank/ledger 2026-12-17T10:00:00Z")
                .noneMatch(entry -> entry.contains("rewind-bank-copy/ledger"));
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void namesTheDatabasesItCouldNotReachAndRefusesAnAlertAgeNotShorterThanTheRetention() {
        this.unreachable.add("rewind-bank-copy");
        assertThat(purger().purge().failures()).containsExactly("rewind-bank-copy");
        final Duration week = Duration.ofDays(7);
        assertThatThrownBy(() -> new DeadLetterPurgerUseCase.Ages(week, week))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("E-SGC-183:");
    }
}
