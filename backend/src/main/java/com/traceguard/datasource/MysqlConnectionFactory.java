package com.traceguard.datasource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
public class MysqlConnectionFactory {
    public Connection connect(ConnectionValidationRequest request) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(request), connectionProperties(request));
    }

    String jdbcUrl(ConnectionValidationRequest request) {
        String normalizedHost = request.host().toLowerCase(Locale.ROOT);
        String urlHost = normalizedHost.contains(":") ? "[" + normalizedHost + "]" : normalizedHost;
        return "jdbc:mysql://" + urlHost + ":" + request.port() + "/" + request.database();
    }

    Properties connectionProperties(ConnectionValidationRequest request) {
        Properties properties = new Properties();
        properties.setProperty("user", request.username());
        properties.setProperty("password", request.password());
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "5000");
        properties.setProperty("sslMode", "VERIFY_IDENTITY");
        properties.setProperty("socketFactory", PinnedMysqlSocketFactory.class.getName());
        properties.setProperty("readOnlyPropagatesToServer", "true");
        properties.setProperty("allowPublicKeyRetrieval", "false");
        return properties;
    }
}
