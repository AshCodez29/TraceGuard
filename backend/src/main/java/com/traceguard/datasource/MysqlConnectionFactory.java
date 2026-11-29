package com.traceguard.datasource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import org.springframework.stereotype.Component;

@Component
public class MysqlConnectionFactory {
    public Connection connect(ConnectionValidationRequest request, String resolvedAddress) throws SQLException {
        String jdbcHost = resolvedAddress.contains(":") ? "[" + resolvedAddress + "]" : resolvedAddress;
        String url = "jdbc:mysql://" + jdbcHost + ":" + request.port() + "/" + request.database();
        Properties properties = new Properties();
        properties.setProperty("user", request.username());
        properties.setProperty("password", request.password());
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "5000");
        properties.setProperty("useSSL", "true");
        properties.setProperty("verifyServerCertificate", "true");
        properties.setProperty("hostNameInCertificate", request.host());
        properties.setProperty("readOnlyPropagatesToServer", "true");
        properties.setProperty("allowPublicKeyRetrieval", "false");
        return DriverManager.getConnection(url, properties);
    }
}
