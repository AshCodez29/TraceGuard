package com.traceguard.datasource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Owns the secured target connection and the single transaction shared by detectors. */
@Service
public class DetectionCoordinator {
    private static final int MAX_AGGREGATED_RESULT_BYTES = 2_000_000;
    private final DataSourceConnectionService secureConnections;
    private final ObjectMapper objectMapper;

    public DetectionCoordinator(DataSourceConnectionService secureConnections, ObjectMapper objectMapper) {
        this.secureConnections = secureConnections;
        this.objectMapper = objectMapper;
    }

    DetectionRunResult execute(SchemaDiscoveryRequest request, List<ConnectionScopedDetector<?>> detectors) {
        if (detectors == null || detectors.isEmpty()) {
            throw new IllegalArgumentException("At least one detector is required");
        }
        return secureConnections.withReadOnlyConnection(request.connectionRequest(),
                connection -> executeInSnapshot(connection, request, detectors));
    }

    private DetectionRunResult executeInSnapshot(Connection connection, SchemaDiscoveryRequest request,
            List<ConnectionScopedDetector<?>> detectors) throws SQLException {
        boolean transactionStarted = false;
        try {
            secureConnections.assertReadOnlyTarget(connection);
            beginRepeatableRead(connection);
            transactionStarted = true;
            DetectionExecutionContext context = new DetectionExecutionContext(connection);
            Map<String, Object> results = new LinkedHashMap<>();
            for (ConnectionScopedDetector<?> detector : detectors) {
                if (detector == null || detector.name() == null || detector.name().isBlank()
                        || results.containsKey(detector.name())) {
                    throw new IllegalArgumentException("Detector names must be non-empty and unique");
                }
                results.put(detector.name(), detector.detect(context, request.database()));
                DetectionRunResult partial = new DetectionRunResult(results, context.findings(), context.configuredRelationships());
                if (objectMapper.writeValueAsBytes(partial).length > MAX_AGGREGATED_RESULT_BYTES) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                            "Combined detection result exceeds the response size limit");
                }
            }
            DetectionRunResult runResult = new DetectionRunResult(results, context.findings(), context.configuredRelationships());
            if (objectMapper.writeValueAsBytes(runResult).length > MAX_AGGREGATED_RESULT_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "Combined detection result exceeds the response size limit");
            }
            connection.commit();
            return runResult;
        } catch (JsonProcessingException serializationFailure) {
            if (transactionStarted) rollback(connection, serializationFailure);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Could not format combined detection result");
        } catch (SQLException | RuntimeException failure) {
            if (transactionStarted) {
                rollback(connection, failure);
            }
            throw failure;
        }
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static void beginRepeatableRead(Connection connection) throws SQLException {
        var metadata = connection.getMetaData();
        if (!metadata.supportsTransactions()) throw new SQLException("Target does not support read transactions");
        if (!connection.getAutoCommit()) throw new SQLException("Target connection already has an active transaction");
        if (!metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)) {
            throw new SQLException("Target does not support repeatable-read isolation");
        }
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        }
        connection.setAutoCommit(false);
    }
}
