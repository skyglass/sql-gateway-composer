package net.skycomposer.sgc.gateway;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.UUID;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.testsupport.SharedTestDatabase;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * Starts the gateway's protocol connector in a test on a free port, with the shared PostgreSQL container's own key and
 * certificate (ADR-161) as a base64 key store behind a file reference (ADR-137), and three references to that
 * container: {@code rewind-bank} to its database, {@code reference} to the database {@code postgres}, and
 * {@code unverified} to an address of this machine that its certificate does not name.
 */
public final class TestProtocolConnector {
    /** The database of the default reference {@code reference}. */
    public static final String DEFAULT_REFERENCE_DATABASE = "postgres";
    /** The subscriber of reference {@code rewind-bank}, with the same logins, on a database of its own. */
    public static final String SUBSCRIBER = "rewind-bank-copy";
    /** The subscriber's database on the shared container. */
    public static final String SUBSCRIBER_DATABASE = "rewind_bank_copy";

    private static final Path BUILD = Path.of("target").toAbsolutePath();
    private static final int PORT = freePort();
    /** The catalog login of reference {@code rewind-bank} in this JVM, which a scenario's DBA creates (ADR-206). */
    public static final String CATALOG_USER = "sgc_catalog_" + UUID.randomUUID().toString().replace("-", "")
            .substring(0, 12);
    /** The catalog login's password in this JVM. */
    public static final String CATALOG_PASSWORD = UUID.randomUUID().toString();
    /** The apply login of reference {@code rewind-bank} in this JVM, which the DBA creates and grants schemas to. */
    public static final String APPLY_USER = "sgc_apply_" + UUID.randomUUID().toString().replace("-", "")
            .substring(0, 12);
    /** The JVM's schema of the results of long reads, which its apply login owns. */
    public static final String RESULTS_SCHEMA = APPLY_USER + "_results";
    /** The apply login's password in this JVM. */
    public static final String APPLY_PASSWORD = UUID.randomUUID().toString();

    /** An address of this machine that reaches the container but that its certificate does not name. */
    public static final String UNVERIFIED_HOST = unverifiedHost();

    private TestProtocolConnector() {
    }

    /** @return the connector's port */
    public static int port() {
        return PORT;
    }

    /**
     * @param database the database a client's login names
     * @param options  further URL options, such as {@code &channelBinding=require}
     * @return a JDBC URL through the gateway that verifies its certificate and host name
     */
    public static String jdbcUrl(final String database, final String options) {
        return jdbcUrl(PORT, database, options);
    }

    /**
     * @param port     the port of a connector that a test registered on a port of its own
     * @param database the database a client's login names
     * @param options  further URL options
     * @return a JDBC URL through that connector that verifies its certificate and host name
     */
    public static String jdbcUrl(final int port, final String database, final String options) {
        return "jdbc:postgresql://localhost:" + port + "/" + database + "?sslmode=verify-full&sslrootcert="
                + TestCertificateAuthority.shared().caCertificate() + options;
    }

    /** @param registry the test's dynamic properties */
    public static void register(final DynamicPropertyRegistry registry) {
        register(registry, PORT);
    }

    /**
     * @param registry the test's dynamic properties
     * @param port     the connector's port, for a test whose context runs beside the shared one in the same JVM
     */
    public static void register(final DynamicPropertyRegistry registry, final int port) {
        register(registry, port, TestCertificateAuthority.shared());
    }

    /**
     * @param registry  the test's dynamic properties
     * @param port      the connector's port
     * @param presented the authority whose server certificate the connector presents:
     *                  {@link TestCertificateAuthority#gateways()} for a certificate of the gateway's own (ADR-161)
     */
    public static void register(final DynamicPropertyRegistry registry, final int port,
            final TestCertificateAuthority presented) {
        final PostgreSQLContainer database = SharedTestDatabase.container();
        final TestCertificateAuthority authority = TestCertificateAuthority.shared();
        final int mapped = database.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT);
        registry.add("sgc.gateway.protocol.port", () -> port);
        registry.add("sgc.gateway.ws.port", () -> 0);
        registry.add("sgc.gateway.protocol.keystore", () -> "file:" + ownerOnly("protocol-keystore.base64",
                base64(presented.serverKeystore())));
        registry.add("sgc.gateway.protocol.keystore-password", () -> "file:" + ownerOnly("protocol-keystore.password",
                presented.keystorePassword()));
        registry.add("sgc.gateway.protocol.upstream-trust", () -> "file:" + authority.caCertificate());
        registry.add("sgc.gateway.references.rewind-bank.url",
                () -> "postgresql://localhost:" + mapped + "/" + database.getDatabaseName());
        CatalogLogin.created();
        CatalogLogin.applyLoginCreated();
        registry.add("sgc.gateway.references.rewind-bank.apply-user", () -> APPLY_USER);
        registry.add("sgc.gateway.buffer.apply.schema", () -> APPLY_USER);
        registry.add("sgc.gateway.async-queries.results-schema", () -> RESULTS_SCHEMA);
        registry.add("sgc.gateway.buffer.max-backlog", () -> "300");
        registry.add("sgc.gateway.instance-group.instance-id", () -> "acceptance");
        registry.add("sgc.gateway.instance-group.directory", () -> ownerOnlyDirectory("instance-group").toString());
        final String objects = ownerOnlyDirectory("objects").toString();
        registry.add("sgc.gateway.object-storage.directory", () -> objects);
        registry.add("sgc.gateway.references.rewind-bank.apply-password", () -> "file:" + ownerOnly(
                "apply.password", APPLY_PASSWORD));
        registry.add("sgc.gateway.references.rewind-bank.catalog-user", () -> CATALOG_USER);
        registry.add("sgc.gateway.references.rewind-bank.catalog-password", () -> "file:" + ownerOnly(
                "catalog.password", CATALOG_PASSWORD));
        registry.add("sgc.gateway.references." + SUBSCRIBER + ".url",
                () -> "postgresql://localhost:" + mapped + "/" + SUBSCRIBER_DATABASE);
        registry.add("sgc.gateway.references." + SUBSCRIBER + ".apply-user", () -> APPLY_USER);
        registry.add("sgc.gateway.references." + SUBSCRIBER + ".apply-password", () -> "file:" + ownerOnly(
                "apply.password", APPLY_PASSWORD));
        registry.add("sgc.gateway.references." + SUBSCRIBER + ".catalog-user", () -> CATALOG_USER);
        registry.add("sgc.gateway.references." + SUBSCRIBER + ".catalog-password", () -> "file:" + ownerOnly(
                "catalog.password", CATALOG_PASSWORD));
        registry.add("sgc.gateway.references.reference.url",
                () -> "postgresql://localhost:" + mapped + "/" + DEFAULT_REFERENCE_DATABASE);
        registry.add("sgc.gateway.references.unverified.url",
                () -> "postgresql://" + UNVERIFIED_HOST + ":" + mapped + "/" + database.getDatabaseName());
    }

    /**
     * The DBA creates the JVM's catalog login once, before the gateway starts and reads its first structures (ADR-206),
     * by the user guide's setup, and drops it when the JVM ends.
     */
    private static final class CatalogLogin {
        private static boolean created;
        private static boolean applyCreated;

        /** The DBA creates the JVM's apply login once, by the user guide's setup, and drops it when the JVM ends. */
        static synchronized void applyLoginCreated() {
            if (applyCreated) {
                return;
            }
            try {
                SharedTestDatabase.applySetup("apply-login", java.util.Map.of("ROLE", APPLY_USER, "PASSWORD",
                        APPLY_PASSWORD));
                SharedTestDatabase.applySetup("apply-schema", java.util.Map.of("ROLE", APPLY_USER, "APPLY_SCHEMA",
                        APPLY_USER));
                created();
                SharedTestDatabase.applySetup(SUBSCRIBER_DATABASE, "apply-schema", java.util.Map.of("ROLE",
                        APPLY_USER, "APPLY_SCHEMA", APPLY_USER));
                SharedTestDatabase.applySetup("long-read-results", java.util.Map.of("ROLE", APPLY_USER,
                        "RESULTS_SCHEMA", RESULTS_SCHEMA));
            } catch (final java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
            applyCreated = true;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                dropOwnedIn(SUBSCRIBER_DATABASE, APPLY_USER);
                dropRole(APPLY_USER);
            }));
        }

        private static void dropOwnedIn(final String database, final String role) {
            try (java.sql.Connection dba = SharedTestDatabase.asDba(database);
                    java.sql.Statement statement = dba.createStatement()) {
                statement.execute("DROP OWNED BY " + role);
            } catch (final java.sql.SQLException _) {
                // the shared container or the database may be gone already
            }
        }

        private static void dropRole(final String role) {
            try (java.sql.Connection dba = SharedTestDatabase.asDba();
                    java.sql.Statement statement = dba.createStatement()) {
                statement.execute("DROP OWNED BY " + role);
                statement.execute("DROP ROLE IF EXISTS " + role);
            } catch (final java.sql.SQLException _) {
                // the shared container may be gone already
            }
        }

        static synchronized void created() {
            if (created) {
                return;
            }
            try {
                SharedTestDatabase.createDatabase(SUBSCRIBER_DATABASE);
                SharedTestDatabase.applySetup("catalog-login", java.util.Map.of("ROLE", CATALOG_USER, "PASSWORD",
                        CATALOG_PASSWORD));
            } catch (final java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
            created = true;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try (java.sql.Connection dba = SharedTestDatabase.asDba();
                        java.sql.Statement statement = dba.createStatement()) {
                    statement.execute("DROP OWNED BY " + CATALOG_USER);
                    statement.execute("DROP ROLE IF EXISTS " + CATALOG_USER);
                } catch (final java.sql.SQLException _) {
                    // the shared container may be gone already
                }
            }));
        }
    }

    private static String base64(final Path file) {
        try {
            return Base64.getEncoder().encodeToString(Files.readAllBytes(file));
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Path ownerOnlyDirectory(final String name) {
        try {
            final Path directory = Files.createTempDirectory(BUILD, name);
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            return directory;
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Path ownerOnly(final String name, final String content) {
        try {
            final Path file = Files.createTempFile(BUILD, name, ".tmp");
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(file, content);
            file.toFile().deleteOnExit();
            return file;
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static String unverifiedHost() {
        try {
            final String address = InetAddress.getLocalHost().getHostAddress();
            return "127.0.0.1".equals(address) ? "127.0.0.2" : address;
        } catch (final UnknownHostException _) {
            return "127.0.0.2";
        }
    }

    /** @return a free port of this machine */
    public static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
