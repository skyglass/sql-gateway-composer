package net.skycomposer.sgc.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

class ConnectionSettingsTest {
    private static ConnectionSettings parse(final String url, final Properties info) throws SQLException {
        return ConnectionSettings.parse(url, info);
    }

    private static Properties properties(final Object... pairs) {
        final Properties properties = new Properties();
        for (int index = 0; index < pairs.length; index += 2) {
            properties.put(pairs[index], pairs[index + 1]);
        }
        return properties;
    }

    @Test
    void readsTheHostsTheDatabaseAndTheDefaults() throws SQLException {
        final ConnectionSettings settings = parse("jdbc:sgc://gw-1:443,gw-2/bank", null);
        assertThat(settings.hosts()).containsExactly(new ConnectionSettings.Address("gw-1", 443),
                new ConnectionSettings.Address("gw-2", ConnectionSettings.DEFAULT_PORT));
        assertThat(settings.first()).hasToString("gw-1:443");
        assertThat(settings.database()).isEqualTo("bank");
        assertThat(settings.provider()).isEqualTo("postgresql");
        assertThat(settings.login()).isEqualTo(ConnectionSettings.Login.PASSWORD);
        assertThat(settings.applicationName()).isEqualTo("sgc-jdbc");
        assertThat(settings.currentSchema()).isEmpty();
        assertThat(settings.readOnly()).isFalse();
        assertThat(settings.defaultRowFetchSize()).isZero();
        assertThat(settings.loginTimeoutSeconds()).isEqualTo(10);
        assertThat(settings.tls().verify()).isTrue();
    }

    @Test
    void readsTheOptionsOfTheUrlAndLetsThePropertiesWin() throws SQLException {
        final ConnectionSettings settings = parse("jdbc:sgc://gw/bank?currentSchema=accounts&ApplicationName=bank%20app"
                + "&readOnly=true&defaultRowFetchSize=50&loginTimeout=3&sslmode=require&sslrootcert=/ca.pem"
                + "&sslfingerprint=AB:CD&user=url-user",
                properties("user", "teller", "password", "secret", "provider", "postgresql"));
        assertThat(settings.currentSchema()).contains("accounts");
        assertThat(settings.applicationName()).isEqualTo("bank app");
        assertThat(settings.readOnly()).isTrue();
        assertThat(settings.defaultRowFetchSize()).isEqualTo(50);
        assertThat(settings.loginTimeoutSeconds()).isEqualTo(3);
        assertThat(settings.tls()).isEqualTo(new ConnectionSettings.TlsSettings(false, java.util.Optional.of("/ca.pem"),
                java.util.Optional.of("AB:CD")));
        assertThat(settings.user()).isEqualTo("teller");
        assertThat(settings).hasToString("ConnectionSettings[hosts=[gw:8765], database=bank, login=PASSWORD, "
                + "user=teller, password=***]");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsTheLagASessionAcceptsAndAcceptsAnyLagWithoutTheOption() throws SQLException {
        assertThat(parse("jdbc:sgc://gw/bank?maxReadLagTransactions=0", null).maxReadLagTransactions())
                .hasValue(0);
        assertThat(parse("jdbc:sgc://gw/bank?maxReadLagTransactions=25", null).maxReadLagTransactions())
                .hasValue(25);
        assertThat(parse("jdbc:sgc://gw/bank", null).maxReadLagTransactions()).isEmpty();
        assertThatThrownBy(() -> parse("jdbc:sgc://gw/bank?maxReadLagTransactions=-1", null))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void keepsTwoFetchesOnTheirWayUnlessTheOptionSaysOtherwise() throws SQLException {
        assertThat(parse("jdbc:sgc://gw/bank", null).fetchesAhead()).isEqualTo(2);
        assertThat(parse("jdbc:sgc://gw/bank?fetchesAhead=0", null).fetchesAhead()).isZero();
        assertThat(parse("jdbc:sgc://gw/bank", properties("fetchesAhead", "4")).fetchesAhead()).isEqualTo(4);
    }

    @Test
    void choosesTheLoginByTheOptionOrByAToken() throws SQLException {
        assertThat(parse("jdbc:sgc://gw/bank?login=client-secret", null).login())
                .isEqualTo(ConnectionSettings.Login.CLIENT_SECRET);
        assertThat(parse("jdbc:sgc://gw/bank?login=token", null).login()).isEqualTo(ConnectionSettings.Login.TOKEN);
        assertThat(parse("jdbc:sgc://gw/bank?login=PASSWORD", null).login())
                .isEqualTo(ConnectionSettings.Login.PASSWORD);
        assertThat(parse("jdbc:sgc://gw/bank", properties("accessToken", "t-1")).login())
                .isEqualTo(ConnectionSettings.Login.TOKEN);
    }

    @Test
    void takesTheTokenFromTheSupplierThePropertyOrThePassword() throws SQLException {
        final Supplier<String> supplier = () -> "supplied";
        assertThat(parse("jdbc:sgc://gw/bank", properties(ConnectionSettings.TOKEN_SUPPLIER, supplier, "accessToken",
                "property")).token()).isEqualTo("supplied");
        assertThat(parse("jdbc:sgc://gw/bank", properties("accessToken", "property")).token()).isEqualTo("property");
        assertThat(parse("jdbc:sgc://gw/bank", properties("refreshToken", "refresh")).token()).isEqualTo("refresh");
        assertThat(parse("jdbc:sgc://gw/bank", properties("refreshToken", "refresh")).login())
                .isEqualTo(ConnectionSettings.Login.TOKEN);
        assertThat(parse("jdbc:sgc://gw/bank?login=token", properties("password", "in-password")).token())
                .isEqualTo("in-password");
        final ConnectionSettings withoutToken = parse("jdbc:sgc://gw/bank?login=token", null);
        assertThatThrownBy(withoutToken::token)
                .isInstanceOf(SQLException.class).hasMessageStartingWith("E-JDBC-3").extracting("SQLState")
                .isEqualTo("28000");
    }

    @Test
    void refusesWhatItCannotRead() {
        for (final String url : List.of("jdbc:other://gw/bank", "jdbc:sgc:gw/bank", "jdbc:sgc://gw:x/bank",
                "jdbc:sgc://gw,/bank", "jdbc:sgc://gw/bank?login=kerberos", "jdbc:sgc://gw/bank?sslmode=disable",
                "jdbc:sgc://gw/bank?fetchesAhead=-1",
                "jdbc:sgc://gw/bank?defaultRowFetchSize=-1", "jdbc:sgc://gw/bank?loginTimeout=soon")) {
            assertThatThrownBy(() -> parse(url, null)).as(url).isInstanceOf(SQLException.class)
                    .hasMessageStartingWith("E-JDBC-2").extracting("SQLState").isEqualTo("08001");
        }
        assertThatThrownBy(() -> parse(null, null)).hasMessageStartingWith("E-JDBC-2");
        assertThatThrownBy(() -> parse("jdbc:sgc://gw/bank", properties(ConnectionSettings.TOKEN_SUPPLIER, 42)))
                .hasMessageStartingWith("E-JDBC-2").hasMessageContaining("java.lang.Integer");
    }

    @Test
    void readsADatabaseLessUrl() throws SQLException {
        assertThat(parse("jdbc:sgc://gw", null).database()).isEmpty();
    }
}
