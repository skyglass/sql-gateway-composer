package net.skycomposer.sgc.database.postgresql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Applies a buffered schema's write log to PostgreSQL in batches (ADR-149, ADR-210). Each log transaction runs in a
 * savepoint of its own with its session's {@code search_path}, and each write runs as the client sent it, prepared on
 * the server with its parameters as untyped text, so PostgreSQL infers their types as it does for the client's own
 * statement. The applied position, the fence of the leader's term, and the dead letters live in the apply schema's
 * tables, which the applier creates, and commit with the work.
 */
final class PostgresqlLogApplier implements LogApplier {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    private static final Pattern IMPLICIT_SCHEMAS = Pattern.compile("^(?:\"(?:pg_temp(?:_\\d+)?|pg_catalog)\"(?:, |$))+");
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final Set<String> CONFLICTS = Set.of("40001", "40P01", LOCK_NOT_AVAILABLE);
    private static final String MEMBER = "sgc_apply_member";
    private static final String ROLLBACK_MEMBER = "ROLLBACK TO SAVEPOINT " + MEMBER;
    private static final String WRITE = "sgc_apply_write";
    private static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS ";
    /** PostgreSQL's SQLSTATE of a limit a statement exceeded, which a transaction over the changed-row limit gets. */
    static final String PROGRAM_LIMIT_EXCEEDED = "54000";
    private static final String INSERT_INTO = "INSERT INTO ";
    /** How often the applier tries to create its tables while another session holds their lock. */
    static final int DDL_ATTEMPTS = 3;
    /** How long the applier waits for a lock before it gives the statement up, ADR-187. */
    static final Duration LOCK_TIMEOUT = Duration.ofSeconds(5);

    private final Connector connector;
    private final Duration lockTimeout;

    /** Opens a connection of a login to a reference database, and what to release after it closed. */
    @FunctionalInterface
    interface Connector {
        Connected connect(ProviderEndpoint endpoint, LoginCredentials login) throws ProviderException;
    }

    /**
     * An open connection.
     *
     * @param connection the connection
     * @param release    what to release after it closed
     */
    record Connected(Connection connection, Runnable release) {
    }

    PostgresqlLogApplier(final Connector connector) {
        this(connector, LOCK_TIMEOUT);
    }

    PostgresqlLogApplier(final Connector connector, final Duration lockTimeout) {
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
        this.lockTimeout = Objects.requireNonNull(lockTimeout, "lockTimeout must not be null");
    }

    @Override
    public ApplySession open(final ProviderEndpoint endpoint, final LoginCredentials login, final String applySchema)
            throws ProviderException {
        if (!IDENTIFIER.matcher(applySchema).matches()) {
            throw new ProviderException("42602", ErrorMessage.error("E-PG-11")
                    .message("The apply schema {{schema}} is not a lower-case PostgreSQL identifier.", applySchema)
                    .mitigation("Set sgc.gateway.buffer.apply.schema to a name of lower-case letters, digits, and "
                            + "underscores.")
                    .toString(), null);
        }
        final Connected connected = this.connector.connect(endpoint, login);
        final Session session = new Session(connected, applySchema);
        try {
            connected.connection().setAutoCommit(false);
            session.waitForLocksAtMost(this.lockTimeout);
            session.requireSchema(login.user());
            return session;
        } catch (final SQLException exception) {
            session.close();
            throw JdbcProviderSession.refused(exception);
        } catch (final ProviderException exception) {
            session.close();
            throw exception;
        }
    }

    private static final class Session implements ApplySession {
        private final Connected connected;
        private final Connection connection;
        private final String schema;
        private final String positions;
        private final String deadLetters;
        private final String batches;
        private final String positionOf;
        private final String termOf;
        private boolean prepared;
        /** The schema's owner role, which the writes of the current batch run as; empty to run as the apply login. */
        private Optional<String> owner = Optional.empty();
        private String conflict = "";
        private StopKind stopKind = StopKind.CONFLICT;

        private Session(final Connected connected, final String schema) {
            this.connected = connected;
            this.connection = connected.connection();
            this.schema = schema;
            this.positions = schema + ".apply_position";
            this.deadLetters = schema + ".dead_letter";
            this.batches = schema + ".apply_batch";
            this.positionOf = "SELECT position FROM " + this.positions + " WHERE schema_name = ?";
            this.termOf = "SELECT term FROM " + this.positions + " WHERE schema_name = ?";
        }

        /**
         * A lock a client holds, such as the row lock of its open transaction, then ends the statement with
         * {@code 55P03} instead of stopping the log: a batch stops there as a conflict and its next run starts at it.
         */
        // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
        private void waitForLocksAtMost(final Duration timeout) throws SQLException {
            update("SELECT set_config('lock_timeout', ?, false)", timeout.toMillis() + "ms");
            this.connection.commit();
        }

        private void requireSchema(final String user) throws SQLException, ProviderException {
            try (PreparedStatement exists = this.connection
                    .prepareStatement("SELECT 1 FROM pg_namespace WHERE nspname = ?")) {
                exists.setString(1, this.schema);
                try (ResultSet found = exists.executeQuery()) {
                    if (!found.next()) {
                        this.connection.rollback();
                        throw new ProviderException("3F000", ErrorMessage.error("E-PG-12")
                                .message("The apply schema {{schema}} does not exist.", this.schema)
                                .mitigation("Ask the DBA to create the schema {{schema}} and to grant the apply login "
                                        + "{{user}} USAGE and CREATE on it.", this.schema, user)
                                .toString(), null);
                    }
                }
            }
            this.connection.rollback();
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public long position(final String bufferedSchema) throws ProviderException {
            for (int attempt = 1;; ++attempt) {
                try {
                    return createTablesAndReadPosition(bufferedSchema);
                } catch (final SQLException exception) {
                    if (!LOCK_NOT_AVAILABLE.equals(exception.getSQLState()) || attempt >= DDL_ATTEMPTS) {
                        throw failed(exception);
                    }
                    // another session holds the lock of an apply table: give it up and try again
                    rollbackQuietly(exception);
                }
            }
        }

        // [impl -> dsn~autocommit-results-stream-with-a-cursor~1]
        private long createTablesAndReadPosition(final String bufferedSchema) throws SQLException {
            try (Statement statement = this.connection.createStatement()) {
                statement.execute(CREATE_TABLE + this.positions
                        + " (schema_name text PRIMARY KEY, position bigint NOT NULL, term bigint NOT NULL)");
                statement.execute(CREATE_TABLE + this.deadLetters
                        + " (schema_name text NOT NULL, position bigint NOT NULL, transaction_id text NOT NULL, "
                        + "idempotency_key text, sqlstate text NOT NULL, message text NOT NULL, writes jsonb NOT NULL, "
                        + "failed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (schema_name, position))");
                statement.execute(CREATE_TABLE + this.batches
                        + " (schema_name text NOT NULL, term bigint NOT NULL, from_position bigint NOT NULL, "
                        + "to_position bigint NOT NULL, applied integer NOT NULL, dead_letters integer NOT NULL, "
                        + "changed_rows bigint NOT NULL, stopped_by text, applied_at timestamptz NOT NULL DEFAULT now(), "
                        + "PRIMARY KEY (schema_name, to_position))");
                statement.execute("ALTER TABLE " + this.batches + " ADD COLUMN IF NOT EXISTS unchanged_writes integer "
                        + "NOT NULL DEFAULT 0, ADD COLUMN IF NOT EXISTS outcomes jsonb");
                statement.execute("ALTER TABLE " + this.deadLetters + " ADD COLUMN IF NOT EXISTS search_path text");
                update(INSERT_INTO + this.positions + " VALUES (?, 0, 0) ON CONFLICT DO NOTHING", bufferedSchema);
                final long position = read(this.positionOf, bufferedSchema);
                this.connection.commit();
                return position;
            }
        }

        // [impl -> dsn~read-write-routing~1]
        @Override
        public long appliedPosition(final String bufferedSchema) throws ProviderException {
            try {
                final long position = read(this.positionOf, bufferedSchema);
                this.connection.commit();
                return position;
            } catch (final SQLException exception) {
                rollbackQuietly(exception);
                throw failed(exception);
            }
        }

        private void rollbackQuietly(final SQLException cause) {
            try {
                this.connection.rollback();
            } catch (final SQLException ignored) {
                cause.addSuppressed(ignored);
            }
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public BatchApplied apply(final Batch batch) throws ProviderException {
            try {
                final long term = batch.term();
                if (update("UPDATE " + this.positions + " SET term = ? WHERE schema_name = ? AND term <= ?", term,
                        batch.schema(), term) == 0) {
                    final long newer = read(this.termOf, batch.schema());
                    final long position = read(this.positionOf, batch.schema());
                    this.connection.rollback();
                    return new BatchApplied(List.of(), Optional.of(new Stop(StopKind.FENCED,
                            batch.members().getFirst().position(), "term " + newer)), position, Duration.ZERO);
                }
                final long from = read(this.positionOf, batch.schema());
                this.owner = batch.asOwner() ? Optional.of(owner(batch.schema())) : Optional.empty();
                final List<MemberApplied> applied = new ArrayList<>();
                Optional<Stop> stop = Optional.empty();
                long last = from;
                for (final Member member : batch.members()) {
                    if (member.position() <= from) {
                        applied.add(new MemberApplied(member.position(), Outcome.ALREADY_APPLIED, 0, Optional.empty(),
                                Optional.empty()));
                    } else {
                        this.stopKind = StopKind.CONFLICT;
                        final Optional<MemberApplied> done = applyMember(batch, member);
                        if (done.isEmpty()) {
                            stop = Optional.of(new Stop(this.stopKind, member.position(), this.conflict));
                            break;
                        }
                        applied.add(done.get());
                        last = member.position();
                    }
                }
                Duration commitTime = Duration.ZERO;
                if (last > from) {
                    update("UPDATE " + this.positions + " SET position = ? WHERE schema_name = ?", last,
                            batch.schema());
                    recordStatistics(batch, from, last, applied, stop);
                    final long started = System.nanoTime();
                    this.connection.commit();
                    commitTime = Duration.ofNanos(System.nanoTime() - started);
                } else {
                    this.connection.rollback();
                }
                return new BatchApplied(applied, stop, last, commitTime);
            } catch (final SQLException exception) {
                throw failed(exception);
            }
        }

        /** Records the batch's statistics in its own commit, one row per committed batch (ADR-210). */
        private void recordStatistics(final Batch batch, final long from, final long last, final List<MemberApplied> applied,
                final Optional<Stop> stop) throws SQLException {
            final long changedRows = applied.stream().mapToLong(MemberApplied::changedRows).sum();
            final long deadLetterCount = applied.stream().filter(member -> member.outcome() == Outcome.DEAD_LETTER)
                    .count();
            final long done = applied.stream().filter(member -> member.outcome() != Outcome.ALREADY_APPLIED).count();
            final long unchanged = applied.stream().mapToLong(MemberApplied::unchangedWrites).sum();
            update(INSERT_INTO + this.batches + " (schema_name, term, from_position, to_position, applied, "
                    + "dead_letters, changed_rows, stopped_by, unchanged_writes, outcomes) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)", batch.schema(), batch.term(), from, last,
                    (int) (done - deadLetterCount), (int) deadLetterCount, changedRows,
                    stop.map(Stop::detail).orElse(null), (int) unchanged, outcomesJson(batch, applied));
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public List<TransactionOutcome> outcomes(final String bufferedSchema, final long after)
                throws ProviderException {
            final List<TransactionOutcome> outcomes = new ArrayList<>();
            try (PreparedStatement statement = this.connection.prepareStatement("SELECT o.position, o.transaction_id, "
                    + "o.idempotency_key, o.row_counts::text, o.sqlstate FROM " + this.batches + " b, "
                    + "jsonb_to_recordset(b.outcomes) AS o(position bigint, transaction_id text, idempotency_key text, "
                    + "row_counts jsonb, sqlstate text) WHERE b.schema_name = ? AND b.to_position > ? "
                    + "AND o.position > ? ORDER BY o.position")) {
                bind(statement, bufferedSchema, after, after);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        outcomes.add(new TransactionOutcome(result.getLong(1), result.getString(2),
                                Optional.ofNullable(result.getString(3)), counts(result.getString(4)),
                                Optional.ofNullable(result.getString(5))));
                    }
                }
                this.connection.commit();
                return outcomes;
            } catch (final SQLException exception) {
                rollbackQuietly(exception);
                throw failed(exception);
            }
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public Optional<Member> deadLetter(final String bufferedSchema, final String transactionId)
                throws ProviderException {
            try (PreparedStatement statement = this.connection.prepareStatement("SELECT d.position, "
                    + "d.idempotency_key, coalesce(d.search_path, pg_catalog.quote_ident(d.schema_name)), "
                    + "w.value ->> 'sql', ARRAY(SELECT p.value FROM jsonb_array_elements_text(w.value -> 'parameters') "
                    + "WITH ORDINALITY AS p(value, n) ORDER BY p.n) FROM " + this.deadLetters + " d, "
                    + "jsonb_array_elements(d.writes) WITH ORDINALITY AS w(value, n) "
                    + "WHERE d.schema_name = ? AND d.transaction_id = ? ORDER BY w.n")) {
                bind(statement, bufferedSchema, transactionId);
                long position = 0;
                Optional<String> key = Optional.empty();
                String searchPath = null;
                final List<Write> writes = new ArrayList<>();
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        position = result.getLong(1);
                        key = Optional.ofNullable(result.getString(2));
                        searchPath = result.getString(3);
                        writes.add(new Write(result.getString(4),
                                java.util.Arrays.asList((String[]) result.getArray(5).getArray())));
                    }
                }
                this.connection.commit();
                return writes.isEmpty() ? Optional.empty()
                        : Optional.of(new Member(position, transactionId, key, searchPath, writes, Optional.empty()));
            } catch (final SQLException exception) {
                rollbackQuietly(exception);
                throw failed(exception);
            }
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public List<Long> deleteDeadLetters(final String bufferedSchema, final java.time.Instant before)
                throws ProviderException {
            final List<Long> deleted = new ArrayList<>();
            try (PreparedStatement statement = this.connection.prepareStatement("DELETE FROM " + this.deadLetters
                    + " WHERE schema_name = ? AND failed_at < ? RETURNING position")) {
                bind(statement, bufferedSchema, java.sql.Timestamp.from(before));
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        deleted.add(result.getLong(1));
                    }
                }
                this.connection.commit();
                return deleted;
            } catch (final SQLException exception) {
                rollbackQuietly(exception);
                throw failed(exception);
            }
        }

        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        @Override
        public long countDeadLetters(final String bufferedSchema, final java.time.Instant before)
                throws ProviderException {
            try (PreparedStatement statement = this.connection.prepareStatement("SELECT count(*) FROM "
                    + this.deadLetters + " WHERE schema_name = ? AND failed_at < ?")) {
                bind(statement, bufferedSchema, java.sql.Timestamp.from(before));
                try (ResultSet result = statement.executeQuery()) {
                    result.next();
                    final long count = result.getLong(1);
                    this.connection.commit();
                    return count;
                }
            } catch (final SQLException exception) {
                rollbackQuietly(exception);
                throw failed(exception);
            }
        }

        /** @return what the member did, empty after a conflict, which rolled it back to its savepoint */
        private Optional<MemberApplied> applyMember(final Batch batch, final Member member) throws SQLException {
            final String bufferedSchema = batch.schema();
            final Optional<DeadLetter> deadLetter = member.deadLetter().or(() -> member.expiry()
                    .filter(expiry -> java.time.Instant.now().isAfter(expiry.deadline())).map(Expiry::deadLetter));
            if (deadLetter.isPresent()) {
                final DeadLetter kept = deadLetter.get();
                keep(bufferedSchema, member, kept.sqlState(), kept.message());
                return Optional.of(new MemberApplied(member.position(), Outcome.DEAD_LETTER, 0,
                        Optional.of(kept.sqlState()), Optional.of(kept.message())));
            }
            try (Statement statement = this.connection.createStatement()) {
                statement.execute("SAVEPOINT " + MEMBER);
                try {
                    update("SELECT set_config('search_path', ?, true)", explicitSearchPath(member.searchPath()));
                    if (this.owner.isPresent()) {
                        statement.execute("SET LOCAL ROLE " + this.owner.get());
                    }
                    long changedRows = 0;
                    final List<Long> rowCounts = new ArrayList<>(member.writes().size());
                    for (final Write write : member.writes()) {
                        final long changed = write(statement, write);
                        rowCounts.add(changed);
                        changedRows += changed;
                    }
                    if (this.owner.isPresent()) {
                        statement.execute("SET LOCAL ROLE NONE");
                    }
                    if (changedRows > batch.maxChangedRows() && batch.followsReference()) {
                        return refused(statement, PROGRAM_LIMIT_EXCEEDED);
                    }
                    if (changedRows > batch.maxChangedRows()) {
                        return Optional.of(overLimit(statement, bufferedSchema, member, changedRows,
                                batch.maxChangedRows()));
                    }
                    statement.execute("RELEASE SAVEPOINT " + MEMBER);
                    return Optional.of(new MemberApplied(member.position(), Outcome.APPLIED, changedRows,
                            Optional.empty(), Optional.empty(), rowCounts));
                } catch (final SQLException refused) {
                    final String state = Objects.requireNonNullElse(refused.getSQLState(), "");
                    if (transientFailure(state)) {
                        throw refused;
                    }
                    statement.execute(ROLLBACK_MEMBER);
                    deallocate(statement);
                    if (CONFLICTS.contains(state)) {
                        this.conflict = state + ": " + refused.getMessage();
                        return Optional.empty();
                    }
                    if (batch.followsReference()) {
                        this.stopKind = StopKind.REFUSED;
                        this.conflict = state;
                        return Optional.empty();
                    }
                    final String message = Objects.requireNonNullElse(refused.getMessage(), state);
                    keep(bufferedSchema, member, state, message);
                    return Optional.of(new MemberApplied(member.position(), Outcome.DEAD_LETTER, 0,
                            Optional.of(state), Optional.of(message)));
                }
            }
        }

        /**
         * Rolls back a member that a database following its reference refused, which the reference applied: it keeps no
         * dead letter of its own, and the batch stops at it.
         */
        // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
        private Optional<MemberApplied> refused(final Statement statement, final String state) throws SQLException {
            statement.execute(ROLLBACK_MEMBER);
            this.stopKind = StopKind.REFUSED;
            this.conflict = state;
            return Optional.empty();
        }

        /** Rolls back a log transaction that changed more rows than the limit and keeps it as a dead letter. */
        // [impl -> dsn~batched-apply-isolates-a-failing-transaction~1]
        private MemberApplied overLimit(final Statement statement, final String bufferedSchema, final Member member,
                final long changedRows, final long limit) throws SQLException {
            statement.execute(ROLLBACK_MEMBER);
            final String message = ErrorMessage.error("E-PG-23")
                    .message("The transaction changed {{rows}} rows, more than the apply's limit of {{limit}}.",
                            changedRows, limit)
                    .mitigation("Change fewer rows in one transaction, or raise "
                            + "sgc.gateway.buffer.apply.max-changed-rows, and retry the dead letter.").toString();
            keep(bufferedSchema, member, PROGRAM_LIMIT_EXCEEDED, message);
            return new MemberApplied(member.position(), Outcome.DEAD_LETTER, 0, Optional.of(PROGRAM_LIMIT_EXCEEDED),
                    Optional.of(message));
        }

        private void keep(final String bufferedSchema, final Member member, final String state, final String message)
                throws SQLException {
            update(INSERT_INTO + this.deadLetters + " (schema_name, position, transaction_id, "
                    + "idempotency_key, sqlstate, message, writes, search_path) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?) "
                    + "ON CONFLICT DO NOTHING", bufferedSchema, member.position(), member.transactionId(),
                    member.idempotencyKey().orElse(null), state, message, json(member.writes()), member.searchPath());
        }

        /** @return the schema's owner role, quoted as an identifier */
        private String owner(final String schema) throws SQLException, ProviderException {
            try (PreparedStatement statement = this.connection.prepareStatement("SELECT pg_catalog.quote_ident("
                    + "pg_catalog.pg_get_userbyid(nspowner)) FROM pg_catalog.pg_namespace WHERE nspname = ?")) {
                statement.setString(1, schema);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new ProviderException("3F000", ErrorMessage.error("E-PG-22")
                                .message("The schema {{schema}} the apply writes as its owner does not exist.", schema)
                                .mitigation("Create the schema on the database, owned by its owner role, as the user "
                                        + "guide shows.").toString(), null);
                    }
                    return rows.getString(1);
                }
            }
        }

        private long write(final Statement statement, final Write write) throws SQLException {
            statement.setEscapeProcessing(false);
            if (write.parameters().isEmpty()) {
                statement.execute(write.sql());
                return Math.max(0, statement.getLargeUpdateCount());
            }
            statement.execute("PREPARE " + WRITE + " AS " + write.sql());
            this.prepared = true;
            final String values = write.parameters().stream().map(PostgresqlLogApplier::literal)
                    .collect(java.util.stream.Collectors.joining(", "));
            statement.execute("EXECUTE " + WRITE + "(" + values + ")");
            final long changed = Math.max(0, statement.getLargeUpdateCount());
            deallocate(statement);
            return changed;
        }

        private void deallocate(final Statement statement) throws SQLException {
            if (this.prepared) {
                statement.execute("DEALLOCATE " + WRITE);
                this.prepared = false;
            }
        }

        private static boolean transientFailure(final String state) {
            return state.isEmpty() || state.startsWith("08") || state.startsWith("53") || state.startsWith("57P")
                    || state.startsWith("58");
        }

        private int update(final String sql, final Object... values) throws SQLException {
            try (PreparedStatement statement = this.connection.prepareStatement(sql)) {
                bind(statement, values);
                return statement.execute() ? 0 : statement.getUpdateCount();
            }
        }

        private long read(final String sql, final Object... values) throws SQLException {
            try (PreparedStatement statement = this.connection.prepareStatement(sql)) {
                bind(statement, values);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getLong(1) : 0;
                }
            }
        }

        private static void bind(final PreparedStatement statement, final Object... values) throws SQLException {
            for (int index = 0; index < values.length; ++index) {
                statement.setObject(index + 1, values[index]);
            }
        }

        // [impl -> dsn~buffered-asynchronous-writes~1]
        @Override
        public Set<String> usable(final Set<String> schemas) throws ProviderException {
            if (schemas.isEmpty()) {
                return Set.of();
            }
            try (PreparedStatement asked = this.connection.prepareStatement("SELECT n.nspname FROM "
                    + "pg_catalog.pg_namespace n WHERE n.nspname = ANY (?) "
                    + "AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')")) {
                asked.setArray(1, this.connection.createArrayOf("text", schemas.toArray()));
                final Set<String> usable = new java.util.HashSet<>();
                try (ResultSet result = asked.executeQuery()) {
                    while (result.next()) {
                        usable.add(result.getString(1));
                    }
                }
                this.connection.rollback();
                return Set.copyOf(usable);
            } catch (final SQLException exception) {
                throw failed(exception);
            }
        }

        private ProviderException failed(final SQLException exception) {
            try {
                this.connection.rollback();
            } catch (final SQLException ignored) {
                exception.addSuppressed(ignored);
            }
            this.prepared = false;
            return JdbcProviderSession.refused(exception);
        }

        @Override
        public void close() {
            try {
                this.connection.close();
            } catch (final SQLException _) {
                // the connection is gone either way
            } finally {
                this.connected.release().run();
            }
        }
    }

    /**
     * @param searchPath the session's search path at intake, with the schemas PostgreSQL searches implicitly in front
     * @return the path without them: PostgreSQL still searches them first, and a structure change creates its relation
     *         in the session's own first schema, as it did in the client's session
     */
    static String explicitSearchPath(final String searchPath) {
        return IMPLICIT_SCHEMAS.matcher(searchPath).replaceFirst("");
    }

    /**
     * @param value a parameter's text, {@code null} for SQL {@code NULL}
     * @return an untyped string literal, which PostgreSQL converts to the parameter's inferred type
     */
    static String literal(final String value) {
        return value == null ? "NULL" : "E'" + value.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /** @return the outcomes of a commit's applied and dead-lettered members, without bound values or messages */
    static String outcomesJson(final Batch batch, final List<MemberApplied> applied) {
        final Map<Long, Member> members = new java.util.HashMap<>();
        batch.members().forEach(member -> members.put(member.position(), member));
        final StringBuilder json = new StringBuilder("[");
        for (final MemberApplied done : applied) {
            if (done.outcome() == Outcome.ALREADY_APPLIED) {
                continue;
            }
            final Member member = members.get(done.position());
            json.append(json.length() > 1 ? ",{\"position\":" : "{\"position\":").append(done.position())
                    .append(",\"transaction_id\":");
            text(json, member.transactionId());
            json.append(",\"idempotency_key\":");
            final Optional<String> key = member.idempotencyKey();
            if (key.isPresent()) {
                text(json, key.get());
            } else {
                json.append("null");
            }
            json.append(",\"row_counts\":").append(done.rowCounts().toString().replace(" ", "")).append(",\"sqlstate\":");
            final Optional<String> sqlState = done.sqlState();
            if (sqlState.isPresent()) {
                text(json, sqlState.get());
            } else {
                json.append("null");
            }
            json.append('}');
        }
        return json.append(']').toString();
    }

    /** @return the row counts of a JSON array such as {@code [1, 0]} */
    static List<Long> counts(final String array) {
        final String inner = array == null ? "" : array.replaceAll("[\\[\\]\\s]", "");
        return inner.isEmpty() ? List.of() : java.util.Arrays.stream(inner.split(",")).map(Long::valueOf).toList();
    }

    /** @return the writes as a JSON array of their statements and parameters, for the dead letter */
    static String json(final List<Write> writes) {
        final StringBuilder json = new StringBuilder("[");
        for (final Write write : writes) {
            json.append(json.length() > 1 ? ",{\"sql\":" : "{\"sql\":");
            text(json, write.sql());
            json.append(",\"parameters\":[");
            for (int index = 0; index < write.parameters().size(); ++index) {
                if (index > 0) {
                    json.append(',');
                }
                final String value = write.parameters().get(index);
                if (value == null) {
                    json.append("null");
                } else {
                    text(json, value);
                }
            }
            json.append("]}");
        }
        return json.append(']').toString();
    }

    private static void text(final StringBuilder json, final String value) {
        json.append('"');
        for (int index = 0; index < value.length(); ++index) {
            final char character = value.charAt(index);
            switch (character) {
            case '"' -> json.append("\\\"");
            case '\\' -> json.append("\\\\");
            case '\n' -> json.append("\\n");
            case '\r' -> json.append("\\r");
            case '\t' -> json.append("\\t");
            default -> {
                if (character < 0x20) {
                    json.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) character));
                } else {
                    json.append(character);
                }
            }
            }
        }
        json.append('"');
    }
}
