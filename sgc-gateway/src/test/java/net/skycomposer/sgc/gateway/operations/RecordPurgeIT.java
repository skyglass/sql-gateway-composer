package net.skycomposer.sgc.gateway.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import net.skycomposer.sgc.gateway.ExpiringRecords;
import net.skycomposer.sgc.gateway.TestConfigurationDatabase;
import net.skycomposer.sgc.gateway.operations.application.service.OldRecordPurgerUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The record purge on the shared database (ADR-159): completed and failed publications and processed marks older than
 * the retention go, younger ones stay. Its rows are 30 and 1 days old, with IDs of their own, so other tests' rows,
 * which are minutes old, never meet the cutoff.
 */
@SpringBootTest
class RecordPurgeIT {
    private static final Duration OLD = Duration.ofDays(30);
    private static final Duration YOUNG = Duration.ofDays(1);

    @Autowired
    private OldRecordPurgerUseCase purge;

    @Autowired
    private List<ExpiringRecords> records;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void configurationDatabase(final DynamicPropertyRegistry registry) {
        TestConfigurationDatabase.register(registry);
    }

    /**
     * A former leader's purge is refused in its own transaction once a later leader wrote, and deletes nothing. It runs in
     * a transaction that is rolled back, so the shared term stays as other tests left it.
     */
    // [itest -> dsn~restart-only-when-the-previous-execution-cannot-act~1]
    @Test
    void refusesThePurgeOfAFormerLeaderInItsOwnTransaction() {
        final UUID old = publication(OLD, "COMPLETED");
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            final long later = currentTerm() + 1_000;
            jdbc.sql("UPDATE sgc.sgc_gateway_leader_term SET term = :term WHERE id = 1").param("term", later).update();
            assertThatThrownBy(() -> purge.purge()).hasMessageContaining("E-SGC-65")
                    .hasMessageContaining("term " + later);
            assertThat(publicationExists(old)).as("the refused purge deleted nothing").isTrue();
            transaction.setRollbackOnly();
        });
    }

    private long currentTerm() {
        return jdbc.sql("SELECT term FROM sgc.sgc_gateway_leader_term WHERE id = 1").query(Long.class).single();
    }

    // [itest -> dsn~old-records-purged-after-their-retention~1]
    @Test
    void deletesWhatEndedBeforeTheRetentionAndKeepsTheRest() {
        final UUID oldCompleted = publication(OLD, "COMPLETED");
        final UUID youngCompleted = publication(YOUNG, "COMPLETED");
        final UUID oldFailed = publication(OLD, "FAILED");
        final UUID youngFailed = publication(YOUNG, "FAILED");
        final UUID oldMark = mark(OLD);
        final UUID youngMark = mark(YOUNG);

        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            jdbc.sql("UPDATE sgc.sgc_gateway_leader_term SET term = 0 WHERE id = 1").update();
            purge.purge();

            assertThat(publicationExists(oldCompleted)).isFalse();
            assertThat(publicationExists(oldFailed)).isFalse();
            assertThat(markExists(oldMark)).isFalse();
            assertThat(publicationExists(youngCompleted)).isTrue();
            assertThat(publicationExists(youngFailed)).isTrue();
            assertThat(markExists(youngMark)).isTrue();
            transaction.setRollbackOnly();
        });
    }

    // [itest -> dsn~old-records-purged-after-their-retention~1]
    @Test
    void offersTheRegistrysRecordsToThePurge() {
        assertThat(records).extracting(ExpiringRecords::name).contains("completed module event publications",
                "failed module event publications", "module event processed marks");
    }

    private UUID publication(final Duration age, final String status) {
        final UUID id = UUID.randomUUID();
        final Timestamp time = Timestamp.from(Instant.now().minus(age));
        jdbc.sql("""
                INSERT INTO sgc.event_publication (id, listener_id, event_type, serialized_event, publication_date,
                completion_date, status, completion_attempts) VALUES (?, 'record-purge-it', 'test', '{}', ?, ?, ?, 1)""")
                .params(id, time, "COMPLETED".equals(status) ? time : null, status).update();
        return id;
    }

    private UUID mark(final Duration age) {
        final UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO sgc.module_event_processed (listener_id, event_id, processed_at) VALUES (?, ?, ?)")
                .params("record-purge-it", id, Timestamp.from(Instant.now().minus(age))).update();
        return id;
    }

    private boolean publicationExists(final UUID id) {
        return jdbc.sql("SELECT count(*) FROM sgc.event_publication WHERE id = ?").param(id).query(Long.class)
                .single() > 0;
    }

    private boolean markExists(final UUID id) {
        return jdbc.sql("SELECT count(*) FROM sgc.module_event_processed WHERE event_id = ?").param(id)
                .query(Long.class).single() > 0;
    }
}
