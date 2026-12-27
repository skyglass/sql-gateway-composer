package net.skycomposer.sgc.jdbc;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.OptionalLong;
import java.util.Map;
import java.util.UUID;

import net.skycomposer.sgc.errors.ErrorMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A forward-only result of the gateway's protocol: the rows of its first answer, then each further chunk fetched when
 * the cursor reaches it. Not thread-safe, as JDBC result sets are not.
 */
final class SgcResultSet implements UnsupportedResultSetMethods, RoutedResult {
    private static final String RESULT_SET_HANDLE = "resultSetHandle";
    private static final String HAS_MORE = "hasMore";
    private static final String READ_BOUNDARY = "readBoundary";
    private final OptionalLong boundary;
    private final Statement statement;
    private final GatewaySession session;
    private final int generation;
    private final List<Column> columns = new ArrayList<>();
    private final long maxRows;
    private long handle;
    private boolean more;
    private List<List<Object>> rows;
    private int index = -1;
    private long position;
    private int fetchSize;
    private boolean closed;
    private boolean lastNull;
    private boolean ended;
    private long received;
    private final java.util.ArrayDeque<GatewaySession.Pending> ahead = new java.util.ArrayDeque<>();

    /**
     * @param statement the statement that produced the result, or {@code null} for a result of the metadata
     * @param session   the session that fetches further chunks, or {@code null} for a result held whole
     * @param resultSet the protocol's {@code resultSet}
     * @param fetchSize how many rows a fetch reads
     * @param maxRows   the most rows the result returns, 0 for all
     */
    SgcResultSet(final Statement statement, final GatewaySession session, final JsonNode resultSet,
            final int fetchSize, final long maxRows) {
        this.statement = statement;
        this.session = session;
        this.generation = session == null ? GatewaySession.ANY_GENERATION : session.generation();
        resultSet.path("columns").forEach(column -> this.columns.add(Column.of(column)));
        this.handle = resultSet.path(RESULT_SET_HANDLE).asLong(0);
        this.boundary = resultSet.path(READ_BOUNDARY).isIntegralNumber()
                ? OptionalLong.of(resultSet.path(READ_BOUNDARY).asLong()) : OptionalLong.empty();
        this.more = resultSet.path(HAS_MORE).asBoolean(false) && this.handle != 0;
        this.rows = Values.rows(resultSet.path("rows"));
        this.received = this.rows.size();
        this.fetchSize = fetchSize;
        this.maxRows = maxRows;
    }

    /**
     * @param columns the columns, each {@code {"name":..,"type":..,"typeName":..}}
     * @param rows    the rows, each a list of values in column order
     * @return a result held whole, as the metadata returns some of its answers
     */
    static SgcResultSet held(final ArrayNode columns, final List<List<Object>> rows) {
        final ObjectNode resultSet = Json.MAPPER.createObjectNode().put(RESULT_SET_HANDLE, 0).put(HAS_MORE, false);
        resultSet.set("columns", columns);
        final ArrayNode data = resultSet.putArray("rows");
        for (final List<Object> row : rows) {
            final ArrayNode values = data.addArray();
            row.forEach(value -> values.add(Json.MAPPER.valueToTree(value)));
        }
        return new SgcResultSet(null, null, resultSet, 1, 0);
    }

    @Override
    public boolean next() throws SQLException {
        open();
        if (this.ended) {
            return false;
        }
        if (this.maxRows > 0 && this.position >= this.maxRows) {
            return end();
        }
        if (this.position == 0 && this.more) {
            readAhead();
        }
        this.index++;
        if (this.index >= this.rows.size()) {
            if (!this.more) {
                return end();
            }
            fetch();
            if (this.rows.isEmpty()) {
                return end();
            }
        }
        this.position++;
        return true;
    }

    private boolean end() throws SQLException {
        this.ended = true;
        this.index = this.rows.size();
        release();
        return false;
    }

    /**
     * Takes the oldest fetch on its way, or fetches now, and sends the next ones, so that the gateway's answers travel
     * while the application reads; the answers to fetches sent past the result's end are not read.
     */
    // [impl -> dsn~result-chunks-travel-ahead-of-fetches~1]
    private void fetch() throws SQLException {
        if (this.ahead.isEmpty()) {
            askForTheNextChunk();
        }
        final JsonNode chunk = this.session.answer(this.ahead.poll()).path("resultSet");
        this.rows = Values.rows(chunk.path("rows"));
        this.received += this.rows.size();
        this.index = 0;
        took(chunk);
        if (this.more) {
            readAhead();
        }
    }

    private void took(final JsonNode chunk) {
        this.more = chunk.path(HAS_MORE).asBoolean(false);
        this.handle = this.more ? chunk.path(RESULT_SET_HANDLE).asLong(this.handle) : 0;
        if (!this.more) {
            this.ahead.clear();
        }
    }

    private void readAhead() throws SQLException {
        final int fetchesAhead = this.session.fetchesAhead();
        final long rowsPerFetch = Math.max(1, this.fetchSize);
        while (this.ahead.size() < fetchesAhead
                && (this.maxRows == 0 || this.received + this.ahead.size() * rowsPerFetch < this.maxRows)) {
            askForTheNextChunk();
        }
    }

    private void askForTheNextChunk() throws SQLException {
        this.ahead.add(this.session.ask(Json.command("fetch").put(RESULT_SET_HANDLE, this.handle)
                .put("numRows", Math.max(1, this.fetchSize)), this.generation));
    }

    /** Waits for the fetches on their way, whose last one may have ended the result, before the result is closed. */
    private void settleTheFetchesAhead() {
        try {
            while (this.more && !this.ahead.isEmpty()) {
                took(this.session.answer(this.ahead.poll()).path("resultSet"));
            }
        } catch (final SQLException refused) {
            this.more = false;
        }
        this.ahead.clear();
    }

    private void release() throws SQLException {
        settleTheFetchesAhead();
        if (this.more && this.handle != 0 && this.session != null && this.session.isOpen()
                && this.session.generation() == this.generation) {
            this.session.answer(Json.command("closeResultSet").put(RESULT_SET_HANDLE, this.handle));
        }
        this.more = false;
        this.handle = 0;
    }

    @Override
    public void close() throws SQLException {
        if (!this.closed) {
            this.closed = true;
            release();
        }
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    private void open() throws SQLException {
        if (this.closed) {
            throw new SQLException(ErrorMessage.error("E-JDBC-12").message("The result set is closed.")
                    .mitigation("Read the result before closing it or its statement.").toString(), "55000");
        }
    }

    private Column column(final int column) throws SQLException {
        if (column < 1 || column > this.columns.size()) {
            throw new SQLException(ErrorMessage.error("E-JDBC-13")
                    .message("The column index {{index}} is out of range; the result has {{count}} columns.", column,
                            this.columns.size())
                    .mitigation("Pass an index from 1 to {{count}}.", this.columns.size()).toString(), "22023");
        }
        return this.columns.get(column - 1);
    }

    private Object value(final int column) throws SQLException {
        open();
        column(column);
        if (this.index < 0 || this.ended || this.index >= this.rows.size()) {
            throw new SQLException(ErrorMessage.error("E-JDBC-14").message("The cursor is not on a row.")
                    .mitigation("Call next() and read the row while it returns true.").toString(), "24000");
        }
        final List<Object> row = this.rows.get(this.index);
        final Object value = column - 1 < row.size() ? row.get(column - 1) : null;
        this.lastNull = Column.absent(value);
        return value;
    }

    @Override
    public boolean wasNull() {
        return this.lastNull;
    }

    @Override
    public int findColumn(final String label) throws SQLException {
        for (int column = 0; column < this.columns.size(); column++) {
            if (this.columns.get(column).name().equalsIgnoreCase(label)) {
                return column + 1;
            }
        }
        throw new SQLException(ErrorMessage.error("E-JDBC-15")
                .message("The result has no column named {{label}}.", label)
                .mitigation("Use a label from the result's metadata.").toString(), "42703");
    }

    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        open();
        return new SgcResultSetMetaData(this.columns);
    }

    @Override
    public String getString(final int column) throws SQLException {
        return column(column).string(value(column));
    }

    @Override
    public Object getObject(final int column) throws SQLException {
        return column(column).object(value(column));
    }

    @Override
    public java.sql.Array getArray(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).array(value, column(column).string(value));
    }

    @Override
    public java.sql.Array getArray(final String label) throws SQLException {
        return getArray(findColumn(label));
    }

    @Override
    public Object getObject(final int column, final Map<String, Class<?>> map) throws SQLException {
        return getObject(column);
    }

    @Override
    public BigDecimal getBigDecimal(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).decimal(value, "BigDecimal");
    }

    /** @deprecated since JDBC 2.0, as in {@code java.sql.ResultSet} */
    @Deprecated(since = "1.2")
    @Override
    public BigDecimal getBigDecimal(final int column, final int scale) throws SQLException {
        final BigDecimal value = getBigDecimal(column);
        return value == null ? null : value.setScale(scale, RoundingMode.HALF_UP);
    }

    private BigDecimal whole(final int column, final String target, final long minimum, final long maximum)
            throws SQLException {
        final Object value = value(column);
        if (this.lastNull) {
            return BigDecimal.ZERO;
        }
        final Column described = column(column);
        final BigDecimal number = described.decimal(value, target).setScale(0, RoundingMode.DOWN);
        if (number.compareTo(BigDecimal.valueOf(minimum)) < 0 || number.compareTo(BigDecimal.valueOf(maximum)) > 0) {
            throw described.conversion(value, target);
        }
        return number;
    }

    @Override
    public long getLong(final int column) throws SQLException {
        return wholeNumber(column, "long", Long.MIN_VALUE, Long.MAX_VALUE);
    }

    @Override
    public int getInt(final int column) throws SQLException {
        return (int) wholeNumber(column, "int", Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    @Override
    public short getShort(final int column) throws SQLException {
        return (short) wholeNumber(column, "short", Short.MIN_VALUE, Short.MAX_VALUE);
    }

    @Override
    public byte getByte(final int column) throws SQLException {
        return (byte) wholeNumber(column, "byte", Byte.MIN_VALUE, Byte.MAX_VALUE);
    }

    /** A whole number as {@link #whole} reads it, without a decimal when the value is one already. */
    private long wholeNumber(final int column, final String target, final long minimum, final long maximum)
            throws SQLException {
        if (value(column) instanceof Long number && number >= minimum && number <= maximum) {
            return number;
        }
        return whole(column, target, minimum, maximum).longValue();
    }

    @Override
    public double getDouble(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? 0 : column(column).decimal(value, "double").doubleValue();
    }

    @Override
    public float getFloat(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? 0 : column(column).decimal(value, "float").floatValue();
    }

    @Override
    public boolean getBoolean(final int column) throws SQLException {
        final Object value = value(column);
        if (this.lastNull) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        final String text = (value instanceof String string ? string : "").trim().toLowerCase(java.util.Locale.ROOT);
        return switch (text) {
        case "t", "true", "y", "yes", "on", "1" -> true;
        case "f", "false", "n", "no", "off", "0" -> false;
        default -> throw column(column).conversion(value, "boolean");
        };
    }

    @Override
    public Date getDate(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).date(value);
    }

    @Override
    public Date getDate(final int column, final Calendar calendar) throws SQLException {
        return getDate(column);
    }

    @Override
    public Timestamp getTimestamp(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).timestamp(value);
    }

    @Override
    public Timestamp getTimestamp(final int column, final Calendar calendar) throws SQLException {
        return getTimestamp(column);
    }

    @Override
    public Time getTime(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).time(value);
    }

    @Override
    public Time getTime(final int column, final Calendar calendar) throws SQLException {
        return getTime(column);
    }

    // As the database's own driver: null for a null value.
    @SuppressWarnings("java:S1168")
    @Override
    public byte[] getBytes(final int column) throws SQLException {
        final Object value = value(column);
        return this.lastNull ? null : column(column).bytes(value);
    }

    @Override
    public InputStream getBinaryStream(final int column) throws SQLException {
        final byte[] bytes = getBytes(column);
        return bytes == null ? null : new ByteArrayInputStream(bytes);
    }

    @Override
    public Reader getCharacterStream(final int column) throws SQLException {
        final String text = getString(column);
        return text == null ? null : new StringReader(text);
    }

    @Override
    public <T> T getObject(final int column, final Class<T> type) throws SQLException {
        final Object value = typed(column, type);
        return this.lastNull ? null : type.cast(value);
    }

    private Object typed(final int column, final Class<?> type) throws SQLException {
        if (type == String.class) {
            return getString(column);
        }
        if (type == Integer.class) {
            return getInt(column);
        }
        if (type == Long.class) {
            return getLong(column);
        }
        if (type == Short.class) {
            return getShort(column);
        }
        if (type == BigDecimal.class) {
            return getBigDecimal(column);
        }
        if (type == Double.class) {
            return getDouble(column);
        }
        if (type == Float.class) {
            return getFloat(column);
        }
        if (type == Boolean.class) {
            return getBoolean(column);
        }
        if (type == byte[].class) {
            return getBytes(column);
        }
        return timeOrOther(column, type);
    }

    private Object timeOrOther(final int column, final Class<?> type) throws SQLException {
        if (type == Date.class) {
            return getDate(column);
        }
        if (type == Time.class) {
            return getTime(column);
        }
        if (type == Timestamp.class) {
            return getTimestamp(column);
        }
        return javaTimeOrOther(column, type);
    }

    private Object javaTimeOrOther(final int column, final Class<?> type) throws SQLException {
        if (type == LocalDate.class) {
            final Date date = getDate(column);
            return date == null ? null : date.toLocalDate();
        }
        if (type == LocalTime.class) {
            final Time time = getTime(column);
            return time == null ? null : time.toLocalTime();
        }
        if (type == LocalDateTime.class) {
            final Timestamp timestamp = getTimestamp(column);
            return timestamp == null ? null : timestamp.toLocalDateTime();
        }
        if (type == OffsetDateTime.class) {
            final Timestamp timestamp = getTimestamp(column);
            return timestamp == null ? null : timestamp.toInstant().atOffset(ZoneOffset.UTC);
        }
        return keyOrOther(column, type);
    }

    private Object keyOrOther(final int column, final Class<?> type) throws SQLException {
        if (type == UUID.class) {
            final String text = getString(column);
            return text == null ? null : UUID.fromString(text);
        }
        if (type == Object.class) {
            return getObject(column);
        }
        throw Unsupported.feature("ResultSet.getObject(" + type.getName() + ")");
    }

    @Override
    public String getString(final String label) throws SQLException {
        return getString(findColumn(label));
    }

    @Override
    public Object getObject(final String label) throws SQLException {
        return getObject(findColumn(label));
    }

    @Override
    public Object getObject(final String label, final Map<String, Class<?>> map) throws SQLException {
        return getObject(findColumn(label));
    }

    @Override
    public BigDecimal getBigDecimal(final String label) throws SQLException {
        return getBigDecimal(findColumn(label));
    }

    /** @deprecated since JDBC 2.0, as in {@code java.sql.ResultSet} */
    @Deprecated(since = "1.2")
    @Override
    public BigDecimal getBigDecimal(final String label, final int scale) throws SQLException {
        return getBigDecimal(findColumn(label), scale);
    }

    @Override
    public long getLong(final String label) throws SQLException {
        return getLong(findColumn(label));
    }

    @Override
    public int getInt(final String label) throws SQLException {
        return getInt(findColumn(label));
    }

    @Override
    public short getShort(final String label) throws SQLException {
        return getShort(findColumn(label));
    }

    @Override
    public byte getByte(final String label) throws SQLException {
        return getByte(findColumn(label));
    }

    @Override
    public double getDouble(final String label) throws SQLException {
        return getDouble(findColumn(label));
    }

    @Override
    public float getFloat(final String label) throws SQLException {
        return getFloat(findColumn(label));
    }

    @Override
    public boolean getBoolean(final String label) throws SQLException {
        return getBoolean(findColumn(label));
    }

    @Override
    public Date getDate(final String label) throws SQLException {
        return getDate(findColumn(label));
    }

    @Override
    public Date getDate(final String label, final Calendar calendar) throws SQLException {
        return getDate(findColumn(label));
    }

    @Override
    public Timestamp getTimestamp(final String label) throws SQLException {
        return getTimestamp(findColumn(label));
    }

    @Override
    public Timestamp getTimestamp(final String label, final Calendar calendar) throws SQLException {
        return getTimestamp(findColumn(label));
    }

    @Override
    public Time getTime(final String label) throws SQLException {
        return getTime(findColumn(label));
    }

    @Override
    public Time getTime(final String label, final Calendar calendar) throws SQLException {
        return getTime(findColumn(label));
    }

    @Override
    public byte[] getBytes(final String label) throws SQLException {
        return getBytes(findColumn(label));
    }

    @Override
    public InputStream getBinaryStream(final String label) throws SQLException {
        return getBinaryStream(findColumn(label));
    }

    @Override
    public Reader getCharacterStream(final String label) throws SQLException {
        return getCharacterStream(findColumn(label));
    }

    @Override
    public <T> T getObject(final String label, final Class<T> type) throws SQLException {
        return getObject(findColumn(label), type);
    }

    @Override
    public int getRow() {
        return this.ended || this.position == 0 ? 0 : (int) this.position;
    }

    @Override
    public boolean isBeforeFirst() {
        return this.position == 0 && !this.ended && (!this.rows.isEmpty() || this.more);
    }

    @Override
    public boolean isAfterLast() {
        return this.ended && this.position > 0;
    }

    @Override
    public boolean isFirst() {
        return this.position == 1 && !this.ended;
    }

    @Override
    public int getType() {
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    @Override
    public int getConcurrency() {
        return ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public int getHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getFetchDirection() {
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public void setFetchDirection(final int direction) throws SQLException {
        if (direction != ResultSet.FETCH_FORWARD) {
            throw Unsupported.feature("ResultSet.setFetchDirection");
        }
    }

    @Override
    public int getFetchSize() {
        return this.fetchSize;
    }

    @Override
    public void setFetchSize(final int rows) {
        if (rows > 0) {
            this.fetchSize = rows;
        }
    }

    @Override
    public Statement getStatement() {
        return this.statement;
    }

    @Override
    public SQLWarning getWarnings() {
        return null;
    }

    @Override
    public void clearWarnings() {
        // The gateway's protocol carries no warnings of a result.
    }

    @Override
    public OptionalLong readBoundary() {
        return this.boundary;
    }

    @Override
    public <T> T unwrap(final Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw Unsupported.feature("ResultSet.unwrap(" + type.getName() + ")");
    }

    @Override
    public boolean isWrapperFor(final Class<?> type) {
        return type.isInstance(this);
    }
}
