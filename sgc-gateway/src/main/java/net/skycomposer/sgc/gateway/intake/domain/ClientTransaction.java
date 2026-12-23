package net.skycomposer.sgc.gateway.intake.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * The open transaction of one client session as the gateway keeps it (ADR-149, ADR-150,
 * {@code dom~client-transaction~1}): its first write chooses its write mode, a later write with the other mode is
 * refused, its asynchronous writes are held until it ends, and a refusal fails it until it ends, as PostgreSQL fails a
 * transaction at an error. The session's {@code sgc.write_mode} and {@code sgc.idempotency_key} settings choose the
 * mode and the key of a write without a marker.
 *
 * @param sessionMode the write mode {@code SET sgc.write_mode} chose for the session
 * @param localMode   the write mode {@code SET LOCAL sgc.write_mode} chose for the open transaction
 * @param localKey    the idempotency key {@code SET LOCAL sgc.idempotency_key} gave the open transaction
 * @param chosen      the write mode the transaction's first write chose
 * @param held        the asynchronous writes the open transaction holds
 * @param failed      whether the gateway refused a statement of the open transaction
 * @param wroteDirectly whether the transaction block wrote a schema straight to its database, which a write held for a
 *                      schema's transaction log cannot commit with
 */
@ValueObject
public record ClientTransaction(Optional<WriteMode> sessionMode, Optional<WriteMode> localMode,
        Optional<String> localKey, Optional<WriteMode> chosen, Optional<HeldWrites> held, boolean failed,
        boolean wroteDirectly) {
    /** PostgreSQL's {@code invalid_transaction_state}. */
    public static final String INVALID_TRANSACTION_STATE = "25000";
    /** PostgreSQL's {@code in_failed_sql_transaction}. */
    public static final String IN_FAILED_TRANSACTION = "25P02";
    /** PostgreSQL's {@code feature_not_supported}. */
    public static final String NOT_SUPPORTED = "0A000";
    /** PostgreSQL's {@code invalid_parameter_value}. */
    public static final String INVALID_PARAMETER_VALUE = "22023";

    private static final String START = "start";
    private static final Set<String> CONTROL_VERBS = Set.of("begin", START, "commit", "end", "rollback", "abort",
            "savepoint", "release");
    private static final Pattern WORD_SEPARATORS = Pattern.compile("[^a-z_]++");
    private static final Pattern SET = Pattern.compile(
            "set\\s++(?:(local|session)\\s++)?sgc\\.(write_mode|idempotency_key)\\s*+(?:=|\\bto\\b)\\s*+(.*)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern RESET = Pattern.compile("reset\\s++sgc\\.(write_mode|idempotency_key)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]*+", Pattern.CASE_INSENSITIVE);

    /** How a statement ends or changes the transaction block it runs in. */
    public enum Control {
        /** {@code BEGIN} or {@code START TRANSACTION} */
        BEGIN,
        /** {@code COMMIT} or {@code END} */
        COMMIT,
        /** {@code ROLLBACK} or {@code ABORT} */
        ROLLBACK,
        /** {@code SAVEPOINT}, {@code RELEASE}, or {@code ROLLBACK TO} */
        SAVEPOINT,
        /** none of these, also {@code COMMIT PREPARED} and {@code ROLLBACK PREPARED} */
        NONE
    }

    /**
     * The asynchronous writes of the open transaction, all into one schema.
     *
     * @param reference      the schema's reference
     * @param schema         the schema
     * @param searchPath     the session's search path at the first write
     * @param idempotencyKey the transaction's idempotency key
     * @param writes         the writes in order
     * @param producer       the transaction's producer, from the first marker that names one
     * @param deadline       the transaction's deadline after its acceptance, from the first marker that gives one
     */
    public record HeldWrites(String reference, String schema, SessionSearchPath searchPath,
            Optional<String> idempotencyKey, List<HeldWrite> writes, Optional<WriteModeMarker.Producer> producer,
            Optional<java.time.Duration> deadline) {
        /** Copies the writes. */
        public HeldWrites {
            writes = List.copyOf(writes);
            Objects.requireNonNull(producer, "producer");
            Objects.requireNonNull(deadline, "deadline");
        }

        /**
         * Writes without a producer and a deadline.
         *
         * @param reference      the schema's reference
         * @param schema         the schema
         * @param searchPath     the session's search path at the first write
         * @param idempotencyKey the transaction's idempotency key
         * @param writes         the writes in order
         */
        public HeldWrites(final String reference, final String schema, final SessionSearchPath searchPath,
                final Optional<String> idempotencyKey, final List<HeldWrite> writes) {
            this(reference, schema, searchPath, idempotencyKey, writes, Optional.empty(), Optional.empty());
        }
    }

    /**
     * One asynchronous write of a transaction.
     *
     * @param sql        the statement as the client sent it, or as the gateway pinned it
     * @param parameters the text values of its bound parameters, {@code null} for SQL {@code NULL}
     * @param decided    the parameters the gateway decided, by their index from 0, with what fills them (ADR-214)
     */
    public record HeldWrite(String sql, List<String> parameters,
            java.util.SortedMap<Integer, net.skycomposer.sgc.database.spi.SlotKind> decided) {
        /** Copies the parameters, which may be {@code null}. */
        public HeldWrite {
            Objects.requireNonNull(sql, "sql");
            parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
            decided = Collections.unmodifiableSortedMap(new java.util.TreeMap<>(decided));
        }

        /**
         * @param sql        the statement as the client sent it
         * @param parameters the text values of its bound parameters, {@code null} for SQL {@code NULL}
         */
        public HeldWrite(final String sql, final List<String> parameters) {
            this(sql, parameters, new java.util.TreeMap<>());
        }
    }

    /**
     * A setting of the session that the gateway reads: {@code sgc.write_mode} or {@code sgc.idempotency_key}.
     *
     * @param name  {@code write_mode} or {@code idempotency_key}
     * @param value the value; empty for {@code RESET}
     * @param local whether {@code SET LOCAL} set it for the open transaction only
     */
    public record Setting(String name, Optional<String> value, boolean local) {
    }

    /**
     * The transaction after a rule, or why the statement is refused.
     *
     * @param transaction the transaction afterwards
     * @param refusal     why the statement is refused; empty when it is not
     */
    public record Step(ClientTransaction transaction, Optional<Refusal> refusal) {
    }

    /** Copies what may be absent. */
    public ClientTransaction {
        Objects.requireNonNull(sessionMode, "sessionMode");
        Objects.requireNonNull(localMode, "localMode");
        Objects.requireNonNull(localKey, "localKey");
        Objects.requireNonNull(chosen, "chosen");
        Objects.requireNonNull(held, "held");
    }

    /** @return the state of a new session: no transaction, no setting */
    public static ClientTransaction none() {
        return new ClientTransaction(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), false, false);
    }

    /**
     * @param sql a statement as the client sent it
     * @return how it ends or changes its transaction block
     */
    public static Control control(final String sql) {
        final String[] words = WORD_SEPARATORS.split(withoutLeadingComments(sql).toLowerCase(Locale.ROOT), 5);
        final String verb = words[0];
        if (!CONTROL_VERBS.contains(verb) || START.equals(verb) && (words.length < 2
                || !"transaction".equals(words[1]))) {
            return Control.NONE;
        }
        int next = START.equals(verb) ? 2 : 1;
        if (next < words.length && ("work".equals(words[next]) || "transaction".equals(words[next]))) {
            ++next;
        }
        final Optional<String> then = next < words.length && ("to".equals(words[next])
                || "prepared".equals(words[next])) ? Optional.of(words[next]) : Optional.empty();
        if (then.filter("prepared"::equals).isPresent()) {
            return Control.NONE;
        }
        return switch (verb) {
            case "commit", "end" -> Control.COMMIT;
            case "rollback", "abort" -> then.isPresent() ? Control.SAVEPOINT : Control.ROLLBACK;
            case "savepoint", "release" -> Control.SAVEPOINT;
            default -> Control.BEGIN;
        };
    }

    /** @return the statement without the whitespace and comments before its first word */
    private static String withoutLeadingComments(final String sql) {
        int index = 0;
        while (index < sql.length()) {
            if (Character.isWhitespace(sql.charAt(index))) {
                ++index;
            } else if (sql.startsWith("/*", index)) {
                final int end = sql.indexOf("*/", index + 2);
                index = end < 0 ? sql.length() : end + 2;
            } else if (sql.startsWith("--", index)) {
                final int end = sql.indexOf('\n', index);
                index = end < 0 ? sql.length() : end + 1;
            } else {
                break;
            }
        }
        return sql.substring(index);
    }

    /**
     * @param sql a statement as the client sent it
     * @return the gateway's setting it sets or resets; empty for any other statement
     */
    public static Optional<Setting> setting(final String sql) {
        String text = sql.strip();
        if (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).strip();
        }
        final Matcher reset = RESET.matcher(text);
        if (reset.matches()) {
            return Optional.of(new Setting(reset.group(1).toLowerCase(Locale.ROOT), Optional.empty(), false));
        }
        final Matcher set = SET.matcher(text);
        if (!set.matches()) {
            return Optional.empty();
        }
        return value(set.group(3)).map(value -> new Setting(set.group(2).toLowerCase(Locale.ROOT), Optional.of(value),
                "local".equalsIgnoreCase(set.group(1))));
    }

    /** @return a setting's value, quoted or a bare word; empty for anything else */
    private static Optional<String> value(final String written) {
        if (written.length() >= 2 && written.startsWith("'") && written.endsWith("'")
                && written.indexOf('\'', 1) == written.length() - 1) {
            return Optional.of(written.substring(1, written.length() - 1));
        }
        return NAME.matcher(written).matches() ? Optional.of(written) : Optional.empty();
    }

    /**
     * @param inTransaction whether the session is in a transaction block, as the database reported it
     * @param failedThere   whether the database failed the transaction block
     * @return the transaction as the session's status says: outside a block, what the last one kept is gone
     */
    public ClientTransaction observed(final boolean inTransaction, final boolean failedThere) {
        if (!inTransaction) {
            return ended();
        }
        return failedThere && !this.failed ? fail() : this;
    }

    /** @return the transaction refused: it ignores its statements until it ends */
    public ClientTransaction fail() {
        return new ClientTransaction(this.sessionMode, this.localMode, this.localKey, this.chosen, this.held, true,
                this.wroteDirectly);
    }

    /** @return the session after its transaction ended: only the session's own setting stays */
    public ClientTransaction ended() {
        return new ClientTransaction(this.sessionMode, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), false, false);
    }

    /**
     * @param setting       the setting a statement sets
     * @param inTransaction whether the session is in a transaction block; {@code SET LOCAL} outside one changes nothing,
     *                      as in PostgreSQL
     * @return the transaction with the setting, or why its value is refused
     */
    public Step set(final Setting setting, final boolean inTransaction) {
        if (setting.local() && !inTransaction) {
            return new Step(this, Optional.empty());
        }
        if ("idempotency_key".equals(setting.name())) {
            final Optional<String> key = setting.value().filter(value -> !value.isBlank());
            return new Step(new ClientTransaction(this.sessionMode, this.localMode, key, this.chosen, this.held,
                    this.failed, this.wroteDirectly), Optional.empty());
        }
        final Optional<WriteMode> mode;
        final Optional<String> written = setting.value();
        if (written.isEmpty()) {
            mode = Optional.empty();
        } else {
            final String value = written.get().toLowerCase(Locale.ROOT);
            if (!"async".equals(value) && !"sync".equals(value)) {
                return new Step(this, Optional.of(new Refusal(INVALID_PARAMETER_VALUE, ErrorMessage.error("E-SGC-112")
                        .message("sgc.write_mode cannot be {{value}}.", written.get())
                        .mitigation("Set it to 'async' or 'sync'.").toString())));
            }
            mode = Optional.of("async".equals(value) ? WriteMode.ASYNCHRONOUS : WriteMode.SYNCHRONOUS);
        }
        return new Step(setting.local()
                ? new ClientTransaction(this.sessionMode, mode, this.localKey, this.chosen, this.held, this.failed,
                        this.wroteDirectly)
                : new ClientTransaction(mode, this.localMode, this.localKey, this.chosen, this.held, this.failed,
                        this.wroteDirectly),
                Optional.empty());
    }

    /**
     * @param marker the statement's marker
     * @return the statement's write mode: its marker's, else the mode the transaction chose, else the transaction's
     *         setting, else the session's, else synchronous
     */
    public WriteMode modeOf(final Optional<WriteModeMarker> marker) {
        return marker.map(WriteModeMarker::mode).or(() -> this.chosen).or(() -> this.localMode)
                .or(() -> this.sessionMode).orElse(WriteMode.SYNCHRONOUS);
    }

    /**
     * @param marker the statement's marker
     * @return the idempotency key of its marker, else of the transaction's setting
     */
    public Optional<String> keyOf(final Optional<WriteModeMarker> marker) {
        return marker.flatMap(WriteModeMarker::idempotencyKey).or(() -> this.localKey);
    }

    /**
     * @param mode a write's mode in the open transaction
     * @return the transaction with the mode its first write chose, or the refusal of a write with the other mode
     */
    public Step choose(final WriteMode mode) {
        if (this.chosen.isEmpty()) {
            return new Step(new ClientTransaction(this.sessionMode, this.localMode, this.localKey, Optional.of(mode),
                    this.held, this.failed, this.wroteDirectly), Optional.empty());
        }
        if (this.chosen.get() == mode) {
            return new Step(this, Optional.empty());
        }
        return new Step(fail(), Optional.of(new Refusal(INVALID_TRANSACTION_STATE, ErrorMessage.error("E-SGC-94")
                .message("The transaction's first write was {{first}}, and this write is {{this}}.",
                        name(this.chosen.get()), name(mode))
                .mitigation("Write a transaction either asynchronously or synchronously: roll it back and send its "
                        + "writes with one mode.").toString())));
    }

    /**
     * @param reference  the schema's reference
     * @param schema     the schema the write goes into
     * @param searchPath the session's search path
     * @param key        the write's idempotency key
     * @param write      the asynchronous write
     * @return the transaction holding the write, or the refusal of a write into another schema than its first
     */
    public Step hold(final String reference, final String schema, final SessionSearchPath searchPath,
            final Optional<String> key, final HeldWrite write) {
        return hold(reference, schema, searchPath, key, Optional.empty(), write);
    }

    /**
     * @param reference  the schema's reference
     * @param schema     the schema the write goes into
     * @param searchPath the session's search path
     * @param key        the write's idempotency key
     * @param marker     the write's marker, whose producer and deadline the transaction keeps when it has none yet
     * @param write      the asynchronous write
     * @return the transaction holding the write, or the refusal of a write into another schema than its first
     */
    public Step hold(final String reference, final String schema, final SessionSearchPath searchPath,
            final Optional<String> key, final Optional<WriteModeMarker> marker, final HeldWrite write) {
        final Optional<WriteModeMarker.Producer> producer = marker.flatMap(WriteModeMarker::producer);
        final Optional<java.time.Duration> deadline = marker.flatMap(WriteModeMarker::deadline);
        if (this.held.isEmpty() && this.wroteDirectly) {
            return new Step(fail(), Optional.of(mixed(schema)));
        }
        if (this.held.isEmpty()) {
            return new Step(holding(new HeldWrites(reference, schema, searchPath, key, List.of(write), producer,
                    deadline)), Optional.empty());
        }
        if (this.wroteDirectly) {
            return new Step(fail(), Optional.of(mixed(schema)));
        }
        final HeldWrites writes = this.held.get();
        if (!writes.reference().equals(reference) || !writes.schema().equals(schema)) {
            return new Step(fail(), Optional.of(new Refusal(NOT_SUPPORTED, ErrorMessage.error("E-SGC-110")
                    .message("An asynchronous transaction writes into the schema {{first}} and now into {{this}}.",
                            writes.schema(), schema)
                    .mitigation("Write each schema's asynchronous writes in a transaction of its own.").toString())));
        }
        final List<HeldWrite> more = new ArrayList<>(writes.writes());
        more.add(write);
        return new Step(holding(new HeldWrites(reference, schema, writes.searchPath(),
                writes.idempotencyKey().or(() -> key), more, writes.producer().or(() -> producer),
                writes.deadline().or(() -> deadline))), Optional.empty());
    }

    /**
     * A write the transaction sends straight to its database: refused once the transaction holds writes for a
     * schema's transaction log, since the two cannot commit at once (ADR-154).
     *
     * @return the transaction that wrote directly, or the refusal of the write
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Step writesDirectly() {
        if (this.held.isPresent()) {
            return new Step(fail(), Optional.of(mixed(this.held.get().schema())));
        }
        return new Step(new ClientTransaction(this.sessionMode, this.localMode, this.localKey, this.chosen, this.held,
                this.failed, true), Optional.empty());
    }

    private static Refusal mixed(final String schema) {
        return new Refusal(NOT_SUPPORTED, ErrorMessage.error("E-SGC-174")
                .message("The transaction writes the schema {{schema}} through its transaction log and another schema "
                        + "directly, which cannot commit at once.", schema)
                .mitigation("Write the schema {{schema}} in a transaction of its own.", schema).toString());
    }

    /**
     * @return the refusal of a statement in a transaction the gateway failed, as PostgreSQL refuses it
     */
    public static Refusal ignoredUntilTheEnd() {
        return new Refusal(IN_FAILED_TRANSACTION, ErrorMessage.error("E-SGC-109")
                .message("The transaction failed: the gateway ignores its statements until it ends.")
                .mitigation("Roll the transaction back and send it again.").toString());
    }

    /**
     * @return the refusal of a savepoint in an asynchronous transaction, which the write log cannot roll back to
     */
    public static Refusal noSavepointsWhenAsynchronous() {
        return new Refusal(NOT_SUPPORTED, ErrorMessage.error("E-SGC-111")
                .message("An asynchronous transaction has no savepoints.")
                .mitigation("Write the transaction without savepoints, or synchronously.").toString());
    }

    private ClientTransaction holding(final HeldWrites writes) {
        return new ClientTransaction(this.sessionMode, this.localMode, this.localKey, this.chosen, Optional.of(writes),
                this.failed, this.wroteDirectly);
    }

    private static String name(final WriteMode mode) {
        return mode == WriteMode.ASYNCHRONOUS ? "asynchronous" : "synchronous";
    }
}
