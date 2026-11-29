package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.net.InetAddress;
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
            sql.execute("SET REFERENTIAL_INTEGRITY FALSE");
            sql.execute("INSERT INTO orders VALUES (1, 1), (2, 999), (3, 999), (4, NULL)");
            sql.execute("INSERT INTO clean_orders VALUES (1, 2)");
            sql.execute("INSERT INTO orders_without_parent VALUES (1, 88), (2, 99)");
            sql.execute("INSERT INTO composite_child VALUES (1, 7, 8)");
        }

        ConnectionFactory fixture = connectionFactory(url);
        SchemaDiscoveryService b1 = new SchemaDiscoveryService(mock(DataSourceConnectionService.class),
                new com.fasterxml.jackson.databind.ObjectMapper());
        OrphanDetectionService service = new OrphanDetectionService(fixture.secure(), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(4, result.relationshipsChecked());
        assertEquals(1, result.relationshipsSkipped());
        assertEquals(2, result.findings().size());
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
        assertEquals("Composite foreign keys are not supported by this rule", result.skippedRelationships().get(0).reason());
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
        when(b1.extract(connection, database)).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship(null, "orders", "customer_id", database, "customers", "id", 1),
                        relationship(null, "orders", "legacy_customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = new OrphanDetectionService(secureConnections(connection), b1);

        OrphanDetectionResponse result = service.detect(request(database));

        assertEquals(0, result.relationshipsChecked());
        assertEquals(2, result.relationshipsSkipped());
        assertTrue(result.findings().isEmpty());
        assertTrue(result.skippedRelationships().stream().allMatch(item ->
                item.reason().equals("Unnamed relationship metadata is ambiguous")));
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
        when(b1.extract(connection, database)).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_safe", "orders`x", "customer`id", database, "customers`y", "id`x", 1))));
        OrphanDetectionService service = new OrphanDetectionService(secureConnections(connection), b1);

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
        when(b1.extract(connection, database)).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_timeout", "orders", "customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = new OrphanDetectionService(secureConnections(connection), b1);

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
        when(statement.executeQuery(anyString())).thenThrow(
                new SQLException("password=secret jdbc:mysql://internal/db", "42000", 1064));
        MysqlConnectionFactory factory = mock(MysqlConnectionFactory.class);
        when(factory.connect(any(ConnectionValidationRequest.class))).thenReturn(connection);
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getLoopbackAddress()};
        DataSourceConnectionService secure = new DataSourceConnectionService(factory, resolver,
                "localhost", "127.0.0.1/32,::1/128", "3306", 10_000);
        SchemaDiscoveryService b1 = mock(SchemaDiscoveryService.class);
        when(b1.extract(connection, database)).thenReturn(new SchemaDiscoveryResponse("mysql", database, 1, List.of(),
                List.of(relationship("fk_failure", "orders", "customer_id", database, "customers", "id", 1))));
        OrphanDetectionService service = new OrphanDetectionService(secure, b1);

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
                    DataSourceConnectionService.ReadOnlyConnectionWork<OrphanDetectionResponse> work = invocation.getArgument(1);
                    try (Connection opened = connection) { return work.apply(opened); }
                });
        return secure;
    }

    private static ConnectionFactory connectionFactory(String url) {
        MysqlConnectionFactory factory = mock(MysqlConnectionFactory.class);
        try {
            when(factory.connect(any(ConnectionValidationRequest.class)))
                    .thenAnswer(invocation -> DriverManager.getConnection(url, "sa", ""));
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getLoopbackAddress()};
        DataSourceConnectionService secure = new DataSourceConnectionService(factory, resolver,
                "localhost", "127.0.0.1/32,::1/128", "3306", 10_000);
        return new ConnectionFactory(secure, factory);
    }

    private record ConnectionFactory(DataSourceConnectionService secure, MysqlConnectionFactory factory) {}

    private static SchemaDiscoveryRequest request(String database) {
        return new SchemaDiscoveryRequest("mysql", "localhost", 3306, database, "reader", "not-returned");
    }

    private static SchemaDiscoveryResponse.RelationshipMetadata relationship(String name, String child,
            String childColumn, String parentDatabase, String parent, String parentColumn, int sequence) {
        return new SchemaDiscoveryResponse.RelationshipMetadata(name, child, parentDatabase, parent,
                List.of(new SchemaDiscoveryResponse.RelationshipColumnMetadata(sequence, childColumn, parentColumn)),
                3, 0, 7);
    }

    private static OrphanDetectionResponse.Finding finding(OrphanDetectionResponse response, String table) {
        return response.findings().stream().filter(item -> item.childTable().equals(table)).findFirst().orElseThrow();
    }
}
