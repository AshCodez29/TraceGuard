package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ScanDetectionServiceTest {
    private static final AtomicInteger IDS = new AtomicInteger();
    private JdbcDataSource target;
    private MysqlConnectionFactory factory;
    private List<Connection> opened;
    private ScanDetectionService service;
    private String database;

    @BeforeEach
    void setUp() throws Exception {
        target = new JdbcDataSource();
        database = "detector_sales_" + IDS.incrementAndGet();
        target.setURL("jdbc:h2:mem:" + database + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = target.getConnection(); Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE customers(id INT PRIMARY KEY)");
            sql.execute("CREATE TABLE parents(id INT PRIMARY KEY)");
            sql.execute("CREATE TABLE orders(order_id INT PRIMARY KEY, customer_id INT, required_value VARCHAR(80), "
                    + "natural_a VARCHAR(40), natural_b VARCHAR(40), parent_id INT, "
                    + "CONSTRAINT fk_orders_customer FOREIGN KEY(customer_id) REFERENCES customers(id))");
            sql.execute("INSERT INTO customers VALUES(1)");
            sql.execute("INSERT INTO parents VALUES(7)");
            sql.execute("SET REFERENTIAL_INTEGRITY FALSE");
            sql.execute("INSERT INTO orders VALUES(1,1,'present','a','b',7)");
            sql.execute("INSERT INTO orders VALUES(2,999,NULL,'a','b',999)");
            sql.execute("INSERT INTO orders VALUES(3,999,'present','a','c',NULL)");
            sql.execute("INSERT INTO orders VALUES(4,NULL,NULL,'d','e',NULL)");
            sql.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
        opened = new CopyOnWriteArrayList<>();
        factory = mock(MysqlConnectionFactory.class);
        when(factory.connect(any(ConnectionValidationRequest.class))).thenAnswer(ignored -> {
            Connection connection = spy(target.getConnection());
            doAnswer(connectionInvocation -> {
                Statement statement = spy((Statement) connectionInvocation.callRealMethod());
                doAnswer(queryInvocation -> {
                    String query = queryInvocation.getArgument(0);
                    if ("SHOW GRANTS FOR CURRENT_USER()".equals(query)) return readOnlyGrants();
                    return queryInvocation.callRealMethod();
                }).when(statement).executeQuery(anyString());
                return statement;
            }).when(connection).createStatement();
            opened.add(connection);
            return connection;
        });
        TargetAddressResolver resolver = (host, timeout) -> new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})};
        DataSourceConnectionService connections = new DataSourceConnectionService(factory, resolver,
                "db.test", "127.0.0.0/8", "3306", 10_000);
        ObjectMapper mapper = new ObjectMapper();
        SchemaDiscoveryService schema = new SchemaDiscoveryService(connections, mapper);
        DetectionCoordinator coordinator = new DetectionCoordinator(connections, mapper);
        OrphanDetectionService c2 = new OrphanDetectionService(coordinator, schema, mapper);
        service = new ScanDetectionService(coordinator, c2, schema);
        this.database = database;
    }

    @Test
    void executesAllDetectorFamiliesOnOneReadOnlyRepeatableReadConnectionAndPreservesResults() throws Exception {
        var result = service.detect(request(), new ScanRuleConfiguration(
                List.of(new ScanRuleConfiguration.RequiredRule(10, "orders", "required_value")),
                List.of(new ScanRuleConfiguration.NaturalKeyRule(20, "orders", "natural_a"),
                        new ScanRuleConfiguration.NaturalKeyRule(21, "orders", "natural_b")),
                List.of(new ScanRuleConfiguration.RelationshipRule(30, "PARENT", "orders", "parent_id", "parents", "id"))));

        assertEquals(4, result.detectorResults().size());
        assertTrue(result.detectorResults().containsKey("required-columns"));
        assertTrue(result.detectorResults().containsKey("natural-key-duplicates"));
        assertTrue(result.detectorResults().containsKey("configured-relationships"));
        assertTrue(result.detectorResults().containsKey("orphan-detection"));
        assertTrue(result.findings().stream().anyMatch(finding -> finding.issueType().equals("NULL_VALUE")
                && finding.affectedRows() == 2));
        assertTrue(result.findings().stream().anyMatch(finding -> finding.issueType().equals("DUPLICATE_EXACT")
                && finding.affectedRows() == 2 && finding.columnName().equals("natural_a,natural_b")));
        assertTrue(result.findings().stream().anyMatch(finding -> finding.issueType().equals("MISSING_FK")
                && finding.ruleId().equals("30")));
        assertTrue(result.findings().stream().anyMatch(finding -> finding.detectorType().equals("configured-relationships")
                && finding.issueType().equals("ORPHAN_RECORD") && finding.affectedRows() == 1));
        assertTrue(result.findings().stream().anyMatch(finding -> finding.detectorType().equals("orphan-foreign-key")
                && finding.issueType().equals("ORPHAN_RECORD") && finding.affectedRows() == 2));
        assertEquals(List.of(new DetectedRelationship("orders", "parent_id", "parents", "id")),
                result.configuredRelationships());
        assertTrue(result.findings().stream().allMatch(finding -> finding.evidence().size() <= 5));
        assertTrue(result.findings().stream().flatMap(finding -> finding.evidence().stream())
                .flatMap(sample -> sample.values().stream()).filter(String.class::isInstance)
                .map(String.class::cast).allMatch(value -> value.length() <= DetectionExecutionContext.MAX_EVIDENCE_VALUE_CHARS));
        assertFalse(result.toString().contains("secret"));
        assertEquals(1, opened.size());
        Connection connection = opened.get(0);
        verify(connection).setReadOnly(true);
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        verify(connection).setAutoCommit(false);
        verify(connection).commit();
        verify(connection).close();
        verify(connection, times(0)).rollback();
        verify(factory, times(1)).connect(any(ConnectionValidationRequest.class));
        verifyNoMoreInteractions(factory);
    }

    @Test
    void naturalKeyGroupingIncludesNullValuesLikeTheLegacyGroupedQuery() {
        var result = service.detect(request(), new ScanRuleConfiguration(List.of(),
                List.of(new ScanRuleConfiguration.NaturalKeyRule(1, "orders", "required_value")), List.of()));

        assertTrue(result.findings().stream().anyMatch(finding -> finding.issueType().equals("DUPLICATE_EXACT")
                && finding.evidence().stream().anyMatch(sample -> "<NULL>".equals(sample.get("required_value")))));
        assertNotNull(result.detectorResults().get("natural-key-duplicates"));
        assertEquals(1, opened.size());
    }

    private SchemaDiscoveryRequest request() {
        return new SchemaDiscoveryRequest("mysql", "db.test", 3306, database, "reader", "not-returned");
    }

    private static ResultSet readOnlyGrants() throws Exception {
        ResultSet grants = mock(ResultSet.class);
        when(grants.next()).thenReturn(true, true, false);
        when(grants.getString(1)).thenReturn("GRANT USAGE ON *.* TO 'reader'@'%'",
                "GRANT SELECT ON `sales`.* TO 'reader'@'%'");
        return grants;
    }
}
