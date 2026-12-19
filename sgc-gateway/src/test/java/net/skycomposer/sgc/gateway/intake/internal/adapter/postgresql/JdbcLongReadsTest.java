package net.skycomposer.sgc.gateway.intake.internal.adapter.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import net.skycomposer.sgc.gateway.intake.domain.LongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission;
import net.skycomposer.sgc.gateway.intake.domain.LongReadLease;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.StoredLongRead;

/** The table of long reads, with the configuration database's JDBC client played by mocks. */
// [utest -> dsn~asynchronous-queries-with-expiring-results~1]
class JdbcLongReadsTest {
    private static final Instant NOW = Instant.parse("2026-12-19T09:00:00Z");

    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
    private final ResultSet row = mock(ResultSet.class);
    private final List<String> statements = new ArrayList<>();
    private JdbcLongReads reads;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void database() throws SQLException {
        when(this.jdbc.sql(anyString())).thenAnswer(invocation -> {
            this.statements.add(invocation.getArgument(0));
            return this.statement;
        });
        when(this.statement.param(anyString(), any())).thenReturn(this.statement);
        when(this.statement.update()).thenReturn(1);
        final JdbcClient.MappedQuerySpec<Object> rows = mock(JdbcClient.MappedQuerySpec.class);
        final AtomicReference<RowMapper<Object>> mapper = new AtomicReference<>();
        when(this.statement.query(any(RowMapper.class))).thenAnswer(invocation -> {
            mapper.set(invocation.getArgument(0));
            return rows;
        });
        when(rows.list()).thenAnswer(invocation -> List.of(mapper.get().mapRow(this.row, 1)));
        when(rows.optional()).thenAnswer(invocation -> Optional.of(mapper.get().mapRow(this.row, 1)));
        final JdbcClient.MappedQuerySpec<String> ids = mock(JdbcClient.MappedQuerySpec.class);
        when(this.statement.query(String.class)).thenReturn(ids);
        when(ids.list()).thenReturn(List.of("q-2"));
        aFailedRow();
        final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        this.reads = new JdbcLongReads(this.jdbc, transactions);
    }

    private void aFailedRow() throws SQLException {
        when(this.row.getString("query_id")).thenReturn("q-1");
        when(this.row.getString("idempotency_key")).thenReturn("k-1");
        when(this.row.getString("login")).thenReturn("analyst");
        when(this.row.getString("fingerprint")).thenReturn("f");
        when(this.row.getString("reference")).thenReturn("rewind-bank");
        when(this.row.getString("state")).thenReturn("FAILED");
        when(this.row.getTimestamp("submitted_at")).thenReturn(Timestamp.from(NOW.minusSeconds(60)));
        when(this.row.getTimestamp("started_at")).thenReturn(Timestamp.from(NOW.minusSeconds(50)));
        when(this.row.getTimestamp("ended_at")).thenReturn(null);
        when(this.row.getLong("row_count")).thenReturn(0L);
        when(this.row.getString("lease_holder")).thenReturn("gw-1");
        when(this.row.getString("sqlstate")).thenReturn("42501");
        when(this.row.getString("message")).thenReturn("permission denied for table account");
        final Array columns = mock(Array.class);
        when(columns.getArray()).thenReturn(new String[] { "id" });
        when(this.row.getArray("result_columns")).thenReturn(columns);
        when(this.row.getBoolean("result_dropped")).thenReturn(false);
    }

    @Test
    void decidesASubmissionUnderTheLoginsLockAndStoresOnlyAnAdmittedOne() {
        final LongRead admitted = LongRead.submitted(new LongRead.Submission("q-3", "k-3", "analyst", "f", NOW));
        final List<List<LongRead>> known = new ArrayList<>();
        final LongReadAdmission.Admission decided = this.reads.admit("analyst", "rewind-bank",
                new LongReadLease("gw-1", NOW.plusSeconds(10)), reads -> {
                    known.add(reads);
                    return new LongReadAdmission.Admission.Admitted(admitted);
                });
        assertThat(decided).isEqualTo(new LongReadAdmission.Admission.Admitted(admitted));
        assertThat(known.getFirst()).extracting(read -> read.submission().queryId()).containsExactly("q-1");
        assertThat(this.statements.getFirst()).contains("pg_advisory_xact_lock");
        verify(this.jdbc).sql(startsWith("INSERT INTO sgc.sgc_long_read"));
        verify(this.statement).param("holder", "gw-1");

        this.reads.admit("analyst", "rewind-bank", new LongReadLease("gw-1", NOW),
                reads -> new LongReadAdmission.Admission.Resent(admitted));
        verify(this.jdbc).sql(startsWith("INSERT INTO sgc.sgc_long_read"));
    }

    @Test
    void readsAStoredReadWithItsFailureColumnsAndDropMark() {
        final StoredLongRead stored = this.reads.find("q-1").orElseThrow();
        assertThat(stored.reference()).isEqualTo("rewind-bank");
        assertThat(stored.columns()).containsExactly("id");
        assertThat(stored.dropped()).isFalse();
        assertThat(stored.read().state()).isEqualTo(LongReadState.FAILED);
        assertThat(stored.read().progress().startedAt()).isEqualTo(NOW.minusSeconds(50));
        assertThat(stored.read().progress().endedAt()).isNull();
        assertThat(stored.read().progress().failure()).isEqualTo(new Refusal("42501",
                "permission denied for table account"));
    }

    @Test
    void savesOnlyAReadThatHasNotEndedOrACompletedOneThatExpires() {
        final LongRead started = LongRead.submitted(new LongRead.Submission("q-1", "k-1", "analyst", "f", NOW))
                .started("gw-1", NOW);
        assertThat(this.reads.save(started, List.of())).isTrue();
        verify(this.jdbc).sql(contains("OR (state = 'COMPLETED' AND :state = 'EXPIRED')"));
        verify(this.statement).param("sqlState", null);
        final LongRead failed = started.failedBy(new Refusal("57014", "canceling statement"), NOW);
        when(this.statement.update()).thenReturn(0);
        assertThat(this.reads.save(failed, List.of("id"))).isFalse();
        verify(this.statement).param("sqlState", "57014");
    }

    @Test
    void renewsOnlyItsOwnLeasesAndNamesTheReadsThatEndedMeanwhile() {
        assertThat(this.reads.renew("gw-1", NOW.plusSeconds(10), List.of("q-1", "q-2"))).containsExactly("q-2");
        verify(this.statement).param("instance", "gw-1");
        verify(this.jdbc).sql(contains("lease_holder = :instance"));
    }

    @Test
    void findsLapsedCompletedAndUndroppedReadsAndMarksADrop() {
        assertThat(this.reads.lapsed(NOW)).hasSize(1);
        assertThat(this.reads.completedBefore(NOW)).hasSize(1);
        assertThat(this.reads.undropped()).hasSize(1);
        this.reads.dropped("q-1");
        verify(this.jdbc).sql(contains("lease_until < :now"));
        verify(this.jdbc).sql(contains("state = 'COMPLETED' AND ended_at"));
        verify(this.jdbc).sql(contains("NOT result_dropped"));
        verify(this.jdbc).sql(startsWith("UPDATE sgc.sgc_long_read SET result_dropped = TRUE"));
    }

    @Test
    void deletesOnlyDroppedReadsThatEndedBeforeTheCutoff() {
        assertThat(this.reads.name()).isEqualTo("long reads");
        when(this.statement.update()).thenReturn(3);
        assertThat(this.reads.deleteEndedBefore(NOW, 100)).isEqualTo(3);
        verify(this.jdbc).sql(contains("WHERE result_dropped AND ended_at < :cutoff LIMIT :limit"));
        verify(this.statement).param(eq("limit"), eq(100));
        verify(this.jdbc, never()).sql(startsWith("INSERT"));
    }
}
