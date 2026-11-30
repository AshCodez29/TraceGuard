package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DetectionCoordinatorTest {
    @Test
    void runsDetectorsSequentiallyOnOneConnectionAndCommitsOnceAfterAllSucceed() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_READ_COMMITTED);
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());
        List<String> order = new ArrayList<>();
        AtomicReference<DetectionExecutionContext> firstContext = new AtomicReference<>();

        DetectionRunResult result = coordinator.execute(request(), List.of(
                detector("first", (context, request) -> {
                    firstContext.set(context);
                    order.add("first");
                    verify(fixture.connection(), never()).commit();
                    return "one";
                }),
                detector("second", (context, request) -> {
                    assertSame(firstContext.get(), context);
                    order.add("second");
                    verify(fixture.connection(), never()).commit();
                    return "two";
                })));

        assertEquals(List.of("first", "second"), order);
        assertEquals(Map.of("first", "one", "second", "two"), result.detectorResults());
        verify(fixture.factory()).connect(any(ConnectionValidationRequest.class));
        var lifecycle = inOrder(fixture.connection());
        lifecycle.verify(fixture.connection()).setReadOnly(true);
        lifecycle.verify(fixture.connection()).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        lifecycle.verify(fixture.connection()).setAutoCommit(false);
        lifecycle.verify(fixture.connection()).commit();
        lifecycle.verify(fixture.connection()).close();
        verify(fixture.connection(), never()).rollback();
        verify(fixture.connection()).close();
    }

    @Test
    void refusesToRunDetectorsWhenRepeatableReadIsUnavailable() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_READ_COMMITTED);
        when(fixture.connection().getMetaData().supportsTransactionIsolationLevel(
                Connection.TRANSACTION_REPEATABLE_READ)).thenReturn(false);
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());
        AtomicReference<Boolean> ran = new AtomicReference<>(false);

        assertThrows(ResponseStatusException.class, () -> coordinator.execute(request(), List.of(
                detector("must-not-run", (context, request) -> { ran.set(true); return "unexpected"; }))));

        assertEquals(false, ran.get());
        verify(fixture.connection(), never()).setAutoCommit(false);
        verify(fixture.connection(), never()).commit();
        verify(fixture.connection()).close();
    }

    @Test
    void refusesTargetsWithWriteGrantsBeforeRunningDetectors() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_REPEATABLE_READ);
        when(fixture.grants().getString(1)).thenReturn("GRANT SELECT, INSERT ON `sales`.* TO 'reader'@'%'");
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());
        AtomicReference<Boolean> ran = new AtomicReference<>(false);

        assertThrows(ResponseStatusException.class, () -> coordinator.execute(request(), List.of(
                detector("must-not-run", (context, database) -> { ran.set(true); return "unexpected"; }))));

        assertEquals(false, ran.get());
        verify(fixture.connection(), never()).setAutoCommit(false);
        verify(fixture.connection(), never()).commit();
        verify(fixture.connection()).close();
    }

    @Test
    void combinedResultsRemainWithinExistingTwoMegabyteResponseBound() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_REPEATABLE_READ);
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());

        assertThrows(ResponseStatusException.class, () -> coordinator.execute(request(), List.of(
                detector("first", (context, database) -> "a".repeat(1_100_000)),
                detector("second", (context, database) -> "b".repeat(1_000_000)))));

        verify(fixture.connection()).rollback();
        verify(fixture.connection(), never()).commit();
        verify(fixture.connection()).close();
    }

    @Test
    void detectorSqlFailureRollsBackAndClosesWithoutCommitting() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_REPEATABLE_READ);
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());

        AtomicReference<Boolean> firstRan = new AtomicReference<>(false);
        assertThrows(ResponseStatusException.class, () -> coordinator.execute(request(), List.of(
                detector("first", (context, request) -> { firstRan.set(true); return "ok"; }),
                detector("broken", (context, request) -> { throw new SQLException("private target detail"); }))));

        assertEquals(true, firstRan.get());
        verify(fixture.connection()).rollback();
        verify(fixture.connection(), never()).commit();
        verify(fixture.connection()).close();
    }

    @Test
    void detectorRuntimeFailureRollsBackAndClosesWithoutCommitting() throws Exception {
        var fixture = fixture(Connection.TRANSACTION_REPEATABLE_READ);
        DetectionCoordinator coordinator = new DetectionCoordinator(fixture.secureConnections(), new ObjectMapper());

        assertThrows(IllegalStateException.class, () -> coordinator.execute(request(), List.of(
                detector("broken", (context, request) -> { throw new IllegalStateException("detector failed"); }))));

        verify(fixture.connection()).rollback();
        verify(fixture.connection(), never()).commit();
        verify(fixture.connection()).close();
    }

    @Test
    void queryCapabilityAppliesTimeoutAndClosesStatementAndResultSet() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenReturn(rows);
        when(rows.next()).thenReturn(true);

        boolean found = new DetectionExecutionContext(connection).query("SELECT 1", 3, DetectionExecutionContext.ResultCursor::next);

        assertTrue(found);
        verify(statement).setQueryTimeout(3);
        verify(rows).close();
        verify(statement).close();
        when(statement.executeQuery("SELECT `a;for update`")).thenReturn(rows);
        assertTrue(new DetectionExecutionContext(connection).query("SELECT `a;for update`", 3,
                DetectionExecutionContext.ResultCursor::next));
        assertThrows(IllegalArgumentException.class,
                () -> new DetectionExecutionContext(connection).query("DELETE FROM t", 1,
                        DetectionExecutionContext.ResultCursor::next));
        assertThrows(IllegalArgumentException.class,
                () -> new DetectionExecutionContext(connection).query("SELECT 1", 0, DetectionExecutionContext.ResultCursor::next));
        assertThrows(IllegalArgumentException.class,
                () -> new DetectionExecutionContext(connection).query("SELECT * INTO OUTFILE '/tmp/x' FROM t", 1,
                        DetectionExecutionContext.ResultCursor::next));
        assertThrows(IllegalArgumentException.class,
                () -> new DetectionExecutionContext(connection).query("SELECT * FROM t FOR UPDATE", 1,
                        DetectionExecutionContext.ResultCursor::next));
    }

    private static Fixture fixture(int isolation) throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement grantStatement = mock(Statement.class);
        ResultSet grants = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.supportsTransactions()).thenReturn(true);
        when(metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)).thenReturn(true);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(isolation);
        when(connection.createStatement()).thenReturn(grantStatement);
        when(grantStatement.executeQuery("SHOW GRANTS FOR CURRENT_USER()")).thenReturn(grants);
        when(grants.next()).thenReturn(true, true, false);
        when(grants.getString(1)).thenReturn("GRANT USAGE ON *.* TO 'reader'@'%'",
                "GRANT SELECT ON `sales`.* TO 'reader'@'%'");
        MysqlConnectionFactory factory = mock(MysqlConnectionFactory.class);
        when(factory.connect(any(ConnectionValidationRequest.class))).thenReturn(connection);
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})};
        DataSourceConnectionService secure = new DataSourceConnectionService(factory, resolver,
                "db.test", "127.0.0.0/8", "3306", 10_000);
        return new Fixture(secure, factory, connection, grants);
    }

    private static SchemaDiscoveryRequest request() {
        return new SchemaDiscoveryRequest("mysql", "db.test", 3306, "sales", "reader", "secret");
    }

    private static ConnectionScopedDetector<String> detector(String name, DetectorWork<String> work) {
        return new ConnectionScopedDetector<>() {
            @Override public String name() { return name; }
            @Override public String detect(DetectionExecutionContext context, String database) throws SQLException {
                return work.run(context, database);
            }
        };
    }

    @FunctionalInterface
    private interface DetectorWork<T> {
        T run(DetectionExecutionContext context, String database) throws SQLException;
    }

    private record Fixture(DataSourceConnectionService secureConnections, MysqlConnectionFactory factory,
            Connection connection, ResultSet grants) {}
}
