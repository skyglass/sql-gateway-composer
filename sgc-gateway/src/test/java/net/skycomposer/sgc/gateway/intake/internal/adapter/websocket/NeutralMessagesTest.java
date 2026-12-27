package net.skycomposer.sgc.gateway.intake.internal.adapter.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.MetadataQuery;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralLogin;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralResult;

/** The JSON messages of the WebSocket protocol, and the protocol document that describes them. */
class NeutralMessagesTest {
    private static final Path DOCUMENT = Path.of("../doc/api/websocket-protocol-v1.md");

    @Test
    // [utest -> dsn~database-neutral-protocol-over-websocket~1]
    void theProtocolDocumentListsExactlyTheCommandsTheCodeAccepts() throws IOException {
        final Matcher headings = Pattern.compile("(?m)^### `(\\w+)`$").matcher(Files.readString(DOCUMENT));
        final List<String> documented = headings.results().map(heading -> heading.group(1)).toList();
        assertThat(documented).containsExactlyElementsOf(Arrays.stream(NeutralMessages.Command.values())
                .map(NeutralMessages.Command::messageName).toList());
    }

    @Test
    void readsEachKindOfLogin() throws Exception {
        assertThat(login("{\"command\":\"login\",\"protocolVersion\":1,\"user\":\"teller\",\"password\":\"p\"}")
                .credentials()).isInstanceOfSatisfying(NeutralLogin.DatabasePassword.class, password -> {
                    assertThat(password.role()).isEqualTo("teller");
                    assertThat(text(password.password())).isEqualTo("p");
                });
        assertThat(login("{\"command\":\"login\",\"protocolVersion\":1,\"user\":\"bank_app\",\"accessToken\":\"t\"}")
                .credentials()).isInstanceOfSatisfying(NeutralLogin.AccessToken.class, token -> {
                    assertThat(token.role()).isEqualTo("bank_app");
                    assertThat(text(token.token())).isEqualTo("t");
                });
        final NeutralLogin secret = login("{\"command\":\"login\",\"protocolVersion\":2,\"database\":\"rewind-bank\","
                + "\"clientId\":\"bank-app\",\"clientSecret\":\"s\",\"clientName\":\"bank\",\"driverName\":\"sgc-jdbc\"}");
        assertThat(secret.credentials()).isInstanceOfSatisfying(NeutralLogin.ClientSecret.class, client -> {
            assertThat(client.role()).isEqualTo("bank-app");
            assertThat(text(client.secret())).isEqualTo("s");
            assertThat(client.kind()).isEqualTo("client-secret");
        });
        assertThat(secret.protocolVersion()).isEqualTo(2);
        assertThat(secret.database()).isEqualTo("rewind-bank");
        assertThat(secret.client()).isEqualTo(new NeutralLogin.ClientDetails("bank", null, "sgc-jdbc"));
        assertThat(secret.client().version()).isEqualTo("unknown");
    }

    @Test
    void keepsSecretsOutOfTheLoginsText() {
        assertThat(new NeutralLogin.DatabasePassword("teller", Secret.of("hunter2")))
                .hasToString("DatabasePassword[role=teller]");
        assertThat(new NeutralLogin.AccessToken("bank_app", Secret.of("eyJ"))).hasToString("AccessToken[role=bank_app]");
        assertThat(new NeutralLogin.ClientSecret("bank-app", Secret.of("s3"))).hasToString("ClientSecret[role=bank-app]");
        assertThat(new NeutralLogin.DatabasePassword("teller", Secret.of("p")).kind()).isEqualTo("password");
        assertThat(new NeutralLogin.AccessToken("bank_app", Secret.of("t")).kind()).isEqualTo("token");
        assertThat(new NeutralLogin.ClientDetails(" ", null, "sgc-jdbc")).isEqualTo(new NeutralLogin.ClientDetails(
                "unknown", "unknown", "sgc-jdbc"));
    }

    @Test
    void refusesMessagesItCannotRead() {
        assertThatThrownBy(() -> NeutralMessages.request("not json")).isInstanceOf(
                NeutralMessages.MalformedMessage.class).hasMessageStartingWith("is no JSON");
        assertThatThrownBy(() -> NeutralMessages.request("[1]")).hasMessage("is no JSON object with a command");
        assertThatThrownBy(() -> NeutralMessages.command(NeutralMessages.request("{\"command\":\"drop\"}")))
                .hasMessage("names the unknown command drop");
        assertThatThrownBy(() -> login("{\"command\":\"login\",\"user\":\"teller\"}"))
                .hasMessage("carries no protocolVersion");
        assertThatThrownBy(() -> login("{\"command\":\"login\",\"protocolVersion\":1,\"user\":\"teller\"}"))
                .hasMessageStartingWith("carries no user with a password");
        assertThatThrownBy(() -> login("{\"command\":\"login\",\"protocolVersion\":1,\"user\":\"teller\","
                + "\"password\":\" \"}")).hasMessage("carries a blank password");
        assertThatThrownBy(() -> NeutralMessages.required(NeutralMessages.request("{\"command\":\"execute\"}"),
                "sqlText")).hasMessage("carries no text sqlText");
        assertThatThrownBy(() -> NeutralMessages.fetchSize(NeutralMessages.request(
                "{\"command\":\"execute\",\"fetchSize\":0}"))).hasMessage("carries a fetchSize below 1");
        assertThatThrownBy(() -> NeutralMessages.sqlTexts(NeutralMessages.request(
                "{\"command\":\"executeBatch\",\"sqlTexts\":[1]}"))).hasMessageContaining("is no text");
        assertThatThrownBy(() -> NeutralMessages.parameters(NeutralMessages.request(
                "{\"command\":\"executePreparedStatement\",\"parameters\":[1]}"))).hasMessageContaining("list of lists");
        assertThat(NeutralMessages.malformed(new NeutralMessages.MalformedMessage("carries no text sqlText")))
                .contains("\"sqlState\":\"08P01\"").contains("E-SGC-54: The message carries no text sqlText.");
    }

    @Test
    void readsParametersAttributesAndMetadataRequests() throws Exception {
        assertThat(NeutralMessages.parameters(NeutralMessages.request("{\"command\":\"x\",\"parameters\":"
                + "[[1, 2.5, \"a\", true, null, 99999999999999999999]]}"))).containsExactly(Arrays.asList(1L,
                        new BigDecimal("2.5"), "a", true, null, new java.math.BigInteger("99999999999999999999")));
        assertThat(NeutralMessages.parameters(NeutralMessages.request("{\"command\":\"x\"}"))).containsExactly(
                List.of());
        assertThat(NeutralMessages.fetchSize(NeutralMessages.request("{\"command\":\"x\"}"))).isEqualTo(1000);
        final var attributes = NeutralMessages.request(
                "{\"command\":\"setAttributes\",\"attributes\":{\"autocommit\":false,\"currentSchema\":\"accounts\"}}");
        assertThat(NeutralMessages.autocommit(attributes)).contains(false);
        assertThat(NeutralMessages.currentSchema(attributes)).contains("accounts");
        assertThat(NeutralMessages.autocommit(NeutralMessages.request("{\"command\":\"x\"}"))).isEmpty();
        assertThat(metadata("{\"metadataType\":\"schemas\",\"schemaPattern\":\"acc%\"}"))
                .isEqualTo(new MetadataQuery.Schemas(null, "acc%"));
        assertThat(metadata("{\"metadataType\":\"tables\",\"schemaPattern\":\"accounts\",\"types\":[\"TABLE\"]}"))
                .isEqualTo(new MetadataQuery.Tables(null, "accounts", null, List.of("TABLE")));
        assertThat(metadata("{\"metadataType\":\"columns\",\"tablePattern\":\"account\"}"))
                .isEqualTo(new MetadataQuery.Columns(null, null, "account", null));
        assertThat(metadata("{\"metadataType\":\"primaryKeys\",\"schema\":\"accounts\",\"table\":\"account\"}"))
                .isEqualTo(new MetadataQuery.PrimaryKeys(null, "accounts", "account"));
        assertThat(metadata("{\"metadataType\":\"types\"}")).isEqualTo(new MetadataQuery.Types());
        assertThatThrownBy(() -> metadata("{\"metadataType\":\"indexes\"}")).hasMessageContaining("indexes");
    }

    @Test
    void readsTypedParametersAsTheValuesTheDatabasesDriverBinds() throws Exception {
        final List<Object> values = NeutralMessages.parameters(NeutralMessages.request("{\"command\":\"x\","
                + "\"parameters\":[[{\"type\":\"DATE\",\"value\":\"2026-12-08\"},"
                + "{\"type\":\"TIME\",\"value\":\"09:59:30\"},"
                + "{\"type\":\"TIMESTAMP\",\"value\":\"2026-12-08T09:59:30\"},"
                + "{\"type\":\"TIMESTAMP_WITH_TIMEZONE\",\"value\":\"2026-12-08T09:59:30+01:00\"},"
                + "{\"type\":\"BINARY\",\"value\":\"AQID\"},"
                + "{\"type\":\"UUID\",\"value\":\"6f1c2b0e-0000-4000-8000-000000000001\"},"
                + "{\"type\":\"DOUBLE\",\"value\":\"NaN\"},{\"type\":\"REAL\",\"value\":\"Infinity\"},"
                + "{\"type\":\"DATE\",\"value\":\"not a date\"},{\"type\":\"MONEY\",\"value\":\"1.00\"},"
                + "{\"type\":\"UUID\",\"value\":\"no\"},{\"other\":1}]]}")).get(0);
        assertThat(values.subList(0, 4)).containsExactly(java.time.LocalDate.of(2026, 12, 8),
                java.time.LocalTime.of(9, 59, 30), java.time.LocalDateTime.of(2026, 12, 8, 9, 59, 30),
                java.time.OffsetDateTime.parse("2026-12-08T09:59:30+01:00"));
        assertThat((byte[]) values.get(4)).containsExactly(1, 2, 3);
        assertThat(values.subList(5, 11)).containsExactly(
                java.util.UUID.fromString("6f1c2b0e-0000-4000-8000-000000000001"), Double.NaN,
                Float.POSITIVE_INFINITY, "not a date", "1.00", "no");
        assertThat(values.get(11)).isEqualTo("{\"other\":1}");
        final var attributes = NeutralMessages.request("{\"command\":\"setAttributes\",\"attributes\":"
                + "{\"readOnly\":true}}");
        assertThat(NeutralMessages.readOnly(attributes)).contains(true);
        assertThat(NeutralMessages.readOnly(NeutralMessages.request("{\"command\":\"x\"}"))).isEmpty();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void namesTheReadBoundaryOfARoutedReadInBothEncodings() {
        final NeutralResult.ResultSet rows = new NeutralResult.ResultSet(0, List.of(new ResultColumn("count", "BIGINT",
                "int8", 19, 0, false)), List.of(List.of(3L)), false).bounded(7);

        assertThat(NeutralMessages.ok(NeutralMessages.result(rows))).contains("\"readBoundary\":7");
        assertThat(NeutralMessages.okResult(rows)).contains("\"readBoundary\":7");
        assertThat(NeutralMessages.okResult(new NeutralResult.ResultSet(0, List.of(), List.of(), false)))
                .doesNotContain("readBoundary");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsTheLagASessionAccepts() throws Exception {
        assertThat(NeutralMessages.maxReadLagTransactions(NeutralMessages.request(
                "{\"command\":\"setAttributes\",\"attributes\":{\"maxReadLagTransactions\":0}}")))
                .contains(java.util.OptionalLong.of(0));
        assertThat(NeutralMessages.maxReadLagTransactions(NeutralMessages.request(
                "{\"command\":\"setAttributes\",\"attributes\":{\"maxReadLagTransactions\":-1}}")))
                .contains(java.util.OptionalLong.empty());
        assertThat(NeutralMessages.maxReadLagTransactions(NeutralMessages.request(
                "{\"command\":\"setAttributes\",\"attributes\":{\"maxReadLagTransactions\":null}}")))
                .contains(java.util.OptionalLong.empty());
        assertThat(NeutralMessages.maxReadLagTransactions(NeutralMessages.request(
                "{\"command\":\"setAttributes\",\"attributes\":{\"autocommit\":true}}"))).isEmpty();
    }

    @Test
    void writesResultsAndValuesAsJson() {
        final NeutralResult.ResultSet rows = new NeutralResult.ResultSet(3, List.of(new ResultColumn("balance",
                "NUMERIC", "numeric", 10, 2, true)), List.of(Arrays.asList(new BigDecimal("250.00")),
                        Arrays.asList((Object) null)), true);
        assertThat(NeutralMessages.ok(NeutralMessages.result(rows))).isEqualTo("{\"status\":\"ok\",\"responseData\":"
                + "{\"resultType\":\"resultSet\",\"resultSet\":{\"resultSetHandle\":3,\"hasMore\":true,\"columns\":"
                + "[{\"name\":\"balance\",\"type\":\"NUMERIC\",\"typeName\":\"numeric\",\"precision\":10,\"scale\":2,"
                + "\"nullable\":true}],\"rows\":[[250.00],[null]]}}}");
        assertThat(NeutralMessages.ok(NeutralMessages.result(new NeutralResult.RowCount(2))))
                .contains("\"resultType\":\"rowCount\",\"rowCount\":2");
        assertThat(NeutralMessages.ok(NeutralMessages.result(new NeutralResult.RowCounts(List.of(1L, 0L)))))
                .contains("\"rowCounts\":[1,0]");
        assertThat(NeutralMessages.ok(null)).isEqualTo("{\"status\":\"ok\"}");
        assertThat(NeutralMessages.warned(NeutralMessages.ok(null), List.of())).isEqualTo("{\"status\":\"ok\"}");
        assertThat(NeutralMessages.warned(NeutralMessages.ok(null), List.of("W-SGC-96: taken")))
                .isEqualTo("{\"status\":\"ok\",\"warnings\":[\"W-SGC-96: taken\"]}");
        assertThat(NeutralMessages.ok(NeutralMessages.chunk(rows))).contains("\"resultSet\":{\"resultSetHandle\":3");
        assertThat(NeutralMessages.ok(NeutralMessages.prepared(4))).contains("\"statementHandle\":4");
        assertThat(NeutralMessages.ok(NeutralMessages.attributes(Map.of("autocommit", true))))
                .contains("\"attributes\":{\"autocommit\":true}");
        assertThat(NeutralMessages.ok(NeutralMessages.loggedIn(1, "postgresql", "s")))
                .contains("\"protocolVersion\":1,\"provider\":\"postgresql\",\"sessionId\":\"s\"");
        assertThat(NeutralMessages.sessionEnded("57P01", "E-SGC-42: drained")).contains("\"event\":\"sessionEnded\"")
                .contains("\"sqlState\":\"57P01\"");
        final UUID id = UUID.fromString("3f1c5e2a-0000-4000-8000-000000000001");
        assertThat(Arrays.stream(new Object[] { 1, 2L, (short) 3, 1.5d, 2.5f, "a", new byte[] { 1, 2 },
                java.time.LocalDate.of(2026, 12, 10), java.time.LocalTime.of(12, 0),
                LocalDateTime.of(2026, 12, 10, 12, 0), id, false })
                .map(value -> NeutralMessages.json(value).toString()).toList()).containsExactly("1", "2", "3", "1.5",
                        "2.5", "\"a\"", "\"AQI=\"", "\"2026-12-10\"", "\"12:00\"", "\"2026-12-10T12:00\"",
                        "\"" + id + "\"", "false");
    }

    @Test
    void writesAResultSetDirectlyExactlyAsItsTreeWouldBeWritten() throws Exception {
        final java.sql.Array numbers = org.mockito.Mockito.mock(java.sql.Array.class);
        org.mockito.Mockito.when(numbers.getArray()).thenReturn(new Object[] { 1, null, "x" });
        final java.sql.Array unreadable = org.mockito.Mockito.mock(java.sql.Array.class);
        org.mockito.Mockito.when(unreadable.getArray()).thenThrow(new java.sql.SQLException("gone"));
        org.mockito.Mockito.when(unreadable.toString()).thenReturn("{1,2}");
        final List<Object> values = Arrays.asList(null, true, 1, 2L, (short) 3, java.math.BigInteger.TEN,
                new BigDecimal("250.00"), 1.5d, 2.5f, "a \"quoted\" text", new byte[] { 1, 2 },
                java.time.OffsetDateTime.parse("2026-12-10T12:00:00.123456+01:00"), numbers, unreadable,
                UUID.fromString("3f1c5e2a-0000-4000-8000-000000000001"));
        final List<ResultColumn> columns = values.stream().map(value -> new ResultColumn("c", "OTHER", "t", 0, 0,
                true)).toList();
        final NeutralResult.ResultSet rows = new NeutralResult.ResultSet(7, columns, List.of(values, values), true);
        final NeutralResult.ResultSet last = new NeutralResult.ResultSet(0, columns, List.of(), false);

        assertThat(NeutralMessages.okChunk(rows)).isEqualTo(NeutralMessages.ok(NeutralMessages.chunk(rows)));
        assertThat(NeutralMessages.okChunk(last)).isEqualTo(NeutralMessages.ok(NeutralMessages.chunk(last)));
        assertThat(NeutralMessages.okResult(rows)).isEqualTo(NeutralMessages.ok(NeutralMessages.result(rows)));
        assertThat(NeutralMessages.okResult(new NeutralResult.RowCount(2)))
                .isEqualTo(NeutralMessages.ok(NeutralMessages.result(new NeutralResult.RowCount(2))));
    }

    @Test
    void keepsACloseReasonWithinItsLimitAndItsErrorCode() {
        assertThat(WebSocketSession.reason("E-SGC-53: short")).isEqualTo("E-SGC-53: short");
        assertThat(WebSocketSession.reason("E-SGC-53: " + "x".repeat(200))).isEqualTo("E-SGC-53");
    }

    private static String text(final Secret secret) {
        return secret.use(String::new);
    }

    private static NeutralLogin login(final String text) throws NeutralMessages.MalformedMessage {
        return NeutralMessages.login(NeutralMessages.request(text));
    }

    private static MetadataQuery metadata(final String fields) throws NeutralMessages.MalformedMessage {
        return NeutralMessages.metadata(NeutralMessages.request("{\"command\":\"getMetadata\","
                + fields.substring(1)));
    }
}
