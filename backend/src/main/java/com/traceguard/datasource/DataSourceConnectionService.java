package com.traceguard.datasource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DataSourceConnectionService {
    private final MysqlConnectionFactory connectionFactory;
    private final TargetAddressResolver resolver;
    private final Set<String> allowedHosts;
    private final Set<TargetNetwork> allowedNetworks;
    private final Set<Integer> allowedPorts;
    private final long validationTimeoutMs;

    public DataSourceConnectionService(MysqlConnectionFactory connectionFactory, TargetAddressResolver resolver,
            @Value("${traceguard.allowed-target-hosts:}") String configuredHosts,
            @Value("${traceguard.allowed-target-cidrs:}") String configuredCidrs,
            @Value("${traceguard.allowed-target-ports:}") String configuredPorts,
            @Value("${traceguard.validation-timeout-ms:12000}") long validationTimeoutMs) {
        this.connectionFactory = connectionFactory;
        this.resolver = resolver;
        this.allowedHosts = Arrays.stream(configuredHosts.split(","))
                .map(String::trim).filter(host -> !host.isEmpty()).map(host -> host.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        this.allowedNetworks = Arrays.stream(configuredCidrs.split(","))
                .map(String::trim).filter(cidr -> !cidr.isEmpty()).map(TargetNetwork::parse).collect(Collectors.toUnmodifiableSet());
        this.allowedPorts = Arrays.stream(configuredPorts.split(","))
                .map(String::trim).filter(port -> !port.isEmpty()).map(DataSourceConnectionService::parsePort).collect(Collectors.toUnmodifiableSet());
        if (validationTimeoutMs < 1 || validationTimeoutMs > 60000) throw new IllegalArgumentException("Validation timeout must be between 1 and 60000 ms");
        this.validationTimeoutMs = validationTimeoutMs;
    }

    private static Integer parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535) throw new IllegalArgumentException();
            return port;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid allowed-target-ports configuration");
        }
    }

    public ConnectionValidationResponse validate(ConnectionValidationRequest request) {
        return withReadOnlyConnection(request, connection -> {
            validateConnection(request, connection, false);
            return success(request);
        });
    }

    public ConnectionValidationResponse validateReadOnly(ConnectionValidationRequest request) {
        return withReadOnlyConnection(request, connection -> {
            validateConnection(request, connection, true);
            return success(request);
        });
    }

    private static ConnectionValidationResponse success(ConnectionValidationRequest request) {
        return new ConnectionValidationResponse(true, "mysql", request.host(), request.database(), "Connection successful");
    }

    private void validateConnection(ConnectionValidationRequest request, Connection connection,
            boolean requireReadOnlyAccount) throws SQLException {
        if (requireReadOnlyAccount) assertReadOnlyTarget(connection);
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            statement.execute("SELECT 1");
        }
    }

    void assertReadOnlyTarget(Connection connection) throws SQLException {
        boolean hasSelect = false;
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            try (ResultSet grants = statement.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
                while (grants.next()) {
                    String grant = grants.getString(1);
                    if (grant == null) continue;
                    grant = grant.trim().toUpperCase(Locale.ROOT);
                    if (grant.matches("GRANT (USAGE|SELECT(, SELECT)*) ON .*")) {
                        if (grant.startsWith("GRANT SELECT")) hasSelect = true;
                    } else if (grant.startsWith("GRANT ")) {
                        throw new SQLException("Target account has non-read-only grants");
                    }
                }
            }
        }
        if (!hasSelect) throw new SQLException("Target account does not have a read-only SELECT grant");
    }

    <T> T withReadOnlyConnection(ConnectionValidationRequest request, ReadOnlyConnectionWork<T> work) {
        long startedAt = System.nanoTime();
        if (!"mysql".equalsIgnoreCase(request.engine())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported database engine");
        }
        String host = request.host().toLowerCase(Locale.ROOT);
        if (allowedHosts.isEmpty() || !allowedHosts.contains(host)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target host is not allowed");
        }
        if (allowedNetworks.isEmpty() || !allowedPorts.contains(request.port())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target destination is not allowed");
        }
        InetAddress[] addresses;
        try {
            long dnsRemainingMs = validationTimeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (dnsRemainingMs <= 0) throw new TimeoutException("Validation deadline expired");
            addresses = resolver.resolve(request.host(), dnsRemainingMs);
        } catch (TimeoutException timeout) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Target hostname resolution timed out");
        } catch (UnknownHostException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target host could not be resolved");
        }
        if (addresses == null || addresses.length == 0 || Arrays.stream(addresses).anyMatch(address ->
                address.isAnyLocalAddress() || address.isMulticastAddress()
                        || allowedNetworks.stream().noneMatch(network -> network.contains(address)))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target destination is not allowed");
        }

        InetAddress pinnedAddress = addresses[0];
        long remainingMs = validationTimeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        if (remainingMs <= 0) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Target validation timed out");
        PinnedAddressContext attempt = PinnedAddressContext.install(host, request.port(), pinnedAddress, remainingMs);
        try (attempt;
                Connection connection = connectionFactory.connect(request)) {
            connection.setReadOnly(true);
            T result = work.apply(connection);
            if (attempt.timedOut()) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Target validation timed out");
            return result;
        } catch (SQLException exception) {
            if (attempt.timedOut()) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Target validation timed out");
            throw safeDatabaseError(exception);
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

    @FunctionalInterface
    interface ReadOnlyConnectionWork<T> {
        T apply(Connection connection) throws SQLException;
    }
}
