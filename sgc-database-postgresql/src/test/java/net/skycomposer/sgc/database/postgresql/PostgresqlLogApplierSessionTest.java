package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LogApplier.Batch;
import net.skycomposer.sgc.database.spi.LogApplier.BatchApplied;
import net.skycomposer.sgc.database.spi.LogApplier.Member;
import net.skycomposer.sgc.database.spi.LogApplier.Outcome;
import net.skycomposer.sgc.database.spi.LogApplier.StopKind;
import net.skycomposer.sgc.database.spi.LogApplier.Write;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;

/** The applier's statements and its decisions on the database's answers, on a JDBC connection that records them. */
class PostgresqlLogApplierSessionTest {
    private final List<String> calls = new ArrayList<>();
    private Connection connection;
    private final List<String> executed = new ArrayList<>();
    private final Map<String, SQLException> refusals = new HashMap<>();
    private final AtomicBoolean released = new AtomicBoolean();
    private boolean schemaExists = true;
    private int fenceRows = 1;
    private long position;
    private LogApplier.ApplySession session;
    private final java.util.Deque<String> usableRows = new java.util.ArrayDeque<>();
    private boolean refuseTheQuestion;

    @BeforeEach
    void aConnectionThatRecordsItsStatements() throws Exception {
        final Statement statement = fake(Statement.class, (method, arguments) -> switch (method) {
            case "execute" -> {
                final String sql = (String) arguments[0];
                this.executed.add(sql);
                for (final Map.Entry<String, SQLException> refusal : this.refusals.entrySet()) {
                    if (sql.contains(refusal.getKey())) {
                        throw refusal.getValue();
                    }
                }
                yield false;
            }
            case "getLargeUpdateCount" -> 1L;
            default -> null;
        });
        this.connection = fake(Connection.class, (method, arguments) -> {
            this.calls.add(method);
            return switch (method) {
                case "createStatement" -> statement;
                case "prepareStatement" -> prepared((String) arguments[0]);
                default -> null;
            };
        });
        this.session = new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier.Connected(
                this.connection, () -> this.released.set(true))).open(null, login(), "sgc_apply");
    }

    private PreparedStatement prepared(final String sql) {
        if (sql.contains("has_schema_privilege")) {
            return asked();
        }
        final ResultSet result = fake(ResultSet.class, (method, arguments) -> switch (method) {
            case "next" -> !sql.contains("pg_namespace") || this.schemaExists;
            case "getLong" -> sql.startsWith("SELECT term") ? 9L : this.position;
            default -> null;
        });
        return fake(PreparedStatement.class, (method, arguments) -> switch (method) {
            case "executeQuery" -> result;
            case "execute" -> {
                this.executed.add(sql);
                yield sql.startsWith("SELECT");
            }
            case "getUpdateCount" -> sql.contains("SET term") ? this.fenceRows : 1;
            default -> null;
        });
    }

    private PreparedStatement asked() {
        final java.util.concurrent.atomic.AtomicReference<String> current = new java.util.concurrent.atomic.AtomicReference<>();
        final ResultSet result = fake(ResultSet.class, (method, arguments) -> switch (method) {
            case "next" -> {
                current.set(this.usableRows.poll());
                yield current.get() != null;
            }
            case "getString" -> current.get();
            default -> null;
        });
        return fake(PreparedStatement.class, (method, arguments) -> {
            if ("executeQuery".equals(method)) {
                if (this.refuseTheQuestion) {
                    throw new SQLException("terminating connection", "57P01");
                }
                return result;
            }
            return null;
        });
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void asksWhichSchemasTheApplyLoginMayUseAndEndsItsReadTransaction() throws ProviderException {
        this.usableRows.add("transfers");
        this.calls.clear();

        assertThat(this.session.usable(java.util.Set.of("transfers", "card_feed"))).containsExactly("transfers");
        assertThat(this.calls).contains("createArrayOf", "rollback");
        assertThat(this.session.usable(java.util.Set.of())).isEmpty();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsTheAppliedPositionWithoutCreatingTablesAndEndsItsReadTransaction() throws ProviderException {
        this.position = 7;
        this.calls.clear();
        this.executed.clear();

        assertThat(this.session.appliedPosition("transfers")).isEqualTo(7);
        assertThat(this.calls).contains("commit");
        assertThat(this.executed).noneMatch(sql -> sql.startsWith("CREATE"));
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void aPositionThatCannotBeReadIsTheProvidersFailureAndRollsBack() throws ProviderException {
        this.connection = fake(Connection.class, (method, arguments) -> {
            this.calls.add(method);
            if ("prepareStatement".equals(method) && ((String) arguments[0]).startsWith("SELECT position")) {
                throw new SQLException("terminating connection", "57P01");
            }
            return "prepareStatement".equals(method) ? prepared((String) arguments[0]) : null;
        });
        final LogApplier.ApplySession lost = new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier
                .Connected(this.connection, () -> this.released.set(true))).open(null, login(), "sgc_apply");

        assertThatThrownBy(() -> lost.appliedPosition("transfers")).isInstanceOf(ProviderException.class);
        assertThat(this.calls).contains("rollback");
    }

    @Test
    void aRefusedQuestionIsTheProvidersFailure() {
        this.refuseTheQuestion = true;

        assertThatThrownBy(() -> this.session.usable(java.util.Set.of("transfers")))
                .isInstanceOf(ProviderException.class);
        assertThat(this.calls).contains("rollback");
    }

    @FunctionalInterface
    private interface Behavior {
        Object answer(String method, Object[] arguments) throws SQLException;
    }

    private static <T> T fake(final Class<T> type, final Behavior behavior) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (proxy, method, arguments) -> {
                    final Object answer = behavior.answer(method.getName(), arguments == null ? new Object[0]
                            : arguments);
                    if (answer == null && method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (answer == null && method.getReturnType() == int.class) {
                        return 0;
                    }
                    return answer;
                }));
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void appliesEachMemberInASavepointWithItsSearchPathAndMovesThePositionInTheCommit() throws Exception {
        this.position = 1;
        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"),
                member(2, "2"), new Member(3, "tx-3", Optional.of("pay-1"), "\"transfers\"",
                        List.of(new Write("DELETE FROM transfer WHERE id = 0", List.of()))))));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(
                Outcome.ALREADY_APPLIED, Outcome.APPLIED, Outcome.APPLIED);
        assertThat(done.position()).isEqualTo(3);
        assertThat(done.stop()).isEmpty();
        assertThat(this.executed).contains("SAVEPOINT sgc_apply_member",
                "PREPARE sgc_apply_write AS INSERT INTO transfer (id, note) VALUES ($1, $2)",
                "EXECUTE sgc_apply_write(E'2', NULL)", "DEALLOCATE sgc_apply_write",
                "DELETE FROM transfer WHERE id = 0", "RELEASE SAVEPOINT sgc_apply_member",
                "UPDATE sgc_apply.apply_position SET position = ? WHERE schema_name = ?");
        assertThat(this.calls).contains("commit");
    }

    @Test
    void aDataErrorRollsTheMemberBackAndKeepsItAsADeadLetter() throws Exception {
        this.refusals.put("EXECUTE sgc_apply_write(E'2'", new SQLException("duplicate key", "23505"));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"),
                member(2, "2"))));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(Outcome.APPLIED,
                Outcome.DEAD_LETTER);
        assertThat(done.members().get(1).sqlState()).contains("23505");
        assertThat(this.executed).contains("ROLLBACK TO SAVEPOINT sgc_apply_member").anyMatch(sql -> sql.startsWith(
                "INSERT INTO sgc_apply.dead_letter"));
        assertThat(this.executed.stream().filter("DEALLOCATE sgc_apply_write"::equals)).hasSize(2);
        assertThat(done.position()).isEqualTo(2);
    }

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void aMemberWhoseDeadlinePassedWhileItsBatchWaitedIsKeptAsADeadLetterWithoutRunningItsWrites() throws Exception {
        final Write write = new Write("INSERT INTO transfer (id) VALUES ($1)", Arrays.asList("2"));
        final LogApplier.DeadLetter late = new LogApplier.DeadLetter("57014", "W-SGC-139: late");
        final Member expired = new Member(2, "tx-2", Optional.empty(), "\"transfers\"", List.of(write),
                Optional.empty(), Optional.of(new LogApplier.Expiry(java.time.Instant.now().minusSeconds(1), late)));
        final Member inTime = new Member(3, "tx-3", Optional.empty(), "\"transfers\"", List.of(write),
                Optional.empty(), Optional.of(new LogApplier.Expiry(java.time.Instant.now().plusSeconds(60), late)));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"), expired,
                inTime), false));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(Outcome.APPLIED,
                Outcome.DEAD_LETTER, Outcome.APPLIED);
        assertThat(done.members().get(1).sqlState()).contains("57014");
        assertThat(done.members().get(1).message()).contains("W-SGC-139: late");
        assertThat(this.executed).as("a savepoint for each member that ran").filteredOn(sql -> sql.equals(
                "SAVEPOINT sgc_apply_member")).hasSize(2);
        assertThat(done.position()).isEqualTo(3);
    }

    @Test
    void aTransactionOverTheChangedRowLimitIsRolledBackAndKeptAsADeadLetter() throws Exception {
        final Write write = new Write("UPDATE transfer SET note = $1", Arrays.asList("x"));
        final Member twoWrites = new Member(2, "tx-2", Optional.empty(), "\"transfers\"", List.of(write, write));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"), twoWrites,
                member(3, "3")), false, 1));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(Outcome.APPLIED,
                Outcome.DEAD_LETTER, Outcome.APPLIED);
        assertThat(done.members().get(1).sqlState()).contains(PostgresqlLogApplier.PROGRAM_LIMIT_EXCEEDED);
        assertThat(done.members().get(1).message()).hasValueSatisfying(message -> assertThat(message)
                .startsWith("E-PG-23").contains("2 rows").contains("max-changed-rows"));
        assertThat(this.executed).contains("ROLLBACK TO SAVEPOINT sgc_apply_member");
        assertThat(done.position()).isEqualTo(3);
    }

    @Test
    void refusesABatchWithoutAPositiveLimitOfChangedRows() {
        final List<Member> members = List.of(member(1, "1"));
        assertThatThrownBy(() -> new Batch("transfers", 9, members, false, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("changed rows");
    }

    @Test
    void aMemberTheGatewayDecidedIsKeptAsADeadLetterWithoutRunning() throws Exception {
        final Member expired = new Member(2, "tx-2", Optional.of("pay-2"), "\"transfers\"", member(2, "2").writes(),
                Optional.of(new LogApplier.DeadLetter("57014", "W-SGC-139: the deadline passed")));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"), expired)));

        assertThat(done.members()).extracting(LogApplier.MemberApplied::outcome).containsExactly(Outcome.APPLIED,
                Outcome.DEAD_LETTER);
        assertThat(done.members().get(1).sqlState()).contains("57014");
        assertThat(this.executed).noneMatch(sql -> sql.contains("E'2'"))
                .anyMatch(sql -> sql.startsWith("INSERT INTO sgc_apply.dead_letter"));
        assertThat(done.position()).isEqualTo(2);
    }

    @Test
    void aConflictStopsTheBatchAtItsMemberAndCommitsTheOnesBefore() throws Exception {
        this.refusals.put("EXECUTE sgc_apply_write(E'2'", new SQLException("deadlock detected", "40P01"));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"),
                member(2, "2"), member(3, "3"))));

        assertThat(done.members()).hasSize(1);
        assertThat(done.stop()).hasValueSatisfying(stop -> {
            assertThat(stop.kind()).isEqualTo(StopKind.CONFLICT);
            assertThat(stop.position()).isEqualTo(2);
            assertThat(stop.detail()).startsWith("40P01");
        });
        assertThat(done.position()).isEqualTo(1);
        assertThat(this.calls).contains("commit");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aFollowerThatRefusesAMemberStopsBeforeItAndKeepsNoDeadLetterOfItsOwn() throws Exception {
        this.refusals.put("EXECUTE sgc_apply_write(E'2'", new SQLException("duplicate key", "23505"));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"),
                member(2, "2"), member(3, "3")), false, Long.MAX_VALUE, true));

        assertThat(done.members()).hasSize(1);
        assertThat(done.stop()).hasValueSatisfying(stop -> {
            assertThat(stop.kind()).isEqualTo(StopKind.REFUSED);
            assertThat(stop.position()).isEqualTo(2);
            assertThat(stop.detail()).isEqualTo("23505");
        });
        assertThat(done.position()).isEqualTo(1);
        assertThat(this.executed).noneMatch(sql -> sql.startsWith("INSERT INTO sgc_apply.dead_letter "));
        assertThat(this.calls).contains("commit");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aFollowerThatChangesMoreRowsThanTheLimitStopsBeforeTheMember() throws Exception {
        final Write write = new Write("UPDATE transfer SET note = $1", Arrays.asList("x"));
        final Member twoWrites = new Member(1, "tx-1", Optional.empty(), "\"transfers\"", List.of(write, write));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(twoWrites), false, 1, true));

        assertThat(done.members()).isEmpty();
        assertThat(done.stop()).hasValueSatisfying(stop -> {
            assertThat(stop.kind()).isEqualTo(StopKind.REFUSED);
            assertThat(stop.detail()).isEqualTo("54000");
        });
        assertThat(this.executed).contains("ROLLBACK TO SAVEPOINT sgc_apply_member")
                .noneMatch(sql -> sql.startsWith("INSERT INTO sgc_apply.dead_letter "));
    }

    @Test
    void aConflictAtTheFirstMemberCommitsNothing() throws Exception {
        this.refusals.put("EXECUTE sgc_apply_write(E'1'", new SQLException("could not serialize", "40001"));

        final BatchApplied done = this.session.apply(new Batch("transfers", 9, List.of(member(1, "1"))));

        assertThat(done.members()).isEmpty();
        assertThat(done.position()).isZero();
        assertThat(this.calls).contains("rollback");
    }

    @Test
    void aFormerLeadersBatchIsFenced() throws Exception {
        this.fenceRows = 0;
        this.position = 4;

        final BatchApplied done = this.session.apply(new Batch("transfers", 8, List.of(member(5, "5"))));

        assertThat(done.stop()).hasValueSatisfying(stop -> {
            assertThat(stop.kind()).isEqualTo(StopKind.FENCED);
            assertThat(stop.detail()).isEqualTo("term 9");
        });
        assertThat(done.position()).isEqualTo(4);
        assertThat(this.executed).noneMatch(sql -> sql.startsWith("SAVEPOINT"));
    }

    @Test
    void aLostConnectionFailsTheWholeBatch() {
        this.refusals.put("EXECUTE sgc_apply_write(E'1'", new SQLException("connection lost", "08006"));

        assertThatThrownBy(() -> this.session.apply(new Batch("transfers", 9, List.of(member(1, "1")))))
                .isInstanceOfSatisfying(ProviderException.class, failed -> assertThat(failed.sqlState())
                        .isEqualTo("08006"));
    }

    @Test
    void createsTheApplyTablesAndTheSchemasPositionAtItsFirstUse() throws Exception {
        this.position = 0;

        assertThat(this.session.position("transfers")).isZero();

        assertThat(this.executed).anyMatch(sql -> sql.startsWith("CREATE TABLE IF NOT EXISTS sgc_apply.apply_position"))
                .anyMatch(sql -> sql.startsWith("CREATE TABLE IF NOT EXISTS sgc_apply.dead_letter"))
                .anyMatch(sql -> sql.startsWith("INSERT INTO sgc_apply.apply_position"));
        this.refusals.put("CREATE TABLE", new SQLException("permission denied for schema sgc_apply", "42501"));
        assertThatThrownBy(() -> this.session.position("transfers")).isInstanceOf(ProviderException.class);
        this.session.close();
        assertThat(this.released).isTrue();
    }

    @Test
    void refusesAMissingApplySchemaAndReleasesTheConnection() {
        this.schemaExists = false;
        this.released.set(false);

        assertThatThrownBy(() -> new PostgresqlLogApplier((endpoint, login) -> new PostgresqlLogApplier.Connected(
                this.connection, () -> this.released.set(true))).open(null, login(), "sgc_apply"))
                .isInstanceOfSatisfying(ProviderException.class, refused -> assertThat(refused.getMessage())
                        .startsWith("E-PG-12"));
        assertThat(this.released).isTrue();
    }

    private static Member member(final long position, final String id) {
        return new Member(position, "tx-" + position, Optional.empty(), "\"transfers\"", List.of(new Write(
                "INSERT INTO transfer (id, note) VALUES ($1, $2)", Arrays.asList(id, null))));
    }

    private static LoginCredentials login() {
        return new LoginCredentials.Password("sgc_apply", new char[0]);
    }
}
