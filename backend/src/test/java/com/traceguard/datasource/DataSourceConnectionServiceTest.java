package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import jakarta.validation.Validation;
import org.springframework.web.server.ResponseStatusException;

class DataSourceConnectionServiceTest {
    private MysqlConnectionFactory factory;
    private DataSourceConnectionService service;
    private ConnectionValidationRequest request;

    @BeforeEach
    void setUp() {
        factory = mock(MysqlConnectionFactory.class);
        service = new DataSourceConnectionService(factory, "localhost,127.0.0.1,mysql");
        request = new ConnectionValidationRequest("mysql", "localhost", 3306, "northwind_clean", "reader", "secret");
    }

    @Test
    void validatesWithReadOnlySelectAndDoesNotReturnCredentials() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(factory.connect(request, "127.0.0.1")).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);

        ConnectionValidationResponse response = service.validate(request);

        assertTrue(response.valid());
        assertFalse(response.toString().contains("secret"));
        verify(connection).setReadOnly(true);
        verify(statement).execute("SELECT 1");
        verify(connection).close();
    }

    @Test
    void rejectsHostOutsideExplicitAllowlistBeforeConnecting() {
        var invalid = new ConnectionValidationRequest("mysql", "example.com", 3306, "db", "reader", "secret");
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.validate(invalid));
        assertEquals(403, error.getStatusCode().value());
        verifyNoInteractions(factory);
    }

    @Test
    void mapsConnectionFailuresWithoutLeakingExceptionText() throws Exception {
        when(factory.connect(request, "127.0.0.1")).thenThrow(new SQLException("password=secret at jdbc:mysql://private", "28000", 1045));
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(400, error.getStatusCode().value());
        assertFalse(error.getReason().contains("secret"));
        assertFalse(error.getReason().contains("jdbc"));
    }

    @Test
    void rejectsUnsupportedEngine() {
        var invalid = new ConnectionValidationRequest("postgres", "localhost", 3306, "db", "reader", "secret");
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.validate(invalid)).getStatusCode().value());
        verifyNoInteractions(factory);
    }

    @Test
    void requestConstraintsRejectInvalidValuesBeforeServiceCall() {
        var validator = Validation.buildDefaultValidatorFactory().getValidator();
        assertFalse(validator.validate(request).size() > 0);
        assertFalse(validator.validate(new ConnectionValidationRequest("oracle", "localhost", 3306, "db", "reader", "p")).isEmpty());
        assertFalse(validator.validate(new ConnectionValidationRequest("mysql", "bad host", 3306, "db", "reader", "p")).isEmpty());
        assertFalse(validator.validate(new ConnectionValidationRequest("mysql", "localhost", 0, "db", "reader", "p")).isEmpty());
        assertFalse(validator.validate(new ConnectionValidationRequest("mysql", "localhost", 3306, "bad/db", "reader", "p")).isEmpty());
        assertFalse(validator.validate(new ConnectionValidationRequest("mysql", "localhost", 3306, "db", "", "p")).isEmpty());
        assertFalse(validator.validate(new ConnectionValidationRequest("mysql", "localhost", 3306, "db", "reader", "p".repeat(257))).isEmpty());
    }

    @Test
    void mapsConnectionTimeoutWithoutLeakingDriverDetails() throws Exception {
        when(factory.connect(request, "127.0.0.1")).thenThrow(new SQLException("socket timeout; password=secret", "08S01", 0));
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.validate(request));
        assertEquals(502, error.getStatusCode().value());
        assertFalse(error.getReason().contains("secret"));
    }
}
