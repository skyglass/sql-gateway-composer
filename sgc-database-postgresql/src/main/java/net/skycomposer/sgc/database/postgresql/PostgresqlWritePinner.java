package net.skycomposer.sgc.database.postgresql;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ParseTree;

import net.skycomposer.sgc.database.postgresql.grammar.PostgresqlStatementLexer;
import net.skycomposer.sgc.database.postgresql.grammar.PostgresqlStatementParser;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.database.spi.WritePinning;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Rewrites one PostgreSQL write through its token stream so that every database applies the same values (ADR-214):
 * every clock function of the write shares one slot of the transaction's acceptance time; {@code random()} and
 * {@code gen_random_uuid()} get a slot each, and {@code nextval()} is refused; {@code current_user},
 * {@code session_user}, and {@code current_schema} get a slot of the session's value. A drawn value in a set-based write, a clock read at each
 * call, and a function off the lists are refused, so the analysis stays conservative.
 */
final class PostgresqlWritePinner {
    private static final String NOT_SUPPORTED = "0A000";
    private static final String INSERT = "INSERT";
    private static final String UPDATE = "UPDATE";
    private static final String DELETE = "DELETE";
    private static final String PG_CATALOG = "pg_catalog";
    private static final Set<String> CLOCKS = Set.of("now", "current_timestamp", "transaction_timestamp",
            "statement_timestamp");
    private static final Set<String> PER_CALL_CLOCKS = Set.of("clock_timestamp", "timeofday");
    private static final Set<String> SESSION_LOGINS = Set.of("current_user", "session_user", "current_role");
    private static final String CURRENT_SCHEMA = "current_schema";
    /** Functions whose result depends only on their arguments and the session's settings that a pinned write keeps. */
    private static final Set<String> DETERMINISTIC = Set.of("abs", "array_agg", "avg", "bool_and", "bool_or", "btrim",
            "ceil", "ceiling", "char_length", "coalesce", "concat", "concat_ws", "count", "date_trunc", "floor",
            "format", "generate_series", "greatest", "jsonb_build_array", "jsonb_build_object", "json_build_array",
            "json_build_object", "least", "left", "length", "lower", "lpad", "ltrim", "max", "md5", "min", "mod",
            "nullif", "position", "power", "replace", "right", "round", "rpad", "rtrim", "split_part", "sqrt",
            "string_agg", "substr", "substring", "sum", "to_char", "to_jsonb", "to_number", "trim", "trunc", "upper");

    private PostgresqlWritePinner() {
    }

    /**
     * @param sql one write
     * @return its rewrite or its refusal; empty when it is no single write of the grammar
     */
    static Optional<WritePinning> pin(final String sql) {
        final CommonTokenStream tokens;
        final PostgresqlStatementParser.ScriptContext script;
        try {
            tokens = PostgresqlStatementAnalyzer.tokens(sql);
            script = PostgresqlStatementAnalyzer.parse(tokens);
        } catch (final ParseCancellationException _) {
            return Optional.empty();
        }
        final List<PostgresqlStatementParser.StatementContext> statements = script.statement();
        if (statements.size() != 1) {
            return Optional.empty();
        }
        return Write.of(statements.getFirst()).map(write -> new Rewrite(tokens, write.setBased()).pin(write));
    }

    /**
     * The one write of a statement.
     *
     * @param statement  the statement
     * @param relation   the table it writes
     * @param privileges the privileges it needs on the table
     * @param setBased   whether it writes rows it selects, rather than the rows of a {@code VALUES} list
     */
    private record Write(ParserRuleContext statement, PostgresqlStatementParser.RelationContext relation,
            Set<String> privileges, boolean setBased) {

        static Optional<Write> of(final PostgresqlStatementParser.StatementContext statement) {
            if (statement.insertStatement() != null) {
                final PostgresqlStatementParser.InsertStatementContext insert = statement.insertStatement();
                final Set<String> privileges = insert.onConflict() != null && insert.onConflict().UPDATE() != null
                        ? Set.of(INSERT, UPDATE) : Set.of(INSERT);
                return single(insert, insert.relation(), privileges, !valuesOnly(insert.insertSource()));
            }
            if (statement.updateStatement() != null) {
                return single(statement.updateStatement(), statement.updateStatement().relation(), Set.of(UPDATE),
                        true);
            }
            if (statement.deleteStatement() != null) {
                return single(statement.deleteStatement(), statement.deleteStatement().relation(), Set.of(DELETE),
                        true);
            }
            if (statement.mergeStatement() != null) {
                final Set<String> privileges = new LinkedHashSet<>();
                for (final PostgresqlStatementParser.MergeWhenContext when : statement.mergeStatement().mergeWhen()) {
                    final PostgresqlStatementParser.MergeActionContext action = when.mergeAction();
                    if (action.UPDATE() != null) {
                        privileges.add(UPDATE);
                    } else if (action.DELETE() != null) {
                        privileges.add(DELETE);
                    } else if (action.INSERT() != null) {
                        privileges.add(INSERT);
                    }
                }
                return single(statement.mergeStatement(), statement.mergeStatement().relation(), privileges, true);
            }
            return Optional.empty();
        }

        /** @return the write, unless it writes further tables in its common table expressions */
        private static Optional<Write> single(final ParserRuleContext statement,
                final PostgresqlStatementParser.RelationContext relation, final Set<String> privileges,
                final boolean setBased) {
            return writesElsewhere(statement, statement) ? Optional.empty()
                    : Optional.of(new Write(statement, relation, privileges, setBased));
        }

        private static boolean writesElsewhere(final ParseTree tree, final ParserRuleContext top) {
            if (tree != top && (tree instanceof PostgresqlStatementParser.InsertStatementContext
                    || tree instanceof PostgresqlStatementParser.UpdateStatementContext
                    || tree instanceof PostgresqlStatementParser.DeleteStatementContext
                    || tree instanceof PostgresqlStatementParser.MergeStatementContext)) {
                return true;
            }
            for (int child = 0; child < tree.getChildCount(); child++) {
                if (writesElsewhere(tree.getChild(child), top)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean valuesOnly(final PostgresqlStatementParser.InsertSourceContext source) {
            if (source.DEFAULT() != null) {
                return true;
            }
            final PostgresqlStatementParser.QueryStatementContext query = source.queryStatement();
            return query.withClause() == null && query.queryExpression().queryTerm().size() == 1
                    && query.queryExpression().queryTerm().getFirst().valuesClause() != null;
        }

        RelationName table() {
            final List<PostgresqlStatementParser.IdentifierContext> parts = this.relation.qualifiedName().identifier();
            final String name = PostgresqlStatementAnalyzer.fold(parts.getLast());
            return RelationName.of(parts.size() > 1 ? PostgresqlStatementAnalyzer.fold(parts.get(parts.size() - 2))
                    : null, name);
        }
    }

    /** The rewrite of one write, slot by slot, until the first value it cannot keep the same. */
    private static final class Rewrite {
        private final CommonTokenStream tokens;
        private final TokenStreamRewriter rewriter;
        private final boolean setBased;
        private final List<WritePinning.Slot> slots = new ArrayList<>();
        private int next;
        private int clockSlot = -1;
        private WritePinning.Refusal refusal;

        Rewrite(final CommonTokenStream tokens, final boolean setBased) {
            this.tokens = tokens;
            this.rewriter = new TokenStreamRewriter(tokens);
            this.setBased = setBased;
            this.next = highestParameter(tokens) + 1;
        }

        WritePinning pin(final Write write) {
            visit(write.statement());
            if (this.refusal != null) {
                return WritePinning.refused(this.refusal);
            }
            return WritePinning.pinned(this.rewriter.getText().strip(), this.slots, write.table(), write.privileges());
        }

        private void visit(final ParseTree tree) {
            if (this.refusal != null) {
                return;
            }
            if (tree instanceof final PostgresqlStatementParser.FunctionCallContext call) {
                function(call);
                return;
            }
            if (tree instanceof final PostgresqlStatementParser.PrimaryContext primary && primary.qualifiedName() != null
                    && primary.STRING() == null && primary.qualifiedName().identifier().size() == 1
                    && primary.qualifiedName().identifier().getFirst().QUOTED_IDENTIFIER() == null
                    && keyword(primary, primary.getText().toLowerCase(Locale.ROOT))) {
                return;
            }
            for (int child = 0; child < tree.getChildCount(); child++) {
                visit(tree.getChild(child));
            }
        }

        /** @return whether the name is a value PostgreSQL reads from the session or its clock, which it pinned */
        private boolean keyword(final ParserRuleContext primary, final String name) {
            if ("current_timestamp".equals(name)) {
                clock(primary);
                return true;
            }
            if (SESSION_LOGINS.contains(name)) {
                slot(primary, SlotKind.SESSION_LOGIN);
                return true;
            }
            if (CURRENT_SCHEMA.equals(name)) {
                slot(primary, SlotKind.SESSION_SCHEMA);
                return true;
            }
            if (Set.of("current_date", "current_time", "localtime", "localtimestamp").contains(name)) {
                this.refusal = offTheList(text(primary));
                return true;
            }
            return false;
        }

        private void function(final PostgresqlStatementParser.FunctionCallContext call) {
            final String name = name(call.functionName());
            final String written = text(call);
            if (name == null) {
                this.refusal = offTheList(written);
            } else if (CLOCKS.contains(name)) {
                clock(call);
            } else if (PER_CALL_CLOCKS.contains(name)) {
                this.refusal = refusal("E-PG-19", start -> start
                        .message("{{function}} reads the clock at each call, so each database would store another time.",
                                written)
                        .mitigation("Use now() or current_timestamp instead: the gateway pins them to the time it "
                                + "accepted the transaction.").toString());
            } else if ("nextval".equals(name)) {
                this.refusal = refusal("E-PG-21", start -> start
                        .message("{{function}} draws the next value of a sequence, which the gateway cannot keep the "
                                + "same on each database yet.", written)
                        .mitigation("Use gen_random_uuid() instead for a generated key, or send the value from the client.")
                        .toString());
            } else if (Set.of("random", "gen_random_uuid", "uuidv4").contains(name)) {
                drawn(call, name, written);
            } else if (CURRENT_SCHEMA.equals(name)) {
                slot(call, SlotKind.SESSION_SCHEMA);
            } else if (DETERMINISTIC.contains(name)) {
                for (int child = 0; child < call.getChildCount(); child++) {
                    visit(call.getChild(child));
                }
            } else {
                this.refusal = offTheList(written);
            }
        }

        private void drawn(final ParserRuleContext call, final String name, final String written) {
            if (this.setBased) {
                this.refusal = refusal("E-PG-18", start -> start
                        .message("{{function}} draws a value for each row of a set-based write, which would differ on "
                                + "each database.", written)
                        .mitigation("Draw the values in the client and send them instead, or write each row with "
                                + "INSERT ... VALUES, where the gateway pins the value.").toString());
                return;
            }
            slot(call, "random".equals(name) ? SlotKind.DRAWN_NUMBER : SlotKind.DRAWN_UUID);
        }

        private void clock(final ParserRuleContext context) {
            if (this.clockSlot < 0) {
                this.clockSlot = this.slots.size();
                slot(context, SlotKind.ACCEPTANCE_TIME);
                return;
            }
            final WritePinning.Slot shared = this.slots.get(this.clockSlot);
            this.slots.set(this.clockSlot, new WritePinning.Slot(shared.number(), shared.kind(),
                    shared.replaces() + ", " + text(context)));
            this.rewriter.replace(context.start, context.stop, "$" + shared.number());
        }

        private void slot(final ParserRuleContext context, final SlotKind kind) {
            final int number = this.next++;
            this.slots.add(new WritePinning.Slot(number, kind, text(context)));
            this.rewriter.replace(context.start, context.stop, "$" + number);
        }

        private String text(final ParserRuleContext context) {
            return this.tokens.getTokenSource().getInputStream()
                    .getText(Interval.of(context.start.getStartIndex(), context.stop.getStopIndex()));
        }

        private static WritePinning.Refusal offTheList(final String written) {
            return refusal("E-PG-20", start -> start
                    .message("The gateway cannot keep {{function}} the same on every database.", written)
                    .mitigation("Compute the value in the client and send it instead, or use a function the user "
                            + "guide lists as pinned.").toString());
        }

        /** @return the refusal by the rule of an error code, with its message and mitigation */
        private static WritePinning.Refusal refusal(final String code,
                final java.util.function.Function<ErrorMessage.Start, String> text) {
            return new WritePinning.Refusal(code, NOT_SUPPORTED, text.apply(ErrorMessage.error(code)));
        }

        /** @return the function's name, folded; {@code null} for a function of a schema other than pg_catalog */
        private static String name(final PostgresqlStatementParser.FunctionNameContext functionName) {
            if (functionName.qualifiedName() == null) {
                return functionName.getText().toLowerCase(Locale.ROOT);
            }
            final List<PostgresqlStatementParser.IdentifierContext> parts = functionName.qualifiedName().identifier();
            if (parts.size() > 2 || parts.size() == 2
                    && !PG_CATALOG.equals(PostgresqlStatementAnalyzer.fold(parts.getFirst()))) {
                return null;
            }
            return PostgresqlStatementAnalyzer.fold(parts.getLast());
        }

        private static int highestParameter(final CommonTokenStream tokens) {
            int highest = 0;
            for (final Token token : tokens.getTokens()) {
                if (token.getType() == PostgresqlStatementLexer.PARAM) {
                    highest = Math.max(highest, Integer.parseInt(token.getText().substring(1)));
                }
            }
            return highest;
        }
    }
}
