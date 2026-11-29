package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class SchemaDiscoveryServiceTest {
    private DataSourceConnectionService secureConnections;
    private SchemaDiscoveryService service;
    private Connection connection;
    private DatabaseMetaData metadata;
    private final List<TrackedResultSet> resultSets = new ArrayList<>();
    private final SchemaDiscoveryRequest request = new SchemaDiscoveryRequest(
            "mysql", "localhost", 3306, "sales", "reader", "never-return-this");

    @BeforeEach
    void setUp() throws Exception {
        secureConnections = mock(DataSourceConnectionService.class);
        service = new SchemaDiscoveryService(secureConnections, new ObjectMapper());
        connection = mock(Connection.class);
        metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(secureConnections.withReadOnlyConnection(any(ConnectionValidationRequest.class),
                any(DataSourceConnectionService.ReadOnlyConnectionWork.class))).thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    DataSourceConnectionService.ReadOnlyConnectionWork<SchemaDiscoveryResponse> work = invocation.getArgument(1);
                    try (Connection opened = connection) { return work.apply(opened); }
                });
    }

    @Test
    void extractsTablesColumnsCompositeKeysIndexesAndActualForeignKeyRelationships() throws Exception {
        when(metadata.getTables(eq("sales"), isNull(), eq("%"), any(String[].class)))
                .thenReturn(rows(row("TABLE_NAME", "orders", "TABLE_TYPE", "TABLE"),
                        row("TABLE_NAME", "order_lines", "TABLE_TYPE", "TABLE")));
        when(metadata.getColumns("sales", null, "orders", "%")).thenReturn(rows(
                column("order_id", "bigint", Types.BIGINT, 20, 0, DatabaseMetaData.columnNoNulls, null, 1, "YES", "NO"),
                column("order_version", "int", Types.INTEGER, 10, 0, DatabaseMetaData.columnNoNulls, null, 2, "NO", "NO"),
                column("note", "varchar", Types.VARCHAR, 80, null, DatabaseMetaData.columnNullable, "new", 3, "NO", "NO"),
                column("opaque", "vendor_special", 9001, 4, null, DatabaseMetaData.columnNullableUnknown, null, 4, "NO", "NO")));
        when(metadata.getColumns("sales", null, "order_lines", "%")).thenReturn(rows(
                column("order_id", "bigint", Types.BIGINT, 20, 0, DatabaseMetaData.columnNoNulls, null, 1, "NO", "NO"),
                column("order_version", "int", Types.INTEGER, 10, 0, DatabaseMetaData.columnNoNulls, null, 2, "NO", "NO"),
                column("line_no", "smallint", Types.SMALLINT, 5, 0, DatabaseMetaData.columnNoNulls, null, 3, "NO", "NO")));
        when(metadata.getPrimaryKeys("sales", null, "orders")).thenReturn(rows(
                row("PK_NAME", "pk_orders", "KEY_SEQ", 1, "COLUMN_NAME", "order_id"),
                row("PK_NAME", "pk_orders", "KEY_SEQ", 2, "COLUMN_NAME", "order_version")));
        when(metadata.getPrimaryKeys("sales", null, "order_lines")).thenReturn(rows(
                row("PK_NAME", "pk_lines", "KEY_SEQ", 1, "COLUMN_NAME", "order_id"),
                row("PK_NAME", "pk_lines", "KEY_SEQ", 2, "COLUMN_NAME", "order_version"),
                row("PK_NAME", "pk_lines", "KEY_SEQ", 3, "COLUMN_NAME", "line_no")));
        when(metadata.getImportedKeys("sales", null, "orders")).thenReturn(rows());
        when(metadata.getImportedKeys("sales", null, "order_lines")).thenReturn(rows(
                fk(1, "order_id", "order_id"), fk(2, "order_version", "order_version")));
        when(metadata.getIndexInfo("sales", null, "orders", false, false)).thenReturn(rows());
        when(metadata.getIndexInfo("sales", null, "order_lines", false, false)).thenReturn(rows(
                index(1, "order_id"), index(2, "order_version")));

        SchemaDiscoveryResponse response = service.discover(request);

        assertEquals(2, response.tableCount());
        assertEquals(List.of("order_id", "order_version"), response.tables().get(1).primaryKey().columns());
        assertTrue(response.tables().get(1).columns().get(0).autoIncrement());
        SchemaDiscoveryResponse.ColumnMetadata nullable = response.tables().get(1).columns().get(2);
        assertEquals(Boolean.TRUE, nullable.nullable());
        assertEquals("new", response.tables().get(1).columns().get(2).defaultValue());
        assertNull(response.tables().get(1).columns().get(3).nullable());
        assertEquals("vendor_special", response.tables().get(1).columns().get(3).typeName());
        assertEquals(List.of("order_id", "order_version", "line_no"), response.tables().get(0).primaryKey().columns());
        assertEquals(List.of("order_id", "order_version"), response.tables().get(0).indexes().get(0).columns().stream()
                .map(SchemaDiscoveryResponse.IndexColumnMetadata::columnName).toList());
        assertEquals(1, response.relationships().size());
        assertEquals(List.of("order_id", "order_version"), response.relationships().get(0).columns().stream()
                .map(SchemaDiscoveryResponse.RelationshipColumnMetadata::columnName).toList());
        assertEquals(List.of("order_id", "order_version"), response.relationships().get(0).columns().stream()
                .map(SchemaDiscoveryResponse.RelationshipColumnMetadata::referencedColumn).toList());
        assertFalse(new ObjectMapper().writeValueAsString(response).contains("never-return-this"));
        verify(secureConnections).withReadOnlyConnection(any(ConnectionValidationRequest.class),
                any(DataSourceConnectionService.ReadOnlyConnectionWork.class));
        verify(connection).close();
        assertTrue(resultSets.stream().allMatch(TrackedResultSet::isClosed));
    }

    @Test
    void returnsEmptySchemaAndHandlesUnknownNullableStatusWithoutInventingValues() throws Exception {
        when(metadata.getTables(eq("sales"), isNull(), eq("%"), any(String[].class))).thenReturn(rows());
        SchemaDiscoveryResponse response = service.discover(request);
        assertEquals(0, response.tableCount());
        assertTrue(response.tables().isEmpty());
        assertTrue(response.relationships().isEmpty());
        verify(metadata, never()).getColumns(anyString(), any(), anyString(), anyString());
    }

    @Test
    void enforcesSerializedResponseLimit() throws Exception {
        ObjectMapper oversizedMapper = mock(ObjectMapper.class);
        when(oversizedMapper.writeValueAsBytes(any())).thenReturn(new byte[2_000_001]);
        service = new SchemaDiscoveryService(secureConnections, oversizedMapper);
        when(metadata.getTables(eq("sales"), isNull(), eq("%"), any(String[].class))).thenReturn(rows());
        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () -> service.discover(request));
        assertEquals(413, exception.getStatusCode().value());
    }

    private ResultSet rows(Map<String, Object>... rows) {
        List<Map<String, Object>> values = List.of(rows);
        TrackedResultSet tracked = new TrackedResultSet(values);
        resultSets.add(tracked);
        return tracked.proxy();
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> row = new HashMap<>();
        for (int i = 0; i < values.length; i += 2) row.put((String) values[i], values[i + 1]);
        return row;
    }

    private static Map<String, Object> column(String name, String type, int jdbcType, int size, Integer decimals,
            int nullable, String defaultValue, int ordinal, String autoIncrement, String generated) {
        return row("COLUMN_NAME", name, "TYPE_NAME", type, "DATA_TYPE", jdbcType, "COLUMN_SIZE", size,
                "DECIMAL_DIGITS", decimals, "NULLABLE", nullable, "COLUMN_DEF", defaultValue,
                "ORDINAL_POSITION", ordinal, "IS_AUTOINCREMENT", autoIncrement, "IS_GENERATEDCOLUMN", generated);
    }

    private static Map<String, Object> fk(int sequence, String column, String referencedColumn) {
        return row("FK_NAME", "fk_lines_orders", "PKTABLE_CAT", "sales", "PKTABLE_SCHEM", null,
                "PKTABLE_NAME", "orders", "FKCOLUMN_NAME", column, "PKCOLUMN_NAME", referencedColumn,
                "KEY_SEQ", sequence, "UPDATE_RULE", DatabaseMetaData.importedKeyNoAction,
                "DELETE_RULE", DatabaseMetaData.importedKeyCascade, "DEFERRABILITY", DatabaseMetaData.importedKeyNotDeferrable);
    }

    private static Map<String, Object> index(int ordinal, String column) {
        return row("INDEX_NAME", "idx_lines_order", "NON_UNIQUE", true, "TYPE", DatabaseMetaData.tableIndexOther,
                "ORDINAL_POSITION", ordinal, "COLUMN_NAME", column, "ASC_OR_DESC", "A", "FILTER_CONDITION", null);
    }

    private static final class TrackedResultSet implements InvocationHandler {
        private final List<Map<String, Object>> rows;
        private final AtomicInteger cursor = new AtomicInteger(-1);
        private final AtomicBoolean closed = new AtomicBoolean();
        private boolean wasNull;

        private TrackedResultSet(List<Map<String, Object>> rows) { this.rows = rows; }
        private ResultSet proxy() {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, this);
        }
        private boolean isClosed() { return closed.get(); }

        @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.equals("next")) return cursor.incrementAndGet() < rows.size();
            if (name.equals("close")) { closed.set(true); return null; }
            if (name.equals("isClosed")) return closed.get();
            if (name.equals("wasNull")) return wasNull;
            if (name.startsWith("get") && args != null && args.length == 1 && args[0] instanceof String column) {
                Object value = rows.get(cursor.get()).get(column);
                wasNull = value == null;
                return switch (name) {
                    case "getString" -> value == null ? null : String.valueOf(value);
                    case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                    case "getShort" -> value == null ? (short) 0 : ((Number) value).shortValue();
                    case "getBoolean" -> value != null && (value instanceof Boolean b ? b : ((Number) value).intValue() != 0);
                    case "getObject" -> value;
                    default -> throw new UnsupportedOperationException(name);
                };
            }
            if (name.equals("toString")) return "TrackedResultSet";
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("equals")) return proxy == args[0];
            throw new UnsupportedOperationException(name);
        }
    }
}
