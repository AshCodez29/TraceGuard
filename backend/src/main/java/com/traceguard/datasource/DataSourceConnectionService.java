package com.traceguard.datasource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DataSourceConnectionService {
    private final MysqlConnectionFactory connectionFactory;
    private final Set<String> allowedHosts;

    public DataSourceConnectionService(MysqlConnectionFactory connectionFactory,
            @Value("${traceguard.allowed-target-hosts:}") String configuredHosts) {
        this.connectionFactory = connectionFactory;
        this.allowedHosts = Arrays.stream(configuredHosts.split(","))
                .map(String::trim).filter(host -> !host.isEmpty()).map(String::toLowerCase).collect(Collectors.toUnmodifiableSet());
    }

    public ConnectionValidationResponse validate(ConnectionValidationRequest request) {
        if (!"mysql".equalsIgnoreCase(request.engine())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported database engine");
        }
        String resolvedAddress = enforceHostPolicy(request.host());
        try (Connection connection = connectionFactory.connect(request, resolvedAddress)) {
            connection.setReadOnly(true);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(5);
                statement.execute("SELECT 1");
            }
            return new ConnectionValidationResponse(true, "mysql", request.host(), request.database(), "Connection successful");
        } catch (SQLException exception) {
            throw safeDatabaseError(exception);
        }
    }

    private String enforceHostPolicy(String host) {
        String normalized = host.toLowerCase();
        if (!allowedHosts.contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target host is not allowed");
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) throw new UnknownHostException();
            // An exact allowlist entry authorizes private targets. Pin the connection to one
            // resolved address so a DNS answer change cannot redirect the JDBC connection.
            for (InetAddress address : addresses) {
                if (address.isAnyLocalAddress() || address.isMulticastAddress()) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target host is not allowed");
                }
            }
            return addresses[0].getHostAddress();
        } catch (UnknownHostException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target host could not be resolved");
        }
    }

    private ResponseStatusException safeDatabaseError(SQLException exception) {
        String state = exception.getSQLState();
        int code = exception.getErrorCode();
        if (state != null && state.startsWith("28"))
            return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Database authentication failed");
        if (code == 1049) return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Database was not found");
        if ("08001".equals(state) || "08S01".equals(state) || "HYT00".equals(state) || "HY000".equals(state))
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not connect to the target database");
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Target database validation failed");
    }
}
