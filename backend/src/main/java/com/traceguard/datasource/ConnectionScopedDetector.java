package com.traceguard.datasource;

import java.sql.SQLException;

/** A trusted datasource-layer detector that participates in a coordinated read snapshot. */
interface ConnectionScopedDetector<T> {
    String name();

    T detect(DetectionExecutionContext context, String database) throws SQLException;
}
