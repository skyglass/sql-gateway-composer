package net.skycomposer.sgc.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.testcontainers.Testcontainers;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The one PostgreSQL container that the integration tests of a build share, also test JVMs that run at the same time
 * (ADR-35). It is started on first use under a lock of the machine, on {@link TestNetwork}, and reused between runs
 * when Testcontainers reuse is enabled ({@code scripts/testcontainers-env.sh}); its database is purged once per module
 * build ({@link OncePerBuildPurge}). Tests isolate by unique names of their own roles and schemas.
 *
 * <p>It accepts TLS only ({@code hostssl} in its {@code pg_hba.conf}), with a certificate of
 * {@link TestCertificateAuthority}, so no test can fall back to plain text, and a client can verify it with
 * {@code verify-full} ({@link #verifiedJdbcUrl()}, ADR-161).
 */
public final class SharedTestDatabase {

    /** The PostgreSQL image of the supported version (ADR-79). */
    private static final String DATABASE_PLACEHOLDER = "DATABASE";
    public static final String IMAGE = "postgres:18";

    /** The container's name on {@link TestNetwork}, for containers that connect to it. */
    public static final String NETWORK_ALIAS = "sgc-postgresql";

    /** The DBA of the shared container, without superuser, as a managed PostgreSQL's administrator (ADR-59). */
    public static final String DBA = "sgc_dba";

    private static final Path BUILD = Path.of("target").toAbsolutePath();

    /** TLS only: plain-text connections over the network are refused; the image's own scripts use the socket. */
    static final String PG_HBA = """
            local all all trust
            hostssl all all all scram-sha-256
            hostnossl all all all reject
            """;

    /** Copies the key to a file of the user {@code postgres}, which PostgreSQL requires, then starts as the image does. */
    private static final String ENTRYPOINT = "install -o postgres -g postgres -m 0600 /certs/server.key "
            + "/var/lib/postgresql/server.key && exec docker-entrypoint.sh \"$0\" \"$@\"";

    private SharedTestDatabase() {
    }

    /**
     * Returns the running shared container, starting it on first use.
     *
     * @return the container
     */
    public static PostgreSQLContainer container() {
        return Holder.CONTAINER;
    }

    /**
     * Opens a connection of the shared container's DBA, who is no superuser (ADR-59).
     *
     * @return the connection; the caller closes it
     * @throws SQLException if the DBA cannot log in
     */
    public static Connection asDba() throws SQLException {
        final PostgreSQLContainer container = container();
        return DriverManager.getConnection(container.getJdbcUrl(), DBA, container.getPassword());
    }

    /**
     * Applies a part of the user guide's database setup as the shared container's DBA, in a DBA fixture of a test.
     *
     * @param part   the part of the page {@link FreshDatabaseSetup#PAGE}
     * @param values the value of each placeholder; {@code DATABASE} is the shared container's database unless given
     * @throws SQLException if PostgreSQL refuses a statement
     */
    public static void applySetup(final String part, final Map<String, String> values) throws SQLException {
        final Map<String, String> filled = new HashMap<>(values);
        filled.putIfAbsent(DATABASE_PLACEHOLDER, container().getDatabaseName());
        try (Connection connection = asDba()) {
            FreshDatabaseSetup.guide().apply(connection, part, filled);
        }
    }

    /**
     * Creates a further database of the shared container once, as its superuser, and lets the DBA work in it by the
     * user guide's block {@code dba-database}, such as a subscriber of an exclusive replicable virtual schema.
     *
     * @param database the database's name
     * @throws SQLException if PostgreSQL refuses
     */
    public static void createDatabase(final String database) throws SQLException {
        final PostgreSQLContainer container = container();
        try (Connection connection = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword())) {
            if (names(connection, "SELECT datname FROM pg_database WHERE datname = '" + database + "'").isEmpty()) {
                DatabaseCollisions.execute(connection, "CREATE DATABASE " + database);
            }
            FreshDatabaseSetup.guide().apply(connection, "dba-database",
                    Map.of("DBA", DBA, DATABASE_PLACEHOLDER, database));
        }
    }

    /**
     * Opens a connection of the shared container's DBA to one of its databases.
     *
     * @param database the database
     * @return the connection; the caller closes it
     * @throws SQLException if the DBA cannot log in
     */
    public static Connection asDba(final String database) throws SQLException {
        final PostgreSQLContainer container = container();
        return DriverManager.getConnection("jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + database, DBA,
                container.getPassword());
    }

    /**
     * Applies a part of the user guide's database setup as the shared container's DBA in one of its databases.
     *
     * @param database the database
     * @param part     the part of the page {@link FreshDatabaseSetup#PAGE}
     * @param values   the value of each placeholder; {@code DATABASE} is the given database unless given
     * @throws SQLException if PostgreSQL refuses a statement
     */
    public static void applySetup(final String database, final String part, final Map<String, String> values)
            throws SQLException {
        final Map<String, String> filled = new HashMap<>(values);
        filled.putIfAbsent(DATABASE_PLACEHOLDER, database);
        try (Connection connection = asDba(database)) {
            FreshDatabaseSetup.guide().apply(connection, part, filled);
        }
    }

    /**
     * Drops schemas with what they hold, whoever owns them, as the container's superuser: a test JVM of another build
     * may have left one. A fixture's roles are dropped by the DBA who created them, who alone can revoke what it granted
     * (DB-10).
     *
     * @param schemas the schemas
     * @throws SQLException if PostgreSQL refuses
     */
    public static void dropSchemas(final String... schemas) throws SQLException {
        final PostgreSQLContainer container = container();
        try (Connection connection = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword())) {
            DatabaseCollisions.execute(connection, "DROP SCHEMA IF EXISTS " + String.join(", ", schemas) + " CASCADE");
        }
    }

    /**
     * Drops schemas of one of the shared container's databases with what they hold, as the container's superuser.
     *
     * @param database the database
     * @param schemas  the schemas
     * @throws SQLException if PostgreSQL refuses
     */
    public static void dropSchemasIn(final String database, final String... schemas) throws SQLException {
        final PostgreSQLContainer container = container();
        try (Connection connection = DriverManager.getConnection("jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + database,
                container.getUsername(), container.getPassword())) {
            DatabaseCollisions.execute(connection, "DROP SCHEMA IF EXISTS " + String.join(", ", schemas) + " CASCADE");
        }
    }

    /**
     * A JDBC URL that verifies the shared container's certificate and host name against the test authority, as the
     * gateway does towards PostgreSQL (ADR-161).
     *
     * @return the URL
     */
    public static String verifiedJdbcUrl() {
        final PostgreSQLContainer container = container();
        return "jdbc:postgresql://localhost:" + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/"
                + container.getDatabaseName() + "?sslmode=verify-full&sslrootcert="
                + TestCertificateAuthority.shared().caCertificate();
    }

    /**
     * Lets containers reach ports of the host, after the shared container started: port forwarding changes the reuse
     * hash of a container started after it (ADR-35).
     *
     * @param ports the host's ports
     */
    public static void exposeHostPorts(final int... ports) {
        container();
        Testcontainers.exposeHostPorts(ports);
    }

    /**
     * Writes the shared container's password to a file of the build that only its owner may read, for a secret
     * reference (ADR-137). It writes under a {@link BuildLock} to a temporary file and moves it into place, so a JVM
     * never reads it half written.
     *
     * @return the reference, {@code file:<path>}
     */
    // [impl -> dsn~shared-test-database-container~1]
    public static String passwordReference() {
        return passwordReference(BUILD, container().getPassword());
    }

    static String passwordReference(final Path buildDirectory, final String password) {
        final Path file = buildDirectory.resolve("shared-test-database.password");
        BuildLock.whileHolding(buildDirectory.resolve("shared-test-database-password.lock"), () -> {
            try {
                final Path written = Files.createTempFile(buildDirectory, "shared-test-database", ".password");
                setOwnerOnly(written);
                Files.writeString(written, password);
                Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException exception) {
                throw new UncheckedIOException(exception);
            }
        });
        return "file:" + file;
    }

    private static void setOwnerOnly(final Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (final UnsupportedOperationException _) {
            // a file system without POSIX permissions keeps its defaults
        }
    }

    /**
     * Drops what earlier builds left: every schema but {@code public} and the system's, and every role but the
     * container's own and the system's, with what they own.
     *
     * @param connection a connection of the container's superuser
     * @throws SQLException if a statement fails
     */
    // [impl -> dsn~shared-test-database-container~1]
    static void purge(final Connection connection) throws SQLException {
        final Stream<String> schemas = names(connection, "SELECT nspname FROM pg_namespace WHERE nspname NOT LIKE "
                + "'pg\\_%' AND nspname NOT IN ('public', 'information_schema')").stream()
                .map(schema -> "DROP SCHEMA \"" + schema + "\" CASCADE");
        final Stream<String> roles = names(connection, "SELECT rolname FROM pg_roles WHERE rolname NOT LIKE 'pg\\_%' "
                + "AND rolname <> current_user").stream()
                .flatMap(role -> Stream.of("DROP OWNED BY \"" + role + "\" CASCADE", "DROP ROLE \"" + role + "\""));
        DatabaseCollisions.execute(connection, Stream.concat(schemas, roles).toArray(String[]::new));
    }

    private static List<String> names(final Connection connection, final String query) throws SQLException {
        final List<String> names = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                names.add(rows.getString(1));
            }
        }
        return names;
    }

    private static final class Holder {
        private static final PostgreSQLContainer CONTAINER = start();

        private static byte[] read(final Path file) {
            try {
                return Files.readAllBytes(file);
            } catch (final IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        /**
         * Starts or reuses the container and never closes it: every test JVM of a build, and the next build, reuses this
         * one container (ADR-35). Testcontainers reuse keeps it, and the manage-test-docker skill removes it. The
         * suppressed resource rule was agreed with the maintainer on 2026-12-07.
         *
         * @return the started and purged container
         */
        @SuppressWarnings("java:S2095")
        private static PostgreSQLContainer start() {
            final TestCertificateAuthority authority = TestCertificateAuthority.shared();
            final PostgreSQLContainer container = new PostgreSQLContainer(IMAGE)
                    .withDatabaseName("sgc")
                    .withCopyToContainer(Transferable.of(read(authority.serverCertificate()), 0644), "/certs/server.pem")
                    .withCopyToContainer(Transferable.of(read(authority.serverKey()), 0600), "/certs/server.key")
                    .withCopyToContainer(Transferable.of(PG_HBA, 0644), "/certs/pg_hba.conf")
                    .withCreateContainerCmdModifier(command -> command.withEntrypoint("sh", "-c", ENTRYPOINT))
                    .withCommand("postgres", "-c", "fsync=off", "-c", "ssl=on", "-c",
                            "ssl_cert_file=/certs/server.pem", "-c", "ssl_key_file=/var/lib/postgresql/server.key",
                            "-c", "hba_file=/certs/pg_hba.conf", "-c", "wal_level=logical", "-c",
                            "track_commit_timestamp=on", "-c", "max_replication_slots=10", "-c",
                            "max_slot_wal_keep_size=1GB")
                    .withLabel("net.skycomposer.sgc.shared-test-database", "true")
                    .withNetwork(TestNetwork.shared())
                    .withNetworkAliases(NETWORK_ALIAS)
                    .withReuse(true);
            BuildLock.whileHolding(Path.of(System.getProperty("java.io.tmpdir"), "sgc-shared-test-database.lock"),
                    container::start);
            new OncePerBuildPurge(BUILD).purgeOnce(() -> {
                try (Connection connection = DriverManager.getConnection(container.getJdbcUrl(),
                        container.getUsername(), container.getPassword())) {
                    purge(connection);
                } catch (final SQLException exception) {
                    throw new IllegalStateException("The shared test database cannot be purged.", exception);
                }
            });
            BuildLock.whileHolding(Path.of(System.getProperty("java.io.tmpdir"), "sgc-shared-test-database-dba.lock"),
                    () -> createTheDba(container));
            return container;
        }

        /** Creates the DBA by the user guide's block {@code dba} when a purge or a new container left none. */
        private static void createTheDba(final PostgreSQLContainer container) {
            try (Connection connection = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                    container.getPassword())) {
                if (names(connection, "SELECT rolname FROM pg_roles WHERE rolname = '" + DBA + "'").isEmpty()) {
                    FreshDatabaseSetup.guide().apply(connection, "dba", Map.of("DBA", DBA, "PASSWORD",
                            container.getPassword(), DATABASE_PLACEHOLDER, container.getDatabaseName()));
                }
            } catch (final SQLException exception) {
                throw new IllegalStateException("The shared test database's DBA cannot be created.", exception);
            }
        }
    }
}
