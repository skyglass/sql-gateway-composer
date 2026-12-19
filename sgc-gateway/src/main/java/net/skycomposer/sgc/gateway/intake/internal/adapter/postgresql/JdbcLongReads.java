package net.skycomposer.sgc.gateway.intake.internal.adapter.postgresql;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import net.skycomposer.sgc.gateway.ExpiringRecords;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.domain.LongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;
import net.skycomposer.sgc.gateway.intake.domain.StoredLongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadLease;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;

/**
 * The long reads in the table {@code sgc_long_read} of the configuration database (ADR-77, ADR-144); the submissions of
 * one login are decided one at a time under a transaction-scoped advisory lock, so every instance counts the same reads.
 */
@SecondaryAdapter
@Component
class JdbcLongReads implements LongReads, ExpiringRecords {
    private static final String COLUMNS = "query_id, login, idempotency_key, fingerprint, reference, state, "
            + "submitted_at, started_at, ended_at, row_count, lease_holder, sqlstate, message, result_columns, "
            + "result_dropped";
    private static final String SELECT_READS = "SELECT " + COLUMNS + " FROM sgc.sgc_long_read WHERE ";
    private static final String LOGIN = "login";
    private static final String STATE = "state";
    private static final String NOT_ENDED = "state IN ('SUBMITTED', 'RUNNING')";
    private static final String QUERY_ID = "queryId";
    private static final String IDS = "ids";

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    JdbcLongReads(final JdbcClient jdbc, final PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactions);
    }

    @Override
    public LongReadAdmission.Admission admit(final String login, final String reference, final LongReadLease lease,
            final Function<List<LongRead>, LongReadAdmission.Admission> decide) {
        return this.transactions.execute(_ -> {
            this.jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:login, 0))").param(LOGIN, login)
                    .query((row, _) -> 1).list();
            final List<LongRead> known = this.jdbc.sql(SELECT_READS + "login = "
                    + ":login").param(LOGIN, login).query((row, _) -> stored(row).read()).list();
            final LongReadAdmission.Admission decided = decide.apply(known);
            if (decided instanceof LongReadAdmission.Admission.Admitted(final LongRead read)) {
                insert(read, reference, lease);
            }
            return decided;
        });
    }

    private void insert(final LongRead read, final String reference, final LongReadLease lease) {
        final LongRead.Submission submission = read.submission();
        this.jdbc.sql("""
                INSERT INTO sgc.sgc_long_read (query_id, login, idempotency_key, fingerprint, reference, state,
                    submitted_at, lease_holder, lease_until)
                VALUES (:queryId, :login, :key, :fingerprint, :reference, :state, :submittedAt, :holder, :until)
                """).param(QUERY_ID, submission.queryId()).param(LOGIN, submission.login())
                .param("key", submission.key()).param("fingerprint", submission.sql()).param("reference", reference)
                .param(STATE, read.state().name()).param("submittedAt", Timestamp.from(submission.submittedAt()))
                .param("holder", lease.instance()).param("until", Timestamp.from(lease.until())).update();
    }

    @Override
    public Optional<StoredLongRead> find(final String queryId) {
        return this.jdbc.sql(SELECT_READS + "query_id = :queryId")
                .param(QUERY_ID, queryId).query((row, _) -> stored(row)).optional();
    }

    @Override
    public boolean save(final LongRead read, final List<String> columns) {
        final LongRead.Progress progress = read.progress();
        return this.jdbc.sql("""
                UPDATE sgc.sgc_long_read SET state = :state, started_at = :startedAt, ended_at = :endedAt,
                    row_count = :rowCount, lease_holder = :holder, sqlstate = :sqlState, message = :message,
                    result_columns = :columns
                WHERE query_id = :queryId
                  AND (state IN ('SUBMITTED', 'RUNNING') OR (state = 'COMPLETED' AND :state = 'EXPIRED'))
                """).param(QUERY_ID, read.submission().queryId()).param(STATE, read.state().name())
                .param("startedAt", timestamp(progress.startedAt())).param("endedAt", timestamp(progress.endedAt()))
                .param("rowCount", progress.rowCount()).param("holder", progress.leaseHolder())
                .param("sqlState", progress.failure() == null ? null : progress.failure().sqlState())
                .param("message", progress.failure() == null ? null : progress.failure().message())
                .param("columns", columns.toArray(String[]::new)).update() == 1;
    }

    @Override
    public List<String> renew(final String instance, final Instant until, final Collection<String> running) {
        final String[] ids = running.toArray(String[]::new);
        this.jdbc.sql("UPDATE sgc.sgc_long_read SET lease_until = :until WHERE query_id = ANY (:ids) AND lease_holder "
                + "= :instance AND " + NOT_ENDED).param("until", Timestamp.from(until)).param(IDS, ids)
                .param("instance", instance).update();
        return this.jdbc.sql("SELECT query_id FROM sgc.sgc_long_read WHERE query_id = ANY (:ids) AND NOT ("
                + NOT_ENDED + ")").param(IDS, ids).query(String.class).list();
    }

    @Override
    public List<StoredLongRead> lapsed(final Instant now) {
        return this.jdbc.sql(SELECT_READS + "" + NOT_ENDED
                + " AND lease_until < :now").param("now", Timestamp.from(now)).query((row, _) -> stored(row)).list();
    }

    @Override
    public List<StoredLongRead> completedBefore(final Instant before) {
        return this.jdbc.sql(SELECT_READS + "state = 'COMPLETED' AND ended_at "
                + "< :before").param("before", Timestamp.from(before)).query((row, _) -> stored(row)).list();
    }

    @Override
    public List<StoredLongRead> undropped() {
        return this.jdbc.sql(SELECT_READS + "NOT result_dropped AND state IN "
                + "('FAILED', 'CANCELLED', 'EXPIRED')").query((row, _) -> stored(row)).list();
    }

    @Override
    public void dropped(final String queryId) {
        this.jdbc.sql("UPDATE sgc.sgc_long_read SET result_dropped = TRUE WHERE query_id = :queryId")
                .param(QUERY_ID, queryId).update();
    }

    @Override
    public String name() {
        return "long reads";
    }

    @Override
    public int deleteEndedBefore(final Instant cutoff, final int limit) {
        return this.jdbc.sql("""
                DELETE FROM sgc.sgc_long_read WHERE query_id IN (SELECT query_id FROM sgc.sgc_long_read
                    WHERE result_dropped AND ended_at < :cutoff LIMIT :limit)
                """).param("cutoff", Timestamp.from(cutoff)).param("limit", limit).update();
    }

    private static StoredLongRead stored(final ResultSet row) throws SQLException {
        final String sqlState = row.getString("sqlstate");
        final LongRead read = new LongRead(new LongRead.Submission(row.getString("query_id"),
                row.getString("idempotency_key"), row.getString(LOGIN), row.getString("fingerprint"),
                row.getTimestamp("submitted_at").toInstant()),
                new LongRead.Progress(LongReadState.valueOf(row.getString(STATE)), instant(row, "started_at"),
                        instant(row, "ended_at"), row.getLong("row_count"), row.getString("lease_holder"),
                        sqlState == null ? null : new Refusal(sqlState, row.getString("message"))));
        final Array columns = row.getArray("result_columns");
        return new StoredLongRead(read, row.getString("reference"), List.of((String[]) columns.getArray()),
                row.getBoolean("result_dropped"));
    }

    private static Instant instant(final ResultSet row, final String column) throws SQLException {
        final Timestamp time = row.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }

    private static Timestamp timestamp(final Instant time) {
        return time == null ? null : Timestamp.from(time);
    }
}
