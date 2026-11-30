package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLTimeoutException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class OrphanDetectionServiceTest {
    private static final AtomicInteger DATABASE_IDS = new AtomicInteger();

    @Test
    void detectsRealOrphanRecordsAndLeavesTargetDataUnchanged() throws Exception {
        String url = "jdbc:h2:mem:orphan_c1_" + DATABASE_IDS.incrementAndGet()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        String database;
        try (Connection setup = DriverManager.getConnection(url, "sa", ""); Statement sql = setup.createStatement()) {
            database = setup.getCatalog();
            sql.execute("CREATE TABLE customers (id INT PRIMARY KEY)");
            sql.execute("INSERT INTO customers VALUES (1), (2)");
            sql.execute("CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT, CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES customers(id))");
            sql.execute("CREATE TABLE clean_orders (id INT PRIMARY KEY, customer_id INT, CONSTRAINT fk_clean_orders_customer FOREIGN KEY (customer_id) REFERENCES customers(id))");
            sql.execute("CREATE TABLE empty_orders (id INT PRIMARY KEY, customer_id INT, CONSTRAINT fk_empty_orders_customer FOREIGN KEY (customer_id) REFERENCES customers(id))");
            sql.execute("CREATE TABLE empty_customers (id INT PRIMARY KEY)");
            sql.execute("CREATE TABLE orders_without_parent (id INT PRIMARY KEY, customer_id INT, CONSTRAINT fk_no_parent FOREIGN KEY (customer_id) REFERENCES empty_customers(id))");
            sql.execute("CREATE TABLE composite_parent (first_id INT, second_id INT, PRIMARY KEY(first_id, second_id))");
            sql.execute("CREATE TABLE composite_child (id INT PRIMARY KEY, first_id INT, second_id INT, CONSTRAINT fk_composite FOREIGN KEY (first_id, second_id) REFERENCES composite_parent(first_id, second_id))");
            sql.execute("CREATE TABLE triple_parent (a INT, b INT, c INT, PRIMARY KEY(a, b, c))");
            sql.execute("CREATE TABLE triple_child (id INT PRIMARY KEY, x INT, y INT, z INT, CONSTRAINT fk_triple FOREIGN KEY (x, y, z) REFERENCES triple_parent(a, b, c))");
            sql.execute("SET REFERENTIAL_INTEGRITY FALSE");
            sql.execute("INSERT INTO orders VALUES (1, 1), (2, 999), (3, 999), (4, NULL)");
            sql.execute("INSERT INTO clean_orders VALUES (1, 2)");
            sql.execute("INSERT INTO orders_without_parent VALUES (1, 88), (2, 99)");
            sql.execute("INSERT INTO composite_parent VALUES (1, 10), (2, 20)");
            sql.execute("INSERT INTO composite_child VALUES (1, 1, 10), (2, 1, 20), (3, 2, NULL), (4, 2, 20)");
            sql.execute("INSERT INTO triple_parent VALUES (1, 10, 100)");
            sql.execute("INSERT INTO triple_child VALUES (1, 1, 10, 100), (2, 1, 10, 101), (3, NULL, 10, 100)");
        }

        ConnectionFactory fixture = connectionFactory(url);
        SchemaDiscoveryService b1 = new SchemaDiscoveryService(mock(DataSourceConnectionService.class),
                new com.fasterxml.jackson.databind.ObjectMapper());
        OrphanDetectionService service = service(fixture.secure(), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(6, result.relationshipsChecked());
        assertEquals(0, result.relationshipsSkipped());
        assertEquals(4, result.findings().size());
        OrphanDetectionResponse.Finding ordersFinding = finding(result, "orders");
        assertEquals("customer_id", ordersFinding.childColumn());
        assertEquals("customers", ordersFinding.parentTable());
        assertEquals("id", ordersFinding.parentColumn());
        assertEquals(2, ordersFinding.orphanCount());
        assertEquals(List.of("999"), ordersFinding.sampleValues());
        OrphanDetectionResponse.Finding emptyParentFinding = finding(result, "orders_without_parent");
        assertEquals(2, emptyParentFinding.orphanCount());
        assertTrue(result.findings().stream().noneMatch(finding -> finding.childTable().equals("clean_orders")
                || finding.childTable().equals("empty_orders")));
        OrphanDetectionResponse.Finding composite = finding(result, "composite_child");
        assertEquals(1, composite.orphanCount());
        assertEquals(List.of("first_id", "second_id"), composite.columnMappings().stream()
                .map(OrphanDetectionResponse.ColumnMapping::childColumn).toList());
        assertEquals(List.of(List.of("1", "20")), composite.sampleTuples());
        OrphanDetectionResponse.Finding triple = finding(result, "triple_child");
        assertEquals(1, triple.orphanCount());
        assertEquals(List.of(1, 2, 3), triple.columnMappings().stream()
                .map(OrphanDetectionResponse.ColumnMapping::ordinalPosition).toList());
        assertEquals(List.of(List.of("1", "10", "101")), triple.sampleTuples());
        try (Connection verify = DriverManager.getConnection(url, "sa", ""); Statement sql = verify.createStatement();
                ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM orders")) {
            assertTrue(rows.next());
            assertEquals(4, rows.getInt(1));
        }
    }

    @Test
    void skipsAmbiguousUnnamedRelationshipsWithoutIssuingQueries() throws Exception {
        Connection connection = mock(Connection.class);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        String database = "sales";
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship(null, "orders", "customer_id", database, "customers", "id", 1),
                        relationship(null, "orders", "legacy_customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(0, result.relationshipsChecked());
        assertEquals(2, result.relationshipsSkipped());
        assertTrue(result.findings().isEmpty());
        assertTrue(result.skippedRelationships().stream().allMatch(item ->
                item.reason().equals("Unnamed relationship metadata is ambiguous")));
        verify(connection, never()).createStatement();
    }

    @Test
    void executesExactlyTwoHundredEligibleRelationshipsAndSkipsOverflow() throws Exception {
        assertRelationshipBoundary(200, 200, 0);
        assertRelationshipBoundary(201, 200, 1);
    }

    @Test
    void ineligibleRelationshipsDoNotConsumeTheExecutionLimit() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(count);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(0L);
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = new java.util.ArrayList<>();
        relationships.add(relationship("fk_bad", "aaa_invalid", "bad_id", database, "parent", "id", 2));
        for (int i = 0; i < 200; i++) {
            relationships.add(relationship("fk_" + i, "child_" + i, "parent_id", database, "parent", "id", 1));
        }
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1,
                List.of(), relationships));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(200, result.relationshipsChecked());
        assertEquals(1, result.relationshipsSkipped());
        verify(statement, times(200)).executeQuery(startsWith("SELECT COUNT(*)"));
    }

    @Test
    void capsSkippedRelationshipDetailsAtOneHundred() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = new java.util.ArrayList<>();
        for (int i = 0; i < 101; i++) {
            relationships.add(relationship("fk_" + i, "child_" + i, "parent_id", database, "parent", "id", 2));
        }
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1,
                List.of(), relationships));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(101, result.relationshipsSkipped());
        assertEquals(100, result.skippedRelationships().size());
        verify(connection, never()).createStatement();
    }

    @Test
    void configuresAndCommitsARepeatableReadTransaction() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 0,
                List.of(), List.of()));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        service.detect(request(database));

        verify(connection).setAutoCommit(false);
        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void boundsAndOrdersEvidenceTuplesEvenIfDriverReturnsMoreThanFiveRows() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        ResultSet evidence = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(startsWith("SELECT COUNT(*)"))).thenReturn(count);
        when(statement.executeQuery(startsWith("SELECT DISTINCT"))).thenReturn(evidence);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(9L);
        when(evidence.next()).thenReturn(true, true, true, true, true, true, false);
        AtomicInteger evidenceIndex = new AtomicInteger();
        List<String> evidenceValues = List.of("a".repeat(300), "b", "c", "d", "e", "f");
        when(evidence.getCharacterStream(1)).thenAnswer(ignored -> new StringReader(evidenceValues.get(evidenceIndex.getAndIncrement())));
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_evidence", "orders", "customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(9, result.findings().get(0).orphanCount());
        assertEquals(List.of("a".repeat(256), "b", "c", "d", "e"), result.findings().get(0).sampleValues());
        assertTrue(result.findings().get(0).sampleValues().stream().allMatch(value -> value.length() <= 256));
        verify(statement).executeQuery(contains("ORDER BY c.`customer_id` LIMIT 5"));
        verify(statement, times(3)).setQueryTimeout(5);
    }

    @Test
    void supportsOrderedUnnamedCompositeRelationshipAndKeepsDistinctParentsSeparate() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(count);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(0L);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        var unnamedComposite = new SchemaDiscoveryResponse.RelationshipMetadata(null, "orders", database, "parents_a",
                List.of(new SchemaDiscoveryResponse.RelationshipColumnMetadata(2, "second_id", "right_id"),
                        new SchemaDiscoveryResponse.RelationshipColumnMetadata(1, "first_id", "left_id")), 3, 0, 7);
        var otherParent = relationship(null, "orders", "legacy_id", database, "parents_b", "id", 1);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1,
                List.of(), List.of(unnamedComposite, otherParent)));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(2, result.relationshipsChecked());
        assertEquals(0, result.relationshipsSkipped());
        verify(statement).executeQuery(contains("p.`left_id` = c.`first_id` AND p.`right_id` = c.`second_id`"));
    }

    @Test
    void skipsDuplicateGappedAndIncompleteCompositeSequenceMetadata() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        var duplicate = composite("fk_duplicate", database, 1, 1);
        var gap = composite("fk_gap", database, 1, 3);
        var incomplete = new SchemaDiscoveryResponse.RelationshipMetadata("fk_incomplete", "orders", database,
                "parents", List.of(new SchemaDiscoveryResponse.RelationshipColumnMetadata(1, "a", "x"),
                        new SchemaDiscoveryResponse.RelationshipColumnMetadata(2, null, "y")), 3, 0, 7);
        var missingRow = new SchemaDiscoveryResponse.RelationshipMetadata("fk_missing", "orders", database,
                "parents", java.util.Arrays.asList(new SchemaDiscoveryResponse.RelationshipColumnMetadata(1, "a", "x"), null),
                3, 0, 7);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1,
                List.of(), List.of(duplicate, gap, incomplete, missingRow)));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(0, result.relationshipsChecked());
        assertEquals(4, result.relationshipsSkipped());
        assertTrue(result.skippedRelationships().stream().allMatch(item -> item.reason() != null));
        verify(connection, never()).createStatement();
    }

    @Test
    void quotesMetadataIdentifiersAndSetsQueryTimeout() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(count);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(0L);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_safe", "orders`x", "customer`id", database, "customers`y", "id`x", 1))));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(1, result.relationshipsChecked());
        assertTrue(result.findings().isEmpty());
        verify(statement).setQueryTimeout(5);
        verify(statement).executeQuery("SELECT COUNT(*) FROM `orders``x` c WHERE c.`customer``id` IS NOT NULL AND NOT EXISTS (SELECT 1 FROM `customers``y` p WHERE p.`id``x` = c.`customer``id`)");
        verify(statement, never()).execute(anyString());
    }

    @Test
    void mapsQueryTimeoutToGatewayTimeout() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenThrow(new SQLTimeoutException("sensitive driver detail", "HYT00"));
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_timeout", "orders", "customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = service(secureConnections(connection), b1);

        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> service.detect(request(database)));

        assertEquals(HttpStatus.GATEWAY_TIMEOUT, failure.getStatusCode());
        assertEquals("Orphan detection query timed out", failure.getReason());
        assertFalse(failure.getReason().contains("sensitive"));
        verify(statement).setQueryTimeout(5);
    }

    @Test
    void sanitizesUnexpectedTargetQueryFailuresThroughPhaseAConnectionService() throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        var transactionMetadata = mock(java.sql.DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(transactionMetadata);
        when(transactionMetadata.supportsTransactions()).thenReturn(true);
        when(transactionMetadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)).thenReturn(true);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
        ResultSet grants = readOnlyGrants();
        when(statement.executeQuery("SHOW GRANTS FOR CURRENT_USER()")).thenReturn(grants);
        when(statement.executeQuery(startsWith("SELECT COUNT(*)"))).thenThrow(
                new SQLException("password=secret jdbc:mysql://internal/db", "42000", 1064));
        MysqlConnectionFactory factory = mock(MysqlConnectionFactory.class);
        when(factory.connect(any(ConnectionValidationRequest.class))).thenReturn(connection);
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getLoopbackAddress()};
        DataSourceConnectionService secure = new DataSourceConnectionService(factory, resolver,
                "localhost", "127.0.0.1/32,::1/128", "3306", 10_000);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_failure", "orders", "customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = service(secure, b1);

        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> service.detect(request(database)));

        assertEquals(HttpStatus.BAD_GATEWAY, failure.getStatusCode());
        assertEquals("Target database validation failed", failure.getReason());
        assertFalse(failure.getReason().contains("secret"));
        assertFalse(failure.getReason().contains("jdbc:mysql"));
        verify(connection).setReadOnly(true);
        verify(connection).close();
    }

    private static DataSourceConnectionService secureConnections(Connection connection) throws Exception {
        DataSourceConnectionService secure = mock(DataSourceConnectionService.class);
        when(secure.withReadOnlyConnection(any(ConnectionValidationRequest.class),
                any(DataSourceConnectionService.ReadOnlyConnectionWork.class))).thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    DataSourceConnectionService.ReadOnlyConnectionWork<Object> work = invocation.getArgument(1);
                    try (Connection opened = connection) { return work.apply(opened); }
                });
        var metadata = mock(java.sql.DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.supportsTransactions()).thenReturn(true);
        when(metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)).thenReturn(true);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
        return secure;
    }

    private static OrphanDetectionService service(DataSourceConnectionService connections, SchemaDiscoveryService discovery) {
        ObjectMapper objectMapper = new ObjectMapper();
        return new OrphanDetectionService(new DetectionCoordinator(connections, objectMapper), discovery, objectMapper);
    }

    private static ConnectionFactory connectionFactory(String url) {
        MysqlConnectionFactory factory = mock(MysqlConnectionFactory.class);
        try {
            when(factory.connect(any(ConnectionValidationRequest.class)))
                    .thenAnswer(invocation -> readOnlyGrantConnection(DriverManager.getConnection(url, "sa", "")));
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getLoopbackAddress()};
        DataSourceConnectionService secure = new DataSourceConnectionService(factory, resolver,
                "localhost", "127.0.0.1/32,::1/128", "3306", 10_000);
        return new ConnectionFactory(secure, factory);
    }

    private record ConnectionFactory(DataSourceConnectionService secure, MysqlConnectionFactory factory) {}

    private static ResultSet readOnlyGrants() throws Exception {
        ResultSet grants = mock(ResultSet.class);
        when(grants.next()).thenReturn(true, true, false);
        when(grants.getString(1)).thenReturn("GRANT USAGE ON *.* TO 'reader'@'%'",
                "GRANT SELECT ON `sales`.* TO 'reader'@'%'");
        return grants;
    }

    private static Connection readOnlyGrantConnection(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("createStatement") && (arguments == null || arguments.length == 0)) {
                        Statement statement = (Statement) invoke(delegate, method, arguments);
                        return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
                                (statementProxy, statementMethod, statementArguments) -> {
                                    if (statementMethod.getName().equals("executeQuery") && statementArguments != null
                                            && "SHOW GRANTS FOR CURRENT_USER()".equals(statementArguments[0])) {
                                        return readOnlyGrants();
                                    }
                                    return invoke(statement, statementMethod, statementArguments);
                                });
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    private static Object invoke(Object receiver, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(receiver, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static SchemaDiscoveryRequest request(String database) {
        return new SchemaDiscoveryRequest("mysql", "localhost", 3306, database, "reader", "not-returned");
    }

    private static SchemaDiscoveryResponse.RelationshipMetadata relationship(String name, String child,
            String childColumn, String parentDatabase, String parent, String parentColumn, int sequence) {
        return new SchemaDiscoveryResponse.RelationshipMetadata(name, child, parentDatabase, parent,
                List.of(new SchemaDiscoveryResponse.RelationshipColumnMetadata(sequence, childColumn, parentColumn)),
                3, 0, 7);
    }

    private static SchemaDiscoveryResponse.RelationshipMetadata composite(String name, String database,
            int firstSequence, int secondSequence) {
        return new SchemaDiscoveryResponse.RelationshipMetadata(name, "orders", database, "parents",
                List.of(new SchemaDiscoveryResponse.RelationshipColumnMetadata(firstSequence, "a", "x"),
                        new SchemaDiscoveryResponse.RelationshipColumnMetadata(secondSequence, "b", "y")), 3, 0, 7);
    }

    private static void assertRelationshipBoundary(int metadataRelationships, int expectedChecked, int expectedSkipped)
            throws Exception {
        String database = "sales";
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet count = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(count);
        when(count.next()).thenReturn(true);
        when(count.getLong(1)).thenReturn(0L);
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = new java.util.ArrayList<>();
        for (int i = 0; i < metadataRelationships; i++) {
            relationships.add(relationship("fk_" + i, "child_" + i, "parent_id", database, "parent", "id", 1));
        }
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(any(Connection.class), eq(database))).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1,
                List.of(), relationships));
        OrphanDetectionService service = service(secureConnections(connection), b1);
        OrphanDetectionResponse result = service.detect(request(database));
        assertEquals(expectedChecked, result.relationshipsChecked());
        assertEquals(expectedSkipped, result.relationshipsSkipped());
        verify(statement, times(expectedChecked)).executeQuery(startsWith("SELECT COUNT(*)"));
    }

    private static OrphanDetectionResponse.Finding finding(OrphanDetectionResponse response, String table) {
        return response.findings().stream().filter(item -> item.childTable().equals(table)).findFirst().orElseThrow();
    }
}
