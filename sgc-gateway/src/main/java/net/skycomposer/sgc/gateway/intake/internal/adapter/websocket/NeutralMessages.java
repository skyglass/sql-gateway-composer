package net.skycomposer.sgc.gateway.intake.internal.adapter.websocket;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Array;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import net.skycomposer.sgc.database.spi.MetadataQuery;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralLogin;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralResult;
import net.skycomposer.sgc.gateway.intake.application.service.NeutralSession;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The JSON messages of the gateway's WebSocket protocol, version 1 ({@code doc/api/websocket-protocol-v1.md},
 * ADR-152): each request names its {@code command}, and each answer has the {@code status} {@code ok} with its
 * {@code responseData}, or {@code error} with the {@code exception}'s SQLSTATE and text.
 */
final class NeutralMessages {
    /** How many rows a result's first chunk carries when the client does not say. */
    static final int DEFAULT_FETCH_SIZE = 1_000;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JSON.getNodeFactory();
    private static final String MALFORMED = "E-SGC-54";
    private static final String PROTOCOL_VERSION = "protocolVersion";
    private static final String ATTRIBUTES = "attributes";
    private static final String SCHEMA_PATTERN = "schemaPattern";
    private static final String STATUS = "status";
    private static final String RESULT_SET = "resultSet";
    private static final String RESULT_TYPE = "resultType";
    private static final String COLUMNS = "columns";
    /** The field of a routed read's answer that names its read boundary (ADR-84). */
    static final String READ_BOUNDARY = "readBoundary";

    /** The commands of the protocol, as the document lists them. */
    enum Command {
        LOGIN("login"),
        EXECUTE("execute"),
        EXECUTE_BATCH("executeBatch"),
        CREATE_PREPARED_STATEMENT("createPreparedStatement"),
        EXECUTE_PREPARED_STATEMENT("executePreparedStatement"),
        CLOSE_PREPARED_STATEMENT("closePreparedStatement"),
        FETCH("fetch"),
        CLOSE_RESULT_SET("closeResultSet"),
        CANCEL("cancel"),
        GET_ATTRIBUTES("getAttributes"),
        SET_ATTRIBUTES("setAttributes"),
        COMMIT("commit"),
        ROLLBACK("rollback"),
        GET_METADATA("getMetadata"),
        DISCONNECT("disconnect");

        private final String name;

        Command(final String name) {
            this.name = name;
        }

        /** @return the command's name in a message */
        String messageName() {
            return this.name;
        }

        static Optional<Command> of(final String name) {
            return Arrays.stream(values()).filter(command -> command.name.equals(name)).findFirst();
        }
    }

    private NeutralMessages() {
    }

    /**
     * @param text a message the client sent
     * @return the message's fields
     * @throws MalformedMessage when it is no JSON object with a command
     */
    static JsonNode request(final String text) throws MalformedMessage {
        try {
            final JsonNode message = JSON.readTree(text);
            if (message == null || !message.isObject() || !message.path("command").isString()) {
                throw new MalformedMessage("is no JSON object with a command");
            }
            return message;
        } catch (final JacksonException exception) {
            throw new MalformedMessage("is no JSON: " + exception.getOriginalMessage());
        }
    }

    /**
     * @param message a request
     * @return the command it names
     * @throws MalformedMessage when the protocol has no such command
     */
    static Command command(final JsonNode message) throws MalformedMessage {
        final String name = message.path("command").asString();
        return Command.of(name).orElseThrow(() -> new MalformedMessage("names the unknown command " + name));
    }

    /**
     * @param message a login
     * @return the login it carries
     * @throws MalformedMessage when it carries no protocol version or no login
     */
    static NeutralLogin login(final JsonNode message) throws MalformedMessage {
        if (!message.path(PROTOCOL_VERSION).isIntegralNumber()) {
            throw new MalformedMessage("carries no protocolVersion");
        }
        final NeutralLogin.ClientDetails client = new NeutralLogin.ClientDetails(text(message, "clientName"),
                text(message, "clientVersion"), text(message, "driverName"));
        return new NeutralLogin(message.path(PROTOCOL_VERSION).asInt(), text(message, "database"),
                credentials(message), client);
    }

    private static NeutralLogin.Credentials credentials(final JsonNode message) throws MalformedMessage {
        final String user = text(message, "user");
        if (message.has("clientId") && message.has("clientSecret")) {
            return new NeutralLogin.ClientSecret(text(message, "clientId"), secret(message, "clientSecret"));
        }
        if (user != null && message.has("accessToken")) {
            return new NeutralLogin.AccessToken(user, secret(message, "accessToken"));
        }
        if (user != null && message.has("password")) {
            return new NeutralLogin.DatabasePassword(user, secret(message, "password"));
        }
        throw new MalformedMessage("carries no user with a password or an access token, and no clientId with a "
                + "clientSecret");
    }

    /** @return the credential of the field, which must hold text that is not blank */
    private static Secret secret(final JsonNode message, final String field) throws MalformedMessage {
        final String value = required(message, field);
        if (value.isBlank()) {
            throw new MalformedMessage("carries a blank " + field);
        }
        return Secret.of(value);
    }

    /**
     * @param message a request
     * @param field   a field that must hold text
     * @return its text
     * @throws MalformedMessage when it does not
     */
    static String required(final JsonNode message, final String field) throws MalformedMessage {
        final JsonNode value = message.path(field);
        if (!value.isString()) {
            throw new MalformedMessage("carries no text " + field);
        }
        return value.asString();
    }

    /**
     * @param message a request
     * @param field   a field that must hold a whole number
     * @return its number
     * @throws MalformedMessage when it does not
     */
    static int number(final JsonNode message, final String field) throws MalformedMessage {
        final JsonNode value = message.path(field);
        if (!value.isIntegralNumber()) {
            throw new MalformedMessage("carries no whole number " + field);
        }
        return value.asInt();
    }

    /**
     * @param message a request
     * @return the rows of a result's first chunk, {@link #DEFAULT_FETCH_SIZE} when the client does not say
     * @throws MalformedMessage when it is not a positive number
     */
    static int fetchSize(final JsonNode message) throws MalformedMessage {
        if (!message.has("fetchSize")) {
            return DEFAULT_FETCH_SIZE;
        }
        final int size = number(message, "fetchSize");
        if (size < 1) {
            throw new MalformedMessage("carries a fetchSize below 1");
        }
        return size;
    }

    /**
     * @param message a batch
     * @return its statements
     * @throws MalformedMessage when it carries no list of statements
     */
    static List<String> sqlTexts(final JsonNode message) throws MalformedMessage {
        final JsonNode texts = message.path("sqlTexts");
        if (!texts.isArray() || texts.isEmpty()) {
            throw new MalformedMessage("carries no list sqlTexts");
        }
        final List<String> statements = new ArrayList<>();
        for (final JsonNode text : texts) {
            if (!text.isString()) {
                throw new MalformedMessage("carries a statement in sqlTexts that is no text");
            }
            statements.add(text.asString());
        }
        return statements;
    }

    /**
     * @param message a prepared statement's run
     * @return the parameters of one run, or of each run of a batch
     * @throws MalformedMessage when they are not a list of lists
     */
    static List<List<Object>> parameters(final JsonNode message) throws MalformedMessage {
        final JsonNode sets = message.path("parameters");
        if (sets.isMissingNode()) {
            return List.of(List.of());
        }
        if (!sets.isArray() || sets.isEmpty()) {
            throw new MalformedMessage("carries parameters that are no list of lists");
        }
        final List<List<Object>> parameterSets = new ArrayList<>();
        for (final JsonNode set : sets) {
            if (!set.isArray()) {
                throw new MalformedMessage("carries parameters that are no list of lists");
            }
            final List<Object> values = new ArrayList<>();
            set.forEach(value -> values.add(value(value)));
            parameterSets.add(values);
        }
        return parameterSets;
    }

    /**
     * @param message the attributes to set
     * @return whether each statement commits on its own, if given
     */
    static Optional<Boolean> autocommit(final JsonNode message) {
        final JsonNode value = message.path(ATTRIBUTES).path("autocommit");
        return value.isBoolean() ? Optional.of(value.booleanValue()) : Optional.empty();
    }

    /**
     * @param message the attributes to set
     * @return whether the session's transactions are read-only, if given
     */
    static Optional<Boolean> readOnly(final JsonNode message) {
        final JsonNode value = message.path(ATTRIBUTES).path("readOnly");
        return value.isBoolean() ? Optional.of(value.booleanValue()) : Optional.empty();
    }

    /**
     * @param message the attributes to set
     * @return the most lag, in transactions, the session accepts for a routed read, if given; a negative number or
     *         {@code null} accepts any lag
     */
    static Optional<OptionalLong> maxReadLagTransactions(final JsonNode message) {
        final JsonNode attributes = message.path(ATTRIBUTES);
        if (!attributes.has(NeutralSession.MAX_READ_LAG_TRANSACTIONS)) {
            return Optional.empty();
        }
        final JsonNode value = attributes.path(NeutralSession.MAX_READ_LAG_TRANSACTIONS);
        return Optional.of(value.isIntegralNumber() && value.longValue() >= 0 ? OptionalLong.of(value.longValue())
                : OptionalLong.empty());
    }

    /**
     * @param message the attributes to set
     * @return the current schema, if given
     */
    static Optional<String> currentSchema(final JsonNode message) {
        final JsonNode value = message.path(ATTRIBUTES).path("currentSchema");
        return value.isString() ? Optional.of(value.asString()) : Optional.empty();
    }

    /**
     * @param message a metadata request
     * @return what it asks about the database's objects
     * @throws MalformedMessage when its {@code metadataType} is unknown
     */
    static MetadataQuery metadata(final JsonNode message) throws MalformedMessage {
        final String catalog = text(message, "catalog");
        return switch (required(message, "metadataType")) {
            case "schemas" -> new MetadataQuery.Schemas(catalog, text(message, SCHEMA_PATTERN));
            case "tables" -> new MetadataQuery.Tables(catalog, text(message, SCHEMA_PATTERN),
                    text(message, "tablePattern"), texts(message.path("types")));
            case COLUMNS -> new MetadataQuery.Columns(catalog, text(message, SCHEMA_PATTERN),
                    text(message, "tablePattern"), text(message, "columnPattern"));
            case "primaryKeys" -> new MetadataQuery.PrimaryKeys(catalog, text(message, "schema"),
                    text(message, "table"));
            case "types" -> new MetadataQuery.Types();
            default -> throw new MalformedMessage("names the unknown metadataType " + message.path("metadataType")
                    .asString() + "; the known ones are schemas, tables, columns, primaryKeys, and types");
        };
    }

    /**
     * @param responseData the answer's data, or {@code null} for an answer without data
     * @return the message of a command that succeeded
     */
    static String ok(final ObjectNode responseData) {
        final ObjectNode answer = NODES.objectNode().put(STATUS, "ok");
        if (responseData != null) {
            answer.set("responseData", responseData);
        }
        return JSON.writeValueAsString(answer);
    }

    /**
     * @param answer   the message of a command that succeeded
     * @param warnings the warnings the gateway has for the client, with their warning codes
     * @return the message with its warnings, unchanged when there are none
     */
    // [impl -> dsn~write-mode-chosen-per-transaction~1]
    static String warned(final String answer, final List<String> warnings) {
        if (warnings.isEmpty()) {
            return answer;
        }
        final ObjectNode warned = (ObjectNode) JSON.readTree(answer);
        final ArrayNode texts = warned.putArray("warnings");
        warnings.forEach(texts::add);
        return JSON.writeValueAsString(warned);
    }

    /**
     * @param sqlState the SQLSTATE
     * @param text     the database's or the gateway's message
     * @return the message of a command that failed
     */
    static String error(final String sqlState, final String text) {
        final ObjectNode answer = NODES.objectNode().put(STATUS, "error");
        answer.putObject("exception").put("sqlState", sqlState).put("text", text);
        return JSON.writeValueAsString(answer);
    }

    /**
     * @param sqlState the SQLSTATE
     * @param text     the message with its error code
     * @return the message the gateway sends before it ends a session
     */
    static String sessionEnded(final String sqlState, final String text) {
        final ObjectNode answer = NODES.objectNode().put(STATUS, "error").put("event", "sessionEnded");
        answer.putObject("exception").put("sqlState", sqlState).put("text", text);
        return JSON.writeValueAsString(answer);
    }

    /**
     * @param malformed what is wrong with the message
     * @return the message of a request the gateway cannot read
     */
    static String malformed(final MalformedMessage malformed) {
        return error("08P01", ErrorMessage.error(MALFORMED)
                .message("The message {{problem|uq}}.", malformed.getMessage())
                .mitigation("Send the messages that doc/api/websocket-protocol-v1.md describes.").toString());
    }

    /**
     * @param version  the protocol version the session speaks
     * @param provider the provider that serves the session
     * @param session  the session's identifier
     * @return the data of a login's answer
     */
    static ObjectNode loggedIn(final int version, final String provider, final String session) {
        return NODES.objectNode().put(PROTOCOL_VERSION, version).put("provider", provider).put("sessionId", session);
    }

    /**
     * @param result a statement's result
     * @return the data of its answer
     */
    static ObjectNode result(final NeutralResult result) {
        final ObjectNode data = NODES.objectNode();
        switch (result) {
            case NeutralResult.ResultSet rows -> {
                data.put(RESULT_TYPE, RESULT_SET);
                data.set(RESULT_SET, resultSet(rows));
            }
            case NeutralResult.RowCount(long count) -> data.put(RESULT_TYPE, "rowCount").put("rowCount", count);
            case NeutralResult.RowCounts(List<Long> counts) -> {
                final ArrayNode values = data.putArray("rowCounts");
                counts.forEach(values::add);
            }
        }
        return data;
    }

    /**
     * @param rows a chunk of a result
     * @return the data of a fetch's or a metadata request's answer
     */
    static ObjectNode chunk(final NeutralResult.ResultSet rows) {
        final ObjectNode data = NODES.objectNode();
        data.set(RESULT_SET, resultSet(rows));
        return data;
    }

    /**
     * @param rows a chunk of a result
     * @return the answer of a fetch, the same as {@code ok(chunk(rows))}, written without building it as a tree first
     */
    static String okChunk(final NeutralResult.ResultSet rows) {
        return streamed(rows, false);
    }

    /**
     * @param result what a statement answered
     * @return its answer, the same as {@code ok(result(result))}; a result set is written without building a tree first
     */
    static String okResult(final NeutralResult result) {
        return result instanceof NeutralResult.ResultSet rows ? streamed(rows, true) : ok(result(result));
    }

    private static String streamed(final NeutralResult.ResultSet rows, final boolean typed) {
        final java.io.StringWriter text = new java.io.StringWriter(256 + rows.rows().size() * 64);
        try (JsonGenerator json = JSON.createGenerator(text)) {
            json.writeStartObject();
            json.writeName(STATUS);
            json.writeString("ok");
            json.writeName("responseData");
            json.writeStartObject();
            if (typed) {
                json.writeName(RESULT_TYPE);
                json.writeString(RESULT_SET);
            }
            json.writeName(RESULT_SET);
            json.writeStartObject();
            json.writeName("resultSetHandle");
            json.writeNumber(rows.handle());
            json.writeName("hasMore");
            json.writeBoolean(rows.more());
            if (rows.boundary().isPresent()) {
                json.writeName(READ_BOUNDARY);
                json.writeNumber(rows.boundary().getAsLong());
            }
            json.writeName(COLUMNS);
            json.writeStartArray();
            for (final ResultColumn column : rows.columns()) {
                json.writeStartObject();
                json.writeName("name");
                json.writeString(column.label());
                json.writeName("type");
                json.writeString(column.type());
                json.writeName("typeName");
                json.writeString(column.typeName());
                json.writeName("precision");
                json.writeNumber(column.precision());
                json.writeName("scale");
                json.writeNumber(column.scale());
                json.writeName("nullable");
                json.writeBoolean(column.nullable());
                json.writeEndObject();
            }
            json.writeEndArray();
            json.writeName("rows");
            json.writeStartArray();
            for (final List<Object> row : rows.rows()) {
                json.writeStartArray();
                for (final Object value : row) {
                    write(json, value);
                }
                json.writeEndArray();
            }
            json.writeEndArray();
            json.writeEndObject();
            json.writeEndObject();
            json.writeEndObject();
        }
        return text.toString();
    }

    /** Writes a value as {@link #json(Object)} gives it. */
    private static void write(final JsonGenerator json, final Object value) {
        switch (value) {
            case null -> json.writeNull();
            case Boolean bool -> json.writeBoolean(bool);
            case Integer number -> json.writeNumber(number);
            case Long number -> json.writeNumber(number);
            case Short number -> json.writeNumber(number);
            case BigInteger number -> json.writeNumber(number);
            case BigDecimal number -> json.writeNumber(number);
            case Double number -> json.writeNumber(number);
            case Float number -> json.writeNumber(number);
            case String string -> json.writeString(string);
            case byte[] bytes -> json.writeString(Base64.getEncoder().encodeToString(bytes));
            case TemporalAccessor temporal -> json.writeString(temporal.toString());
            case Array array -> json.writeTree(array(array));
            default -> json.writeString(value.toString());
        }
    }

    /**
     * @param handle a prepared statement's handle
     * @return the data of a preparation's answer
     */
    static ObjectNode prepared(final int handle) {
        return NODES.objectNode().put("statementHandle", handle);
    }

    /**
     * @param attributes the session's attributes
     * @return the data of an attributes request's answer
     */
    static ObjectNode attributes(final Map<String, Object> attributes) {
        final ObjectNode data = NODES.objectNode();
        final ObjectNode values = data.putObject(ATTRIBUTES);
        attributes.forEach((name, value) -> values.set(name, json(value)));
        return data;
    }

    private static ObjectNode resultSet(final NeutralResult.ResultSet rows) {
        final ObjectNode resultSet = NODES.objectNode().put("resultSetHandle", rows.handle())
                .put("hasMore", rows.more());
        rows.boundary().ifPresent(boundary -> resultSet.put(READ_BOUNDARY, boundary));
        final ArrayNode columns = resultSet.putArray(COLUMNS);
        for (final ResultColumn column : rows.columns()) {
            columns.addObject().put("name", column.label()).put("type", column.type())
                    .put("typeName", column.typeName()).put("precision", column.precision())
                    .put("scale", column.scale()).put("nullable", column.nullable());
        }
        final ArrayNode data = resultSet.putArray("rows");
        for (final List<Object> row : rows.rows()) {
            final ArrayNode values = data.addArray();
            row.forEach(value -> values.add(json(value)));
        }
        return resultSet;
    }

    /**
     * @param value a value the database answered
     * @return its JSON: numbers, text, and booleans as such, times in ISO 8601, bytes in base64, other values as text
     */
    static JsonNode json(final Object value) {
        return switch (value) {
            case null -> NODES.nullNode();
            case Boolean bool -> NODES.booleanNode(bool);
            case Integer number -> NODES.numberNode(number);
            case Long number -> NODES.numberNode(number);
            case Short number -> NODES.numberNode(number);
            case BigInteger number -> NODES.numberNode(number);
            case BigDecimal number -> NODES.numberNode(number);
            case Double number -> NODES.numberNode(number);
            case Float number -> NODES.numberNode(number);
            case String text -> NODES.stringNode(text);
            case byte[] bytes -> NODES.stringNode(Base64.getEncoder().encodeToString(bytes));
            case TemporalAccessor temporal -> NODES.stringNode(temporal.toString());
            case Array array -> array(array);
            default -> NODES.stringNode(value.toString());
        };
    }

    private static JsonNode array(final Array array) {
        try {
            final ArrayNode values = NODES.arrayNode();
            for (final Object element : (Object[]) array.getArray()) {
                values.add(json(element));
            }
            return values;
        } catch (final SQLException | ClassCastException _) {
            return NODES.stringNode(array.toString());
        }
    }

    private static Object value(final JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isIntegralNumber()) {
            return value.canConvertToLong() ? (Object) value.longValue() : value.bigIntegerValue();
        }
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (value.isObject() && value.path("type").isString() && value.path("value").isString()) {
            return typed(value.path("type").asString(), value.path("value").asString());
        }
        return value.isString() ? value.asString() : value.toString();
    }

    /**
     * A parameter that JSON cannot carry with its type, {@code {"type": "DATE", "value": "2026-12-08"}}, becomes the
     * Java value the database's driver binds with that type; an unknown type stays text.
     */
    private static Object typed(final String type, final String value) {
        try {
            return switch (type) {
                case "DATE" -> LocalDate.parse(value);
                case "TIME" -> LocalTime.parse(value);
                case "TIMESTAMP" -> LocalDateTime.parse(value);
                case "TIMESTAMP_WITH_TIMEZONE" -> OffsetDateTime.parse(value);
                case "BINARY" -> Base64.getDecoder().decode(value);
                case "UUID" -> UUID.fromString(value);
                case "DOUBLE" -> Double.valueOf(value);
                case "REAL" -> Float.valueOf(value);
                default -> value;
            };
        } catch (final DateTimeParseException | IllegalArgumentException _) {
            return value;
        }
    }

    private static String text(final JsonNode message, final String field) {
        final JsonNode value = message.path(field);
        return value.isString() ? value.asString() : null;
    }

    private static List<String> texts(final JsonNode values) {
        if (!values.isArray()) {
            return List.of();
        }
        final List<String> texts = new ArrayList<>();
        values.forEach(value -> texts.add(value.asString()));
        return List.copyOf(texts);
    }

    /** A message the gateway cannot read, with what is wrong with it. */
    static final class MalformedMessage extends Exception {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        MalformedMessage(final String problem) {
            super(problem);
        }
    }
}
