package net.skycomposer.sgc.gateway.intake.internal.adapter.antlr;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.internal.adapter.antlr.grammar.GatewayStatementsLexer;
import net.skycomposer.sgc.gateway.intake.internal.adapter.antlr.grammar.GatewayStatementsParser;

/**
 * The gateway's own grammar, {@code GatewayStatements.g4}, outside any database plugin (ADR-66): a statement that does
 * not start with {@code CREATE}, {@code DROP}, {@code SHOW}, or {@code RETRY} followed by {@code GATEWAY}, or with a
 * {@code SELECT} of a function of the schema {@code sgc}, is not parsed at all, so the client's own SQL costs one pattern match.
 */
@SecondaryAdapter
@Component
class AntlrGatewayStatementParser implements GatewayStatementParser {
    private static final Pattern GATEWAY_STATEMENT = Pattern.compile(
            "(?:CREATE|DROP|SHOW|RETRY)\\s++GATEWAY\\b|SELECT\\s++(?:\\*\\s*+FROM\\s++)?SGC\\s*+\\.",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PREVIEW = Pattern.compile("\\s*+/\\*\\s*+sgc:\\s*+preview\\s*+\\*/",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCLUSIVE_STATEMENT = Pattern.compile(
            "(?:CREATE|DROP)\\s++EXCLUSIVE\\s++REPLICABLE\\b", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean mayBeGatewayStatement(final String statement) {
        if (PREVIEW.matcher(statement).lookingAt()) {
            return true;
        }
        final int start = start(statement);
        return GATEWAY_STATEMENT.matcher(statement).region(start, statement.length()).lookingAt()
                || EXCLUSIVE_STATEMENT.matcher(statement).region(start, statement.length()).lookingAt();
    }

    /** @return the position of the statement's first word, after its leading spaces and comments */
    private static int start(final String statement) {
        int position = 0;
        while (position < statement.length()) {
            final int next;
            if (Character.isWhitespace(statement.charAt(position))) {
                next = position + 1;
            } else if (statement.startsWith("--", position)) {
                next = after(statement, "\n", position + 2);
            } else if (statement.startsWith("/*", position)) {
                next = after(statement, "*/", position + 2);
            } else {
                return position;
            }
            position = next;
        }
        return position;
    }

    private static int after(final String statement, final String end, final int from) {
        final int found = statement.indexOf(end, from);
        return found < 0 ? statement.length() : found + end.length();
    }

    // [impl -> dsn~antlr-grammar-for-extension-statements~1]
    @Override
    public Optional<GatewayStatement> parse(final String statement) {
        if (!mayBeGatewayStatement(statement)) {
            return Optional.empty();
        }
        final java.util.regex.Matcher preview = PREVIEW.matcher(statement);
        if (preview.lookingAt()) {
            return Optional.of(new GatewayStatement.Preview(statement.substring(preview.end()).strip()));
        }
        final GatewayStatementsLexer lexer = new GatewayStatementsLexer(CharStreams.fromString(statement));
        final GatewayStatementsParser parser = new GatewayStatementsParser(new CommonTokenStream(lexer));
        final GatewayStatementsParser.StatementContext parsed;
        lexer.removeErrorListeners();
        lexer.addErrorListener(Failing.INSTANCE);
        parser.removeErrorListeners();
        parser.addErrorListener(Failing.INSTANCE);
        try {
            parsed = parser.statement();
        } catch (final ParseCancellationException _) {
            return Optional.empty();
        }
        if (parsed.createSchema() != null) {
            return Optional.of(new GatewayStatement.Removed("CREATE GATEWAY SCHEMA"));
        }
        if (parsed.dropSchema() != null) {
            return Optional.of(new GatewayStatement.Removed("DROP GATEWAY SCHEMA"));
        }
        if (parsed.createExclusive() != null) {
            final GatewayStatementsParser.CreateExclusiveContext declared = parsed.createExclusive();
            return Optional.of(new GatewayStatement.DeclareExclusive(name(declared.schema),
                    declared.databases.stream().map(AntlrGatewayStatementParser::name).toList(),
                    Optional.ofNullable(declared.exclusiveOption()).map(option -> statement.substring(
                            option.start.getStartIndex(), option.stop.getStopIndex() + 1))));
        }
        if (parsed.dropExclusive() != null) {
            return Optional.of(new GatewayStatement.EndExclusive(name(parsed.dropExclusive().schema)));
        }
        if (parsed.retryDeadLetter() != null) {
            return Optional.of(new GatewayStatement.RetryDeadLetter(
                    text(parsed.retryDeadLetter().transactionId.getText())));
        }
        if (parsed.showOutcome() != null) {
            return Optional.of(new GatewayStatement.ShowOutcome(text(parsed.showOutcome().asked.getText()),
                    Optional.ofNullable(parsed.showOutcome().duration).map(duration -> text(duration.getText()))));
        }
        return Optional.of(longRead(parsed).orElseGet(GatewayStatement.ListDeclarations::new));
    }

    private static Optional<GatewayStatement> longRead(final GatewayStatementsParser.StatementContext parsed) {
        if (parsed.submitQuery() != null) {
            return Optional.of(new GatewayStatement.SubmitQuery(text(parsed.submitQuery().read.getText()),
                    text(parsed.submitQuery().key.getText())));
        }
        if (parsed.queryStatus() != null) {
            return Optional.of(new GatewayStatement.ShowQueryStatus(text(parsed.queryStatus().queryId.getText())));
        }
        if (parsed.queryResult() != null) {
            final GatewayStatementsParser.QueryResultContext result = parsed.queryResult();
            return Optional.of(new GatewayStatement.FetchQueryResult(text(result.queryId.getText()),
                    result.offset == null ? 0 : Long.parseLong(result.offset.getText()),
                    result.limit == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(result.limit.getText()))));
        }
        if (parsed.cancelQuery() != null) {
            return Optional.of(new GatewayStatement.CancelQuery(text(parsed.cancelQuery().queryId.getText())));
        }
        return Optional.empty();
    }

    /** @return a name as the database reads it: a quoted name without its quotes, any other in lower case */
    private static String name(final GatewayStatementsParser.NameContext name) {
        final String written = name.getText();
        return written.startsWith("\"") ? written.substring(1, written.length() - 1).replace("\"\"", "\"")
                : written.toLowerCase(java.util.Locale.ROOT);
    }

    /** @return a string literal's text, without its quotes, with each doubled quote single */
    private static String text(final String literal) {
        return literal.substring(1, literal.length() - 1).replace("''", "'");
    }

    /** Stops at the first syntax error: such a statement is not the gateway's, and the database answers it. */
    private static final class Failing extends BaseErrorListener {
        static final Failing INSTANCE = new Failing();

        @Override
        public void syntaxError(final Recognizer<?, ?> recognizer, final Object offendingSymbol, final int line,
                final int position, final String message, final RecognitionException cause) {
            throw new ParseCancellationException(message, cause);
        }
    }
}
