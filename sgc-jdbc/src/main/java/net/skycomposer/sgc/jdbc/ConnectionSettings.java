package net.skycomposer.sgc.jdbc;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.function.Supplier;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * The settings of a connection, from the URL {@code jdbc:sgc://host1[:port][,host2[:port]]/database[?option=value&...]}
 * and the connection properties, which win over the URL's options, among them the options of PostgreSQL's driver that
 * mean something through the gateway: {@code currentSchema}, {@code ApplicationName}, {@code readOnly}, {@code defaultRowFetchSize},
 * {@code loginTimeout}, {@code sslmode}, and {@code sslrootcert}, and the gateway's own {@code maxReadLagTransactions}.
 *
 * @param hosts               the gateway instances of the URL, in order; the driver connects to the first
 * @param database            the database, which names the gateway's reference
 * @param provider            the database provider behind the gateway, {@code postgresql} by default
 * @param login               how the login authenticates
 * @param user                the database user, or the client ID of a client-secret login
 * @param password            the user's password, or the client's secret
 * @param accessToken         the token of a token login, if given as a property
 * @param tokenSupplier       the supplier of a token login's tokens, if given as the object property
 *                            {@code sgc.tokenSupplier}
 * @param applicationName     the application's name, which the database session shows
 * @param currentSchema       the schema the session starts in, if set
 * @param readOnly            whether the session starts read-only
 * @param maxReadLagTransactions the most lag, in transactions, the session accepts for a read the gateway routes to a
 *                            subscriber of an exclusive replicable virtual schema; empty for any
 * @param defaultRowFetchSize the rows a result fetches at once, 0 for the gateway's default
 * @param fetchesAhead        the fetches a result keeps on their way while the application reads, 0 for none
 * @param loginTimeoutSeconds how long connecting may take, in seconds
 * @param tls                 how the gateway's certificate is checked
 * @param url                 the URL as given
 */
record ConnectionSettings(List<Address> hosts, String database, String provider, Login login, String user,
        Secret password, Optional<Secret> accessToken, Optional<Supplier<String>> tokenSupplier, String applicationName,
        Optional<String> currentSchema, boolean readOnly, OptionalLong maxReadLagTransactions, int defaultRowFetchSize, int fetchesAhead, int loginTimeoutSeconds,
        TlsSettings tls, String url) {
    /** The prefix of the driver's own URLs. */
    static final String PREFIX = "jdbc:sgc:";
    /** How many fetches a result keeps on their way by default. */
    static final int DEFAULT_FETCHES_AHEAD = 2;
    /** The port of the gateway's WebSocket protocol. */
    static final int DEFAULT_PORT = 8765;
    /** The object property that carries a token supplier, a {@code java.util.function.Supplier<String>}. */
    static final String TOKEN_SUPPLIER = "sgc.tokenSupplier";
    private static final String URL_FORM = "jdbc:sgc://<host>[:<port>][,<host>[:<port>]]/<database>[?<option>=<value>&...]";

    /** A gateway instance of the URL. */
    record Address(String host, int port) {
        @Override
        public String toString() {
            return this.host + ":" + this.port;
        }
    }

    /**
     * How the gateway's certificate is checked.
     *
     * @param verify      whether the certificate is checked at all ({@code sslmode=require} does not check it)
     * @param rootCert    a file with the certificate or authority to trust instead of the JVM's, if set
     * @param fingerprint the SHA-256 fingerprint of the certificate to pin, hexadecimal, if set
     */
    record TlsSettings(boolean verify, Optional<String> rootCert, Optional<String> fingerprint) {
    }

    /** How a login authenticates: the option {@code login}. */
    enum Login {
        /** A database user and password, which the database checks. */
        PASSWORD,
        /** A token of the realm, which the database checks. */
        TOKEN,
        /** A client ID and secret, which the gateway exchanges for the client's token. */
        CLIENT_SECRET
    }

    /**
     * @param url    the URL
     * @param info   the connection properties, such as {@code user} and {@code password}
     * @return the settings
     * @throws SQLException when the URL or an option is not valid
     */
    static ConnectionSettings parse(final String url, final Properties info) throws SQLException {
        if (url == null || !url.startsWith(PREFIX + "//")) {
            throw invalid("The URL {{url}} does not start with " + PREFIX + "//.", String.valueOf(url));
        }
        final String rest = url.substring(PREFIX.length() + 2);
        final int question = rest.indexOf('?');
        final String path = question < 0 ? rest : rest.substring(0, question);
        final Map<String, String> options = options(question < 0 ? "" : rest.substring(question + 1));
        final Map<String, Object> objects = new HashMap<>();
        if (info != null) {
            for (final String name : info.stringPropertyNames()) {
                options.put(name.toLowerCase(Locale.ROOT), info.getProperty(name));
            }
            info.forEach((name, value) -> objects.put(String.valueOf(name).toLowerCase(Locale.ROOT), value));
        }
        final int slash = path.indexOf('/');
        final List<Address> hosts = hosts(slash < 0 ? path : path.substring(0, slash), url);
        final String database = slash < 0 ? "" : decode(path.substring(slash + 1));
        final Optional<Supplier<String>> supplier = supplier(objects.get(TOKEN_SUPPLIER.toLowerCase(Locale.ROOT)));
        final Optional<Secret> token = present(options.get("accesstoken"))
                .or(() -> present(options.get("refreshtoken"))).map(Secret::of);
        return new ConnectionSettings(hosts, database, options.getOrDefault("provider", "postgresql"),
                login(options.get("login"), token.isPresent() || supplier.isPresent()), options.getOrDefault("user", ""),
                Secret.of(options.get("password")), token, supplier,
                options.getOrDefault("applicationname", "sgc-jdbc"), present(options.get("currentschema")),
                Boolean.parseBoolean(options.getOrDefault("readonly", "false")), lag(options),
                number(options, "defaultrowfetchsize", 0), number(options, "fetchesahead", DEFAULT_FETCHES_AHEAD),
                number(options, "logintimeout", 10), tls(options), url);
    }

    private static Map<String, String> options(final String query) {
        final Map<String, String> options = new HashMap<>();
        for (final String pair : query.split("&")) {
            final int equals = pair.indexOf('=');
            if (equals > 0) {
                options.put(decode(pair.substring(0, equals)).toLowerCase(Locale.ROOT), decode(pair.substring(equals + 1)));
            }
        }
        return options;
    }

    private static List<Address> hosts(final String list, final String url) throws SQLException {
        final List<Address> hosts = new ArrayList<>();
        for (final String entry : list.split(",", -1)) {
            final String address = entry.trim();
            if (address.isEmpty()) {
                throw invalid("The URL {{url}} names an empty host.", url);
            }
            final int colon = address.lastIndexOf(':');
            if (colon < 0) {
                hosts.add(new Address(address, DEFAULT_PORT));
            } else {
                hosts.add(new Address(address.substring(0, colon), port(address.substring(colon + 1), url)));
            }
        }
        return List.copyOf(hosts);
    }

    private static int port(final String value, final String url) throws SQLException {
        try {
            return Integer.parseInt(value);
        } catch (final NumberFormatException exception) {
            throw invalid("The URL {{url}} has a port that is no number.", url);
        }
    }

    private static Login login(final String value, final boolean token) throws SQLException {
        if (value == null || value.isBlank()) {
            return token ? Login.TOKEN : Login.PASSWORD;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
        case "password" -> Login.PASSWORD;
        case "token" -> Login.TOKEN;
        case "client-secret" -> Login.CLIENT_SECRET;
        default -> throw invalid("The option login has the unknown value {{value}}; use password, token, or "
                + "client-secret.", value);
        };
    }

    @SuppressWarnings("unchecked")
    private static Optional<Supplier<String>> supplier(final Object value) throws SQLException {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Supplier<?>) {
            return Optional.of((Supplier<String>) value);
        }
        throw invalid("The property " + TOKEN_SUPPLIER + " holds a {{type|uq}}, not a token supplier.",
                value.getClass().getName());
    }

    private static TlsSettings tls(final Map<String, String> options) throws SQLException {
        final String mode = options.getOrDefault("sslmode", "verify-full").toLowerCase(Locale.ROOT);
        if (!List.of("require", "verify-ca", "verify-full").contains(mode)) {
            throw invalid("The option sslmode has the value {{value}}; the gateway needs require, verify-ca, or "
                    + "verify-full.", mode);
        }
        return new TlsSettings(!"require".equals(mode), present(options.get("sslrootcert")),
                present(options.get("sslfingerprint")));
    }

    /** @return the accepted lag of {@code maxReadLagTransactions}, empty when it is not set */
    private static OptionalLong lag(final Map<String, String> options) throws SQLException {
        final String value = options.get("maxreadlagtransactions");
        return value == null || value.isBlank() ? OptionalLong.empty()
                : OptionalLong.of(number(options, "maxreadlagtransactions", 0));
    }

    private static int number(final Map<String, String> options, final String option, final int otherwise)
            throws SQLException {
        final String value = options.get(option);
        if (value == null || value.isBlank()) {
            return otherwise;
        }
        try {
            final int number = Integer.parseInt(value.trim());
            if (number < 0) {
                throw new NumberFormatException(value);
            }
            return number;
        } catch (final NumberFormatException exception) {
            throw invalid("The option " + option + " needs a number of at least 0, not {{value}}.", value);
        }
    }

    private static Optional<String> present(final String value) {
        return Optional.ofNullable(value).filter(text -> !text.isBlank());
    }

    private static String decode(final String text) {
        return URLDecoder.decode(text, StandardCharsets.UTF_8);
    }

    private static SQLException invalid(final String message, final String value) {
        return new SQLException(ErrorMessage.error("E-JDBC-2").message(message, value)
                .mitigation("Write the URL as " + URL_FORM + ".").toString(), "08001");
    }

    /** @return the first gateway instance, which the driver connects to */
    Address first() {
        return this.hosts.get(0);
    }

    /**
     * @return the token of a token login: the supplier's current one, or the property's
     * @throws SQLException when there is none
     */
    String token() throws SQLException {
        final Optional<String> supplied = this.tokenSupplier.map(Supplier::get).filter(text -> !text.isBlank());
        if (supplied.isPresent()) {
            return supplied.get();
        }
        if (this.accessToken.isPresent()) {
            return this.accessToken.get().reveal();
        }
        if (!this.password.isBlank()) {
            return this.password.reveal();
        }
        throw new SQLException(ErrorMessage.error("E-JDBC-3").message("A token login has no token.")
                .mitigation("Pass the token as the property accessToken or password, or a supplier as "
                        + TOKEN_SUPPLIER + ".").toString(), "28000");
    }

    @Override
    public String toString() {
        return "ConnectionSettings[hosts=" + this.hosts + ", database=" + this.database + ", login=" + this.login
                + ", user=" + this.user + ", password=" + this.password + "]";
    }
}
