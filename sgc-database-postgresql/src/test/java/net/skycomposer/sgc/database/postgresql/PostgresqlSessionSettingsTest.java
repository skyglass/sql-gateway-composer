package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

import net.skycomposer.sgc.database.spi.SessionSettings;

// [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
class PostgresqlSessionSettingsTest {

    @Test
    void keepsTheSettingsAPinnedWriteNeedsAsPostgresqlReportedThem() throws Exception {
        final Map<String, String> reported = new HashMap<>(Map.of("TimeZone", "Europe/Berlin", "DateStyle",
                "ISO, DMY", "server_version", "18.1", "application_name", "sgc-gateway"));
        assertThat(PostgresqlDatabaseProvider.settings(connection(reported))).isEqualTo(SessionSettings.of(Map.of(
                "TimeZone", "Europe/Berlin", "DateStyle", "ISO, DMY")));
    }

    private static Connection connection(final Map<String, String> reported) {
        final PGConnection driver = (PGConnection) Proxy.newProxyInstance(PGConnection.class.getClassLoader(),
                new Class<?>[] {PGConnection.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("getParameterStatuses")) {
                        return reported;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("unwrap")) {
                        return driver;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
