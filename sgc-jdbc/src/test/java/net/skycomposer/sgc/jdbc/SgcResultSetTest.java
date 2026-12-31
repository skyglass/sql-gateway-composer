package net.skycomposer.sgc.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class SgcResultSetTest {
    private static final String COLUMNS = "[{\"name\":\"id\",\"type\":\"INTEGER\",\"typeName\":\"int4\",\"precision\":10},"
            + "{\"name\":\"big\",\"type\":\"BIGINT\",\"typeName\":\"int8\",\"precision\":19},"
            + "{\"name\":\"amount\",\"type\":\"NUMERIC\",\"typeName\":\"numeric\",\"precision\":10,\"scale\":2},"
            + "{\"name\":\"rate\",\"type\":\"DOUBLE\",\"typeName\":\"float8\",\"precision\":17},"
            + "{\"name\":\"open\",\"type\":\"BIT\",\"typeName\":\"bool\",\"precision\":1},"
            + "{\"name\":\"owner\",\"type\":\"VARCHAR\",\"typeName\":\"text\",\"nullable\":false},"
            + "{\"name\":\"opened\",\"type\":\"DATE\",\"typeName\":\"date\"},"
            + "{\"name\":\"at\",\"type\":\"TIMESTAMP\",\"typeName\":\"timestamp\"},"
            + "{\"name\":\"atz\",\"type\":\"TIMESTAMP\",\"typeName\":\"timestamptz\"},"
            + "{\"name\":\"clock\",\"type\":\"TIME\",\"typeName\":\"time\"},"
            + "{\"name\":\"photo\",\"type\":\"BINARY\",\"typeName\":\"bytea\"},"
            + "{\"name\":\"key\",\"type\":\"OTHER\",\"typeName\":\"uuid\"},"
            + "{\"name\":\"tags\",\"type\":\"ARRAY\",\"typeName\":\"_text\"},"
            + "{\"name\":\"small\",\"type\":\"SMALLINT\",\"typeName\":\"int2\",\"precision\":5},"
            + "{\"name\":\"real\",\"type\":\"REAL\",\"typeName\":\"float4\",\"precision\":8},"
            + "{\"name\":\"odd\",\"type\":\"NO_SUCH_TYPE\",\"typeName\":\"money\"}]";
    private static final String ROW = "[42,9000000000,250.50,1.5,true,\"Anna\",\"2026-12-08\",\"2026-12-08T09:59:30.250\","
            + "\"2026-12-08T09:59:30+01:00\",\"09:59:30\",\"AQID\",\"6f1c2b0e-0000-4000-8000-000000000001\","
            + "[\"a\",\"b c\",null],7,2.5,\"$1.00\"]";
    private static final String NULLS = "[null,null,null,null,null,\"x\",null,null,null,null,null,null,null,null,null,"
            + "null]";

    private static ResultSet result(final String rows) {
        return new SgcResultSet(null, null, Json.MAPPER.readTree("{\"resultSetHandle\":0,\"hasMore\":false,"
                + "\"columns\":" + COLUMNS + ",\"rows\":" + rows + "}"), 10, 0);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void namesTheReadBoundaryOfARoutedReadAndNoneOfAnother() throws SQLException {
        final ResultSet routed = new SgcResultSet(null, null, Json.MAPPER.readTree("{\"resultSetHandle\":0,"
                + "\"hasMore\":false,\"readBoundary\":12,\"columns\":" + COLUMNS + ",\"rows\":[]}"), 10, 0);

        assertThat(routed.isWrapperFor(RoutedResult.class)).isTrue();
        assertThat(routed.unwrap(RoutedResult.class).readBoundary()).hasValue(12);
        assertThat(result("[]").unwrap(RoutedResult.class).readBoundary()).isEmpty();
    }

    @Test
    void readsEveryTypeAsPostgresqlsDriverDoes() throws SQLException, IOException {
        final ResultSet rows = result("[" + ROW + "]");
        assertThat(rows.isBeforeFirst()).isTrue();
        assertThat(rows.next()).isTrue();
        assertThat(rows.isFirst()).isTrue();
        assertThat(rows.getRow()).isEqualTo(1);
        assertThat(rows.getObject("id")).isEqualTo(42);
        assertThat(rows.getObject("big")).isEqualTo(9_000_000_000L);
        assertThat(rows.getObject("amount")).isEqualTo(new BigDecimal("250.50"));
        assertThat(rows.getString("amount")).isEqualTo("250.50");
        assertThat(rows.getObject("rate")).isEqualTo(1.5);
        assertThat(rows.getString("rate")).isEqualTo("1.5");
        assertThat(rows.getObject("open")).isEqualTo(true);
        assertThat(rows.getString("open")).isEqualTo("t");
        assertThat(rows.getBoolean("open")).isTrue();
        assertThat(rows.getObject("owner")).isEqualTo("Anna");
        assertThat(rows.getObject("small")).isEqualTo(7);
        assertThat(rows.getObject("real")).isEqualTo(2.5f);
        assertThat(rows.getObject("odd")).isEqualTo("$1.00");
        assertThat(rows.getCharacterStream("owner").read()).isEqualTo('A');
        assertThat(rows.next()).isFalse();
        assertThat(rows.isAfterLast()).isTrue();
        assertThat(rows.getRow()).isZero();
    }

    @Test
    void readsTimesBinariesAndKeysAsPostgresqlsDriverDoes() throws SQLException, IOException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThat(rows.getObject("opened")).isEqualTo(Date.valueOf("2026-12-08"));
        assertThat(rows.getObject("at")).isEqualTo(Timestamp.valueOf("2026-12-08 09:59:30.25"));
        assertThat(rows.getString("at")).isEqualTo("2026-12-08 09:59:30.25");
        assertThat(rows.getTimestamp("atz").toInstant()).isEqualTo(OffsetDateTime.parse("2026-12-08T09:59:30+01:00")
                .toInstant());
        assertThat(rows.getObject("clock")).isEqualTo(Time.valueOf("09:59:30"));
        assertThat(rows.getBytes("photo")).containsExactly(1, 2, 3);
        assertThat(rows.getString("photo")).isEqualTo("\\x010203");
        assertThat(rows.getBinaryStream("photo").readAllBytes()).containsExactly(1, 2, 3);
        assertThat(rows.getObject("key")).isEqualTo(UUID.fromString("6f1c2b0e-0000-4000-8000-000000000001"));
    }

    @Test
    void readsAnArrayAsPostgresqlsDriverDoes() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThat(rows.getString("tags")).isEqualTo("{a,\"b c\",NULL}");
        assertThat(rows.getObject("tags")).isInstanceOf(java.sql.Array.class).hasToString("{a,\"b c\",NULL}");
        final java.sql.Array tags = rows.getArray("tags");
        assertThat(tags.getBaseTypeName()).isEqualTo("text");
        assertThat(tags.getBaseType()).isEqualTo(Types.VARCHAR);
        assertThat((String[]) tags.getArray()).containsExactly("a", "b c", null);
        assertThat((String[]) tags.getArray(2, 1)).containsExactly("b c");
        assertThat((String[]) tags.getArray(Map.of())).hasSize(3);
        assertThat((String[]) tags.getArray(1, 2, Map.of())).containsExactly("a", "b c");
        assertThatThrownBy(() -> tags.getArray(3, 2)).isInstanceOf(SQLException.class)
                .hasMessageContaining("E-JDBC-28").extracting(failure -> ((SQLException) failure).getSQLState())
                .isEqualTo("2202E");
        assertThatThrownBy(tags::getResultSet).isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> tags.getResultSet(Map.of())).isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> tags.getResultSet(1, 1)).isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> tags.getResultSet(1, 1, Map.of()))
                .isInstanceOf(SQLFeatureNotSupportedException.class);
        tags.free();
    }

    @Test
    void convertsBetweenTypes() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThat(rows.getInt("amount")).isEqualTo(250);
        assertThat(rows.getLong("id")).isEqualTo(42L);
        assertThat(rows.getShort("id")).isEqualTo((short) 42);
        assertThat(rows.getByte("id")).isEqualTo((byte) 42);
        assertThat(rows.getDouble("amount")).isEqualTo(250.5);
        assertThat(rows.getFloat("rate")).isEqualTo(1.5f);
        assertThat(rows.getBigDecimal("id")).isEqualByComparingTo("42");
        assertThat(rows.getInt("open")).isEqualTo(1);
        assertThat(rows.getDate("at")).isEqualTo(new Date(Timestamp.valueOf("2026-12-08 09:59:30.25").getTime()));
        assertThat(rows.getTimestamp("opened")).isEqualTo(Timestamp.valueOf("2026-12-08 00:00:00"));
        assertThat(rows.getTime("at")).isEqualTo(new Time(Timestamp.valueOf("2026-12-08 09:59:30.25").getTime()));
    }

    @Test
    void convertsToTheClassTheCallerAsksFor() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThat(rows.getObject("id", Long.class)).isEqualTo(42L);
        assertThat(rows.getObject("id", Integer.class)).isEqualTo(42);
        assertThat(rows.getObject("id", Short.class)).isEqualTo((short) 42);
        assertThat(rows.getObject("id", String.class)).isEqualTo("42");
        assertThat(rows.getObject("amount", BigDecimal.class)).isEqualByComparingTo("250.50");
        assertThat(rows.getObject("rate", Double.class)).isEqualTo(1.5);
        assertThat(rows.getObject("rate", Float.class)).isEqualTo(1.5f);
        assertThat(rows.getObject("open", Boolean.class)).isTrue();
        assertThat(rows.getObject("photo", byte[].class)).containsExactly(1, 2, 3);
        assertThat(rows.getObject("opened", Date.class)).isEqualTo(Date.valueOf("2026-12-08"));
        assertThat(rows.getObject("opened", LocalDate.class)).isEqualTo(LocalDate.of(2026, 12, 8));
        assertThat(rows.getObject("clock", Time.class)).isEqualTo(Time.valueOf("09:59:30"));
        assertThat(rows.getObject("clock", LocalTime.class)).isEqualTo(LocalTime.of(9, 59, 30));
        assertThat(rows.getObject("at", Timestamp.class)).isEqualTo(Timestamp.valueOf("2026-12-08 09:59:30.25"));
        assertThat(rows.getObject("at", LocalDateTime.class)).isEqualTo(LocalDateTime.of(2026, 12, 8, 9, 59, 30, 250_000_000));
        assertThat(rows.getObject("atz", OffsetDateTime.class).toInstant())
                .isEqualTo(OffsetDateTime.parse("2026-12-08T09:59:30+01:00").toInstant());
        assertThat(rows.getObject("key", UUID.class)).isNotNull();
        assertThat(rows.getObject("owner", Object.class)).isEqualTo("Anna");
        assertThat(rows.getObject(1, Map.of())).isEqualTo(42);
        assertThat(rows.getObject("id", Map.of())).isEqualTo(42);
        assertThatThrownBy(() -> rows.getObject("id", StringBuilder.class))
                .isInstanceOf(SQLFeatureNotSupportedException.class);
    }

    /** JDBC's deprecated getter with a scale still answers, as PostgreSQL's driver does. */
    @Deprecated
    @Test
    void readsADecimalWithAScaleThroughTheDeprecatedGetter() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThat(rows.getBigDecimal("amount", 1)).isEqualByComparingTo("250.5");
    }

    @Test
    void refusesAConversionThatDoesNotFit() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        rows.next();
        assertThatThrownBy(() -> rows.getInt("big")).isInstanceOf(SQLDataException.class)
                .hasMessageStartingWith("E-JDBC-11").extracting("SQLState").isEqualTo("22003");
        assertThatThrownBy(() -> rows.getInt("owner")).isInstanceOf(SQLDataException.class);
        assertThatThrownBy(() -> rows.getBoolean("owner")).isInstanceOf(SQLDataException.class);
        assertThatThrownBy(() -> rows.getDate("owner")).isInstanceOf(SQLDataException.class);
        assertThatThrownBy(() -> rows.getTime("owner")).isInstanceOf(SQLDataException.class);
        assertThatThrownBy(() -> rows.getTimestamp("owner")).isInstanceOf(SQLDataException.class);
        assertThat(rows.getBytes("owner")).isEqualTo("Anna".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void readsNullsAsPostgresqlsDriverDoes() throws SQLException {
        final ResultSet rows = result("[" + NULLS + "]");
        rows.next();
        assertThat(rows.getObject(1)).isNull();
        assertThat(rows.wasNull()).isTrue();
        assertThat(rows.getInt(1)).isZero();
        assertThat(rows.getLong(2)).isZero();
        assertThat(rows.getBigDecimal(3)).isNull();
        assertThat(rows.getDouble(4)).isZero();
        assertThat(rows.getFloat(15)).isZero();
        assertThat(rows.getBoolean(5)).isFalse();
        assertThat(rows.getString(5)).isNull();
        assertThat(rows.getDate(7)).isNull();
        assertThat(rows.getTimestamp(8)).isNull();
        assertThat(rows.getTime(10)).isNull();
        assertThat(rows.getBytes(11)).isNull();
        assertThat(rows.getBinaryStream(11)).isNull();
        assertThat(rows.getCharacterStream(13)).isNull();
        assertThat(rows.getObject(7, LocalDate.class)).isNull();
        assertThat(rows.getObject(10, LocalTime.class)).isNull();
        assertThat(rows.getObject(8, LocalDateTime.class)).isNull();
        assertThat(rows.getObject(9, OffsetDateTime.class)).isNull();
        assertThat(rows.getObject(12, UUID.class)).isNull();
        assertThat(rows.getObject(1, Integer.class)).isNull();
        assertThat(rows.getString(6)).isEqualTo("x");
        assertThat(rows.wasNull()).isFalse();
    }

    @Test
    void describesItsColumns() throws SQLException {
        final ResultSetMetaData columns = result("[]").getMetaData();
        assertThat(columns.getColumnCount()).isEqualTo(16);
        assertThat(columns.getColumnLabel(1)).isEqualTo("id");
        assertThat(columns.getColumnName(3)).isEqualTo("amount");
        assertThat(columns.getColumnType(3)).isEqualTo(Types.NUMERIC);
        assertThat(columns.getColumnType(16)).isEqualTo(Types.OTHER);
        assertThat(columns.getColumnTypeName(9)).isEqualTo("timestamptz");
        assertThat(columns.getColumnClassName(1)).isEqualTo(Integer.class.getName());
        assertThat(columns.getColumnClassName(2)).isEqualTo(Long.class.getName());
        assertThat(columns.getColumnClassName(3)).isEqualTo(BigDecimal.class.getName());
        assertThat(columns.getColumnClassName(4)).isEqualTo(Double.class.getName());
        assertThat(columns.getColumnClassName(5)).isEqualTo(Boolean.class.getName());
        assertThat(columns.getColumnClassName(7)).isEqualTo(Date.class.getName());
        assertThat(columns.getColumnClassName(8)).isEqualTo(Timestamp.class.getName());
        assertThat(columns.getColumnClassName(10)).isEqualTo(Time.class.getName());
        assertThat(columns.getColumnClassName(11)).isEqualTo(byte[].class.getName());
        assertThat(columns.getColumnClassName(12)).isEqualTo(UUID.class.getName());
        assertThat(columns.getColumnClassName(15)).isEqualTo(Float.class.getName());
        assertThat(columns.getColumnClassName(6)).isEqualTo(String.class.getName());
    }

    @Test
    void describesTheSizeAndRulesOfItsColumns() throws SQLException {
        final ResultSetMetaData columns = result("[]").getMetaData();
        assertThat(columns.getPrecision(3)).isEqualTo(10);
        assertThat(columns.getScale(3)).isEqualTo(2);
        assertThat(columns.getColumnDisplaySize(3)).isEqualTo(10);
        assertThat(columns.getColumnDisplaySize(6)).isEqualTo(Integer.MAX_VALUE);
        assertThat(columns.isNullable(6)).isEqualTo(ResultSetMetaData.columnNoNulls);
        assertThat(columns.isNullable(1)).isEqualTo(ResultSetMetaData.columnNullable);
        assertThat(columns.isSigned(3)).isTrue();
        assertThat(columns.isSigned(6)).isFalse();
        assertThat(columns.isCaseSensitive(6)).isTrue();
        assertThat(columns.isAutoIncrement(1)).isFalse();
        assertThat(columns.isSearchable(1)).isTrue();
        assertThat(columns.isCurrency(16)).isTrue();
        assertThat(columns.isReadOnly(1)).isFalse();
        assertThat(columns.isWritable(1)).isTrue();
        assertThat(columns.isDefinitelyWritable(1)).isFalse();
        assertThat(columns.getSchemaName(1)).isEmpty();
        assertThat(columns.getTableName(1)).isEmpty();
        assertThat(columns.getCatalogName(1)).isEmpty();
        assertThat(columns.unwrap(SgcResultSetMetaData.class)).isNotNull();
        assertThat(columns.isWrapperFor(ResultSetMetaData.class)).isTrue();
        assertThatThrownBy(() -> columns.unwrap(String.class)).isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> columns.getColumnName(17)).hasMessageStartingWith("E-JDBC-16");
    }

    @Test
    void refusesWhatAForwardOnlyResultCannotDo() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        assertThatThrownBy(() -> rows.getInt(1)).hasMessageStartingWith("E-JDBC-14").extracting("SQLState")
                .isEqualTo("24000");
        rows.next();
        assertThatThrownBy(() -> rows.getInt(0)).hasMessageStartingWith("E-JDBC-13");
        assertThatThrownBy(() -> rows.findColumn("none")).hasMessageStartingWith("E-JDBC-15").extracting("SQLState")
                .isEqualTo("42703");
        assertThatThrownBy(rows::previous).isInstanceOf(SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> rows.setFetchDirection(ResultSet.FETCH_REVERSE))
                .isInstanceOf(SQLFeatureNotSupportedException.class);
        rows.setFetchDirection(ResultSet.FETCH_FORWARD);
        rows.setFetchSize(5);
        rows.setFetchSize(0);
        assertThat(rows.getFetchSize()).isEqualTo(5);
        assertThat(rows.getFetchDirection()).isEqualTo(ResultSet.FETCH_FORWARD);
        assertThat(rows.getType()).isEqualTo(ResultSet.TYPE_FORWARD_ONLY);
        assertThat(rows.getConcurrency()).isEqualTo(ResultSet.CONCUR_READ_ONLY);
        assertThat(rows.getHoldability()).isEqualTo(ResultSet.HOLD_CURSORS_OVER_COMMIT);
        assertThat((Object) rows.getWarnings()).isNull();
        rows.clearWarnings();
        assertThat(rows.getStatement()).isNull();
        assertThat(rows.unwrap(SgcResultSet.class)).isNotNull();
        assertThat(rows.isWrapperFor(ResultSet.class)).isTrue();
        assertThatThrownBy(() -> rows.unwrap(String.class)).isInstanceOf(SQLFeatureNotSupportedException.class);
        rows.close();
        rows.close();
        assertThat(rows.isClosed()).isTrue();
        assertThatThrownBy(rows::next).hasMessageStartingWith("E-JDBC-12").extracting("SQLState").isEqualTo("55000");
        assertThatThrownBy(rows::getMetaData).hasMessageStartingWith("E-JDBC-12");
    }

    @Test
    void readsDatesAndTimesTheSameWithACalendar() throws SQLException {
        final ResultSet rows = result("[" + ROW + "]");
        assertThat(rows.next()).isTrue();
        final java.util.Calendar calendar = java.util.Calendar.getInstance();
        assertThat(rows.getDate(7, calendar)).isEqualTo(rows.getDate(7));
        assertThat(rows.getTimestamp(8, calendar)).isEqualTo(rows.getTimestamp(8));
        assertThat(rows.getTime(10, calendar)).isEqualTo(rows.getTime(10));
        assertThat(rows.getDate("opened", calendar)).isEqualTo(rows.getDate("opened"));
        assertThat(rows.getTimestamp("at", calendar)).isEqualTo(rows.getTimestamp("at"));
        assertThat(rows.getTime("clock", calendar)).isEqualTo(rows.getTime("clock"));
    }

    @Test
    void tellsWhereItStandsBeforeOnAndAfterItsRows() throws SQLException {
        final ResultSet empty = result("[]");
        assertThat(empty.isBeforeFirst()).isFalse();
        assertThat(empty.next()).isFalse();
        assertThat(empty.isAfterLast()).isFalse();
        assertThat(empty.getRow()).isZero();
        final ResultSet two = result("[" + ROW + "," + ROW + "]");
        assertThat(two.isFirst()).isFalse();
        assertThat(two.isAfterLast()).isFalse();
        assertThat(two.next()).isTrue();
        assertThat(two.isBeforeFirst()).isFalse();
        assertThat(two.next()).isTrue();
        assertThat(two.isFirst()).isFalse();
        assertThat(two.next()).isFalse();
        assertThat(two.isFirst()).isFalse();
        assertThat(two.isAfterLast()).isTrue();
        assertThat(two.isBeforeFirst()).isFalse();
    }
}
