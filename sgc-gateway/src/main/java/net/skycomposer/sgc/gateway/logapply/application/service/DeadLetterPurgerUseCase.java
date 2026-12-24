package net.skycomposer.sgc.gateway.logapply.application.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.logapply.application.port.ApplyMetrics;

/**
 * Deletes the dead letters of the apply older than their retention, on every database of every buffered schema and
 * exclusive replicable virtual schema, with the exclusions the instance group keeps of the reference's deleted ones, and
 * counts per database the dead letters past the alert age ({@code uc~log-apply.dead-letter-purger~1}).
 */
@ApplicationService
public class DeadLetterPurgerUseCase {
    private final LoggedAsynchronousWrites log;
    private final ReferenceLogAppliers appliers;
    private final ExclusiveSchemaDatabases exclusives;
    private final ApplyMetrics metrics;
    private final Ages ages;
    private final Clock clock;

    /**
     * How long a dead letter is kept, and the age past which it is counted as overdue.
     *
     * @param retention {@code sgc.gateway.apply.dead-letter-retention}
     * @param alertAge  {@code sgc.gateway.apply.dead-letter-alert-age}, shorter than the retention
     */
    public record Ages(Duration retention, Duration alertAge) {
        /** Refuses an alert age that is not shorter than the retention, which would alert only after the delete. */
        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        public Ages {
            if (alertAge.compareTo(retention) >= 0) {
                throw new IllegalStateException(ErrorMessage.error("E-SGC-183")
                        .message("The dead-letter alert age {{alertAge}} (sgc.gateway.apply.dead-letter-alert-age) is "
                                + "not shorter than the retention {{retention}} "
                                + "(sgc.gateway.apply.dead-letter-retention), so a dead letter would be deleted before "
                                + "it is counted as overdue.", alertAge, retention)
                        .mitigation("Set sgc.gateway.apply.dead-letter-alert-age shorter than "
                                + "sgc.gateway.apply.dead-letter-retention, for example 3 days and 7 days.")
                        .toString());
            }
        }
    }

    /**
     * What a purge did.
     *
     * @param deleted  how many dead letters it deleted
     * @param overdue  how many dead letters past the alert age each database keeps
     * @param failures the databases it could not reach
     */
    public record Purge(int deleted, Map<String, Long> overdue, List<String> failures) {
        /** Copies the counts. */
        public Purge {
            overdue = Map.copyOf(overdue);
            failures = List.copyOf(failures);
        }
    }

    /**
     * @param log        the logs of the buffered and exclusive schemas
     * @param appliers   opens each database's apply session
     * @param exclusives the databases of each exclusive replicable virtual schema
     * @param metrics    counts the overdue dead letters
     * @param ages       the retention and the alert age
     * @param clock      the clock that ages the dead letters
     */
    @SuppressWarnings("java:S107") // one port each
    public DeadLetterPurgerUseCase(final LoggedAsynchronousWrites log, final ReferenceLogAppliers appliers,
            final ExclusiveSchemaDatabases exclusives, final ApplyMetrics metrics, final Ages ages,
            final Clock clock) {
        this.log = log;
        this.appliers = appliers;
        this.exclusives = exclusives;
        this.metrics = metrics;
        this.ages = ages;
        this.clock = clock;
    }

    /** @return what the purge deleted and counted */
    // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
    public Purge purge() {
        final Instant now = this.clock.instant();
        final Instant expired = now.minus(this.ages.retention());
        final Instant overdueSince = now.minus(this.ages.alertAge());
        final Map<String, List<String>> exclusive = this.exclusives.databases();
        final Map<String, Long> overdue = new LinkedHashMap<>();
        final List<String> failures = new ArrayList<>();
        int deleted = 0;
        for (final LoggedAsynchronousWrites.SchemaLog schemaLog : this.log.logs()) {
            final List<String> databases = exclusive.getOrDefault(schemaLog.schema(), List.of(schemaLog.reference()));
            for (final String database : databases) {
                try {
                    final Optional<LogApplier.ApplySession> opened = this.appliers.open(database);
                    if (opened.isEmpty()) {
                        continue;
                    }
                    try (LogApplier.ApplySession session = opened.get()) {
                        final List<Long> gone = session.deleteDeadLetters(schemaLog.schema(), expired);
                        deleted += gone.size();
                        overdue.merge(database, session.countDeadLetters(schemaLog.schema(), overdueSince),
                                Long::sum);
                        if (database.equals(schemaLog.reference()) && exclusive.containsKey(schemaLog.schema())) {
                            this.log.forgetExclusions(schemaLog.reference(), schemaLog.schema(), gone);
                        }
                    }
                } catch (final ProviderException _) {
                    failures.add(database);
                }
            }
        }
        overdue.forEach(this.metrics::overdueDeadLetters);
        return new Purge(deleted, overdue, failures);
    }
}
