package net.skycomposer.sgc.gateway.intake.internal.adapter.antlr;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;

class AntlrGatewayStatementParserTest {
    private final AntlrGatewayStatementParser parser = new AntlrGatewayStatementParser();

    @Test
    void recognizesTheStatementsOfALongRead() {
        assertThat(this.parser.parse("SELECT sgc.submit_query('SELECT 1', 'k-1')"))
                .contains(new GatewayStatement.SubmitQuery("SELECT 1", "k-1"));
        assertThat(this.parser.parse("SELECT * FROM sgc.query_status('q-1')"))
                .contains(new GatewayStatement.ShowQueryStatus("q-1"));
        assertThat(this.parser.parse("SELECT * FROM sgc.query_result('q-1')"))
                .contains(new GatewayStatement.FetchQueryResult("q-1", 0, java.util.OptionalLong.empty()));
        assertThat(this.parser.parse("SELECT * FROM sgc.query_result('q-1') LIMIT 10 OFFSET 20"))
                .contains(new GatewayStatement.FetchQueryResult("q-1", 20, java.util.OptionalLong.of(10)));
        assertThat(this.parser.parse("SELECT sgc.cancel_query('q-1')"))
                .contains(new GatewayStatement.CancelQuery("q-1"));
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void recognizesAWriteWithThePreviewMarkerAndKeepsTheWriteWithoutIt() {
        assertThat(this.parser.mayBeGatewayStatement("  /*sgc:  PREVIEW */ INSERT INTO bank.t VALUES (1)")).isTrue();
        assertThat(this.parser.parse("/* sgc: preview */\n INSERT INTO bank.t VALUES (now()) "))
                .contains(new GatewayStatement.Preview("INSERT INTO bank.t VALUES (now())"));
        assertThat(this.parser.parse("/* sgc: async */ INSERT INTO bank.t VALUES (1)")).isEmpty();
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void recognizesARemovedDeclarationWithItsDatabaseAndReference() {
        assertThat(this.parser.parse("create gateway schema Accounts using PostgreSQL at \"rewind-bank\";"))
                .contains(new GatewayStatement.Removed("CREATE GATEWAY SCHEMA"));
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void recognizesARemovedDeclarationOfAQuotedName() {
        assertThat(this.parser.parse("CREATE GATEWAY SCHEMA \"Odd \"\"Name\"\"\""))
                .contains(new GatewayStatement.Removed("CREATE GATEWAY SCHEMA"));
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void recognizesARemovedEndAndParsesTheListAfterComments() {
        assertThat(this.parser.parse("-- end it\nDROP GATEWAY SCHEMA accounts"))
                .contains(new GatewayStatement.Removed("DROP GATEWAY SCHEMA"));
        assertThat(this.parser.parse("/* list */ SHOW  GATEWAY\n SCHEMAS"))
                .contains(new GatewayStatement.ListDeclarations());
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void recognizesAnExclusiveDeclarationWithItsDatabasesAndOptionAndItsEnd() {
        assertThat(this.parser.parse("create exclusive replicable virtual schema Bank using postgresql at "
                + "\"rewind-bank\", \"rewind-bank-copy\";"))
                .contains(new GatewayStatement.DeclareExclusive("bank", List.of("rewind-bank", "rewind-bank-copy"),
                        Optional.empty()));
        assertThat(this.parser.parse("CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA \"Odd \"\"Name\"\"\" USING POSTGRESQL "
                + "AT reference WITH TRANSACTION_LOG = 'ICEBERG'"))
                .contains(new GatewayStatement.DeclareExclusive("Odd \"Name\"", List.of("reference"),
                        Optional.of("WITH TRANSACTION_LOG = 'ICEBERG'")));
        assertThat(this.parser.parse("CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT r "
                + "BASED ON ICEBERG polaris.bank")).map(parsed -> ((GatewayStatement.DeclareExclusive) parsed).option())
                .contains(Optional.of("BASED ON ICEBERG polaris.bank"));
        assertThat(this.parser.parse("CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA virtual USING POSTGRESQL AT r "
                + "BASED ON POSTGRESQL SCHEMA old_bank")).map(parsed -> ((GatewayStatement.DeclareExclusive) parsed)
                        .option()).contains(Optional.of("BASED ON POSTGRESQL SCHEMA old_bank"));
        assertThat(this.parser.parse("drop exclusive replicable virtual schema bank"))
                .contains(new GatewayStatement.EndExclusive("bank"));
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void recognizesTheOutcomeOfAKeyWithAQuoteAndItsWait() {
        assertThat(this.parser.parse("show gateway outcome 'pay-''4751'''"))
                .contains(new GatewayStatement.ShowOutcome("pay-'4751'", java.util.Optional.empty()));
        assertThat(this.parser.parse("SHOW GATEWAY OUTCOME 'pay-4758' WAIT '1 s';"))
                .contains(new GatewayStatement.ShowOutcome("pay-4758", java.util.Optional.of("1 s")));
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void recognizesTheRetryOfADeadLetter() {
        assertThat(this.parser.mayBeGatewayStatement("retry gateway dead letter 'tx-1'")).isTrue();
        assertThat(this.parser.parse("retry gateway dead letter 'tx-''1''';"))
                .contains(new GatewayStatement.RetryDeadLetter("tx-'1'"));
        assertThat(this.parser.parse("RETRY GATEWAY DEAD LETTER")).isEmpty();
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "CREATE SCHEMA accounts", "SHOW search_path", "CREATE GATEWAY SCHEMA",
            "CREATE GATEWAY SCHEMA a; SELECT 1", "DROP GATEWAY SCHEMA rewind-bank", "SHOW GATEWAY SCHEMA x",
            "CREATE GATEWAY SCHEMA \"\"", "SHOW GATEWAY OUTCOME pay", "SHOW GATEWAY OUTCOME 'pay' WAIT" })
    void leavesAnyOtherStatementToTheDatabase(final String statement) {
        assertThat(this.parser.parse(statement)).isEmpty();
    }

    @Test
    void looksAtTheFirstWordsOnlyBeforeItParses() {
        assertThat(this.parser.mayBeGatewayStatement("  show gateway whatever")).isTrue();
        assertThat(this.parser.mayBeGatewayStatement("SELECT 'CREATE GATEWAY SCHEMA x'")).isFalse();
        assertThat(this.parser.mayBeGatewayStatement("CREATE GATEWAYS")).isFalse();
    }

    @Test
    void leavesAnUnterminatedCommentAndALookalikeToTheDatabase() {
        assertThat(this.parser.mayBeGatewayStatement("/* CREATE GATEWAY SCHEMA accounts")).isFalse();
        assertThat(this.parser.mayBeGatewayStatement("-- CREATE GATEWAY SCHEMA accounts")).isFalse();
        assertThat(this.parser.mayBeGatewayStatement("CREATE GATEWAYS accounts")).isFalse();
        assertThat(this.parser.mayBeGatewayStatement("SELECT 1")).isFalse();
    }
}
