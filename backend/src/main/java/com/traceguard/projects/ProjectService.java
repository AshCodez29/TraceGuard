package com.traceguard.projects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.traceguard.datasource.ConnectionValidationRequest;
import com.traceguard.datasource.DataSourceConnectionService;
import com.traceguard.datasource.DetectionRunResult;
import com.traceguard.datasource.DetectorSummary;
import com.traceguard.datasource.OrphanDetectionResponse;
import com.traceguard.datasource.ScanDetectionService;
import com.traceguard.datasource.ScanRuleConfiguration;
import com.traceguard.datasource.SchemaDiscoveryRequest;
import com.traceguard.datasource.SchemaDiscoveryResponse;
import com.traceguard.datasource.SchemaDiscoveryService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

@Service
public class ProjectService {
    private static final Pattern MYSQL_URL = Pattern.compile("^jdbc:mysql://([^/:?]+)(?::([0-9]+))?/([A-Za-z0-9_$-]+)(?:\\?.*)?$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);
    private final JdbcTemplate jdbc;
    private final ScanDetectionService scanDetectionService;
    private final ScanFindingPersistenceService findingPersistenceService;
    private final DataSourceConnectionService targetConnections;
    private final SchemaDiscoveryService schemaDiscovery;
    private final String encryptionKey;

    public ProjectService(JdbcTemplate jdbc, ScanDetectionService scanDetectionService,
                          ScanFindingPersistenceService findingPersistenceService,
                          DataSourceConnectionService targetConnections, SchemaDiscoveryService schemaDiscovery,
                          @Value("${traceguard.datasource-encryption-key}") String encryptionKey) {
        this.jdbc = jdbc;
        this.scanDetectionService = scanDetectionService;
        this.findingPersistenceService = findingPersistenceService;
        this.targetConnections = targetConnections;
        this.schemaDiscovery = schemaDiscovery;
        this.encryptionKey = encryptionKey;
    }

    public List<Map<String,Object>> list(String username) {
        User user = user(username);
        String sql = user.role.equals("ADMIN")
                ? "SELECT p.project_id,p.name,p.description,p.status,p.owner_id,u.username AS owner_username,p.created_at,p.updated_at FROM projects p JOIN users u ON u.user_id=p.owner_id ORDER BY p.project_id"
                : "SELECT DISTINCT p.project_id,p.name,p.description,p.status,p.owner_id,u.username AS owner_username,p.created_at,p.updated_at FROM projects p JOIN users u ON u.user_id=p.owner_id LEFT JOIN project_assignments a ON a.project_id=p.project_id WHERE p.owner_id=? OR a.user_id=? ORDER BY p.project_id";
        return user.role.equals("ADMIN") ? jdbc.queryForList(sql) : jdbc.queryForList(sql, user.id, user.id);
    }

    public Map<String,Object> create(String username, ProjectController.ProjectRequest request) {
        User user = user(username);
        if (user.role.equals("AUDITOR")) throw forbidden();
        try {
            KeyHolder key = new GeneratedKeyHolder();
            jdbc.update(c -> { var ps = c.prepareStatement("INSERT INTO projects(owner_id,name,description,status) VALUES(?,?,?,'ACTIVE')", Statement.RETURN_GENERATED_KEYS); ps.setLong(1,user.id); ps.setString(2,request.name().trim()); ps.setString(3,request.description()); return ps; }, key);
            return get(number(key.getKey()), username);
        } catch (DuplicateKeyException e) { throw new ResponseStatusException(HttpStatus.CONFLICT, "Project name already exists for this owner"); }
    }

    public Map<String,Object> get(long id, String username) { authorize(id,username,false); return project(id); }
    public Map<String,Object> patch(long id, String username, ProjectController.ProjectPatch req) {
        authorize(id,username,true);
        if (req.name()==null && req.description()==null && req.status()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"At least one project field is required");
        String status = req.status();
        if (status != null && !Set.of("ACTIVE","ARCHIVED").contains(status)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Status must be ACTIVE or ARCHIVED");
        try {
            jdbc.update("UPDATE projects SET name=COALESCE(?,name), description=COALESCE(?,description), status=COALESCE(?,status) WHERE project_id=?",
                    req.name()==null?null:req.name().trim(), req.description(), status, id);
        } catch (DuplicateKeyException e) { throw new ResponseStatusException(HttpStatus.CONFLICT,"Project name already exists for this owner"); }
        return project(id);
    }

    public void authorize(long id, String username, boolean write) {
        User user=user(username);
        var rows=jdbc.queryForList("SELECT owner_id FROM projects WHERE project_id=?",id);
        if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Project not found");
        if(user.role.equals("ADMIN")) return;
        long owner=((Number)rows.get(0).get("owner_id")).longValue();
        boolean assigned=jdbc.queryForObject("SELECT COUNT(*) FROM project_assignments WHERE project_id=? AND user_id=?",Integer.class,id,user.id)>0;
        if(write) {
            if(user.role.equals("DEVELOPER") && (owner==user.id || assigned && assignmentAccess(id,user.id).equals("CONTRIBUTOR"))) return;
            throw forbidden();
        }
        if(owner==user.id || assigned) return;
        throw forbidden();
    }

    public List<Map<String,Object>> connections(long projectId) {
        return jdbc.queryForList("SELECT source_id,project_id,name,schema_name,created_by,created_at FROM data_sources WHERE project_id=? ORDER BY source_id",projectId);
    }

    public Map<String,Object> connect(long projectId,String username,ProjectController.ConnectionRequest req) {
        authorize(projectId,username,true);
        Matcher m=MYSQL_URL.matcher(req.jdbcUrl());
        if(!m.matches()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A valid MySQL JDBC URL is required");
        String host=m.group(1).toLowerCase(Locale.ROOT), schema=m.group(3);
        int port=m.group(2)==null?3306:Integer.parseInt(m.group(2));
        if(!schema.equals(req.schemaName()) || !schema.equals("northwind_broken")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"This demo connection must target northwind_broken");
        targetConnections.validateReadOnly(new ConnectionValidationRequest("mysql", host, port, schema, req.username(), req.password()));
        String url="jdbc:mysql://"+host+":"+port+"/"+schema+"?serverTimezone=UTC";
        User user=user(username);
        try {
            KeyHolder key=new GeneratedKeyHolder();
            jdbc.update(c->{var ps=c.prepareStatement("INSERT INTO data_sources(name,jdbc_url,db_username,password_encrypted,schema_name,created_by,project_id) VALUES(?,?,?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS); ps.setString(1,req.name().trim()); ps.setString(2,url); ps.setString(3,req.username()); ps.setString(4,encrypt(req.password())); ps.setString(5,schema); ps.setLong(6,user.id); ps.setLong(7,projectId); return ps;},key);
            return jdbc.queryForMap("SELECT source_id,project_id,name,schema_name,created_by,created_at FROM data_sources WHERE source_id=?",number(key.getKey()));
        } catch(DuplicateKeyException e) { throw new ResponseStatusException(HttpStatus.CONFLICT,"Connection name already exists"); }
    }

    public Map<String,Object> schema(long projectId,String username) {
        authorize(projectId,username,false);
        Source source=source(projectId);
        SchemaDiscoveryResponse discovered = schemaDiscovery.discover(targetRequest(source));
        List<Map<String,Object>> tables = new ArrayList<>();
        for (SchemaDiscoveryResponse.TableMetadata table : discovered.tables()) {
            List<String> primaryKey = table.primaryKey() == null || table.primaryKey().columns() == null
                    ? List.of() : table.primaryKey().columns();
            List<Map<String,Object>> columns = table.columns().stream().map(column -> {
                Map<String,Object> item = new LinkedHashMap<>();
                item.put("name", column.name());
                item.put("type", column.typeName());
                item.put("size", column.size());
                item.put("nullable", column.nullable());
                item.put("primaryKey", primaryKey.stream().anyMatch(key -> key.equalsIgnoreCase(column.name())));
                return item;
            }).toList();
            List<Map<String,Object>> foreignKeys = discovered.relationships().stream()
                    .filter(relation -> relation.table() != null && relation.table().equalsIgnoreCase(table.name()))
                    .filter(relation -> relation.columns() != null)
                    .flatMap(relation -> relation.columns().stream().filter(Objects::nonNull).map(mapping -> {
                        Map<String,Object> item = new LinkedHashMap<>();
                        item.put("column", mapping.columnName());
                        item.put("referencedTable", relation.referencedTable());
                        item.put("referencedColumn", mapping.referencedColumn());
                        return item;
                    })).toList();
            tables.add(Map.of("name", table.name(), "columns", columns, "foreignKeys", foreignKeys));
        }
        return Map.of("projectId",projectId,"connectionId",source.id,"schema",source.schema,"tables",tables);
    }

    public Map<String,Object> scan(long projectId,String username) {
        authorize(projectId,username,true); Source source=source(projectId); User user=user(username);
        Long pack;
        try {
            pack=jdbc.queryForObject("SELECT rule_pack_id FROM rule_packs WHERE name='northwind-ecommerce' AND active=1",Long.class);
        } catch (EmptyResultDataAccessException missingPack) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"No active scan rule pack is configured");
        }
        ScanRuleConfiguration rules = loadScanRules(pack);
        long scanId = createQueuedScan(source.id, pack, user.id, projectId);
        boolean completed = false;
        try {
            if (jdbc.update("UPDATE scans SET status='RUNNING',started_at=CURRENT_TIMESTAMP,finished_at=NULL "
                    + "WHERE scan_id=? AND status='QUEUED'", scanId) != 1) {
                throw new IllegalStateException("Scan could not transition from QUEUED to RUNNING");
            }
            DetectionRunResult detection = scanDetectionService.detect(targetRequest(source), rules);
            int persistedFindings = findingPersistenceService.persistAndComplete(scanId, detection.findings(),
                    detection.configuredRelationships());
            if (persistedFindings != detection.issuesFound()) {
                throw new IllegalStateException("Application database did not persist every detector finding");
            }
            completed = true;
            Map<String,Object> response = scanDetail(scanId);
            Object orphan = detection.detectorResults().get("orphan-detection");
            if (orphan != null) response.put("orphanDetection", orphan);
            response.put("detectionSummary", detectionSummary(detection));
            return response;
        } catch(Exception failure) {
            if (completed) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Scan completed, but its execution result could not be retrieved");
            }
            log.warn("Scan execution failed (scanId={}, failureCode={})", scanId, safeFailureCode(failure));
            throw recordScanFailure(scanId);
        }
    }

    private long createQueuedScan(long sourceId, long rulePackId, long userId, long projectId) {
        try {
            Long scanId = jdbc.execute((ConnectionCallback<Long>) connection -> {
                String sql = "INSERT INTO scans(source_id,rule_pack_id,started_by,status,project_id,started_at,finished_at) "
                        + "VALUES(?,?,?,'QUEUED',?,NULL,NULL)";
                try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    statement.setLong(1, sourceId);
                    statement.setLong(2, rulePackId);
                    statement.setLong(3, userId);
                    statement.setLong(4, projectId);
                    if (statement.executeUpdate() != 1) return null;
                    try (ResultSet generated = statement.getGeneratedKeys()) {
                        Long generatedId = generatedIdentifier(generated, "SCAN_ID");
                        if (generatedId != null) return generatedId;
                    } catch (SQLException generatedKeyFailure) {
                        // The INSERT succeeded on this connection; LAST_INSERT_ID is safe to use on this same connection.
                    }
                    try (Statement recovery = connection.createStatement();
                            ResultSet recovered = recovery.executeQuery("SELECT LAST_INSERT_ID()")) {
                        if (recovered.next()) {
                            long recoveredId = recovered.getLong(1);
                            if (!recovered.wasNull() && recoveredId > 0) return recoveredId;
                        }
                    }
                    return null;
                }
            });
            if (scanId != null) return scanId;
            log.error("Queued scan was inserted but its generated identifier could not be recovered (projectId={})", projectId);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Scan may be queued, but its identifier could not be recovered; check the project scan list");
        } catch (DataAccessException failure) {
            log.error("Scan insertion or identifier recovery failed (projectId={})", projectId);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not safely identify the scan record");
        }
    }

    private static Long generatedIdentifier(ResultSet keys, String expectedColumn) throws SQLException {
        if (keys == null || !keys.next()) return null;
        ResultSetMetaData metadata = keys.getMetaData();
        int columns = metadata.getColumnCount();
        for (int column = 1; column <= columns; column++) {
            if (expectedColumn.equalsIgnoreCase(metadata.getColumnLabel(column))
                    || expectedColumn.equalsIgnoreCase(metadata.getColumnName(column))) {
                long value = keys.getLong(column);
                return keys.wasNull() || value <= 0 ? null : value;
            }
        }
        if (columns == 1) {
            long value = keys.getLong(1);
            return keys.wasNull() || value <= 0 ? null : value;
        }
        return null;
    }

    private ScanRuleConfiguration loadScanRules(long packId) {
        List<Map<String, Object>> required = jdbc.queryForList("SELECT rule_id,table_name,column_name FROM pack_column_rules "
                + "WHERE rule_pack_id=? AND rule_type='REQUIRED' ORDER BY table_name,column_name LIMIT 501", packId);
        List<Map<String, Object>> natural = jdbc.queryForList("SELECT rule_id,table_name,column_name FROM pack_column_rules "
                + "WHERE rule_pack_id=? AND rule_type='NATURAL_KEY' ORDER BY table_name,column_name LIMIT 501", packId);
        List<Map<String, Object>> relationships = jdbc.queryForList("SELECT s.step_id,s.kind,s.from_table,s.from_column,s.to_table,s.to_column "
                + "FROM traceability_chains ch JOIN chain_steps s ON s.chain_id=ch.chain_id "
                + "WHERE ch.rule_pack_id=? ORDER BY ch.chain_id,s.step_order LIMIT 501", packId);
        if (required.size() > 500 || natural.size() > 500 || relationships.size() > 500) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Configured scan rules exceed the supported execution limit");
        }
        return new ScanRuleConfiguration(
                required.stream().map(row -> new ScanRuleConfiguration.RequiredRule(
                        ((Number) row.get("rule_id")).longValue(), (String) row.get("table_name"), (String) row.get("column_name"))).toList(),
                natural.stream().map(row -> new ScanRuleConfiguration.NaturalKeyRule(
                        ((Number) row.get("rule_id")).longValue(), (String) row.get("table_name"), (String) row.get("column_name"))).toList(),
                relationships.stream().map(row -> new ScanRuleConfiguration.RelationshipRule(
                        ((Number) row.get("step_id")).longValue(), (String) row.get("kind"), (String) row.get("from_table"),
                        (String) row.get("from_column"), (String) row.get("to_table"), (String) row.get("to_column"))).toList());
    }

    private static Map<String, Object> detectionSummary(DetectionRunResult result) {
        Map<String, Integer> issuesByType = new TreeMap<>();
        result.findings().forEach(finding -> issuesByType.merge(finding.issueType(), 1, Integer::sum));
        Map<String, Object> detectorStats = new LinkedHashMap<>();
        result.detectorResults().forEach((name, detectorResult) -> {
            if (detectorResult instanceof DetectorSummary summary) detectorStats.put(name, summary);
            else if (detectorResult instanceof OrphanDetectionResponse orphan) {
                detectorStats.put(name, Map.of("relationshipsChecked", orphan.relationshipsChecked(),
                        "relationshipsSkipped", orphan.relationshipsSkipped(), "findings", orphan.findings().size()));
            }
        });
        return Map.of("issuesFound", result.issuesFound(), "issuesByType", issuesByType, "detectors", detectorStats);
    }

    private SchemaDiscoveryRequest targetRequest(Source source) {
        Matcher matcher = MYSQL_URL.matcher(source.url);
        if (!matcher.matches() || !source.schema.equals(matcher.group(3))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stored datasource configuration is invalid");
        }
        int port;
        try {
            port = matcher.group(2) == null ? 3306 : Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException invalidPort) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stored datasource configuration is invalid");
        }
        if (port < 1 || port > 65535 || !source.schema.matches("[A-Za-z0-9_$]{1,64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stored datasource configuration is invalid");
        }
        return new SchemaDiscoveryRequest("mysql", matcher.group(1), port, source.schema, source.username, source.password);
    }

    private ResponseStatusException recordScanFailure(long scanId) {
        try {
            int changed = jdbc.update("UPDATE scans SET status='FAILED',finished_at=CURRENT_TIMESTAMP,"
                    + "error_message='Scan failed while analyzing the target datasource' "
                    + "WHERE scan_id=? AND status IN ('QUEUED','RUNNING')", scanId);
            if (changed == 1) {
                return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Scan failed; failure status was recorded for scan " + scanId);
            }
            return new ResponseStatusException(HttpStatus.CONFLICT,
                    "Scan lifecycle state changed; failure status was not applied");
        } catch (DataAccessException statusFailure) {
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Scan failed and its failure status could not be recorded");
        }
    }

    private static String safeFailureCode(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlException && sqlException.getSQLState() != null) {
                return "SQLSTATE_" + sqlException.getSQLState();
            }
        }
        return failure.getClass().getSimpleName();
    }

    public List<Map<String,Object>> scans(long projectId) { return jdbc.queryForList("SELECT scan_id,project_id,source_id,status,started_at,finished_at,issues_found,error_message FROM scans WHERE project_id=? ORDER BY started_at DESC",projectId); }
    public List<Map<String,Object>> projectIssues(long projectId,String username) { authorize(projectId,username,false);return jdbc.queryForList("SELECT i.issue_id,i.scan_id,it.code AS issue_type,i.severity,i.table_name,i.column_name,i.related_table,i.related_column,i.affected_rows,i.total_rows,i.status,i.created_at FROM issues i JOIN issue_types it ON it.issue_type_id=i.issue_type_id JOIN scans s ON s.scan_id=i.scan_id WHERE s.project_id=? ORDER BY i.issue_id",projectId); }
    public Map<String,Object> scanDetail(long scanId) { var rows=jdbc.queryForList("SELECT scan_id,project_id,source_id,rule_pack_id,started_by,status,started_at,finished_at,issues_found,error_message FROM scans WHERE scan_id=?",scanId); if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Scan not found"); return rows.get(0); }
    public Map<String,Object> authorizedScanDetail(long scanId,String username) { Map<String,Object> detail=scanDetail(scanId); authorize(((Number)detail.get("project_id")).longValue(),username,false); return detail; }
    public List<Map<String,Object>> scanIssues(long scanId) { scanDetail(scanId); var issues=jdbc.queryForList("SELECT i.issue_id,i.scan_id,it.code AS issue_type,it.description,i.severity,i.table_name,i.column_name,i.related_table,i.related_column,i.affected_rows,i.total_rows,i.status,i.created_at FROM issues i JOIN issue_types it ON it.issue_type_id=i.issue_type_id WHERE i.scan_id=? ORDER BY i.issue_id",scanId); for(var i:issues) i.put("evidence",jdbc.queryForList("SELECT sample_id,sample_order,sample_json FROM issue_samples WHERE issue_id=? ORDER BY sample_order",i.get("issue_id"))); return issues; }
    public List<Map<String,Object>> scanList(Long projectId) { return projectId==null?jdbc.queryForList("SELECT scan_id,project_id,source_id,status,started_at,finished_at,issues_found,error_message FROM scans ORDER BY started_at DESC"):scans(projectId); }

    private Source source(long project){var rows=jdbc.queryForList("SELECT source_id,jdbc_url,db_username,password_encrypted,schema_name FROM data_sources WHERE project_id=? ORDER BY source_id DESC LIMIT 1",project);if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"No database connection is configured for this project");var r=rows.get(0);return new Source(((Number)r.get("source_id")).longValue(),(String)r.get("jdbc_url"),(String)r.get("db_username"),decrypt((String)r.get("password_encrypted")),(String)r.get("schema_name"));}
    private User user(String username){var rows=jdbc.queryForList("SELECT u.user_id,r.name FROM users u JOIN roles r ON r.role_id=u.role_id WHERE u.username=? AND u.enabled=1",username);if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Authenticated user was not found or is disabled");return new User(((Number)rows.get(0).get("user_id")).longValue(),(String)rows.get(0).get("name"));}
    private String assignmentAccess(long project,long user){return jdbc.queryForObject("SELECT access_level FROM project_assignments WHERE project_id=? AND user_id=?",String.class,project,user);}
    private Map<String,Object> project(long id){var rows=jdbc.queryForList("SELECT p.project_id,p.name,p.description,p.status,p.owner_id,u.username AS owner_username,p.created_at,p.updated_at FROM projects p JOIN users u ON u.user_id=p.owner_id WHERE p.project_id=?",id);if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Project not found");return rows.get(0);}
    private static long number(Number n){if(n==null)throw new IllegalStateException("Database did not return generated identifier");return n.longValue();}
    private static ResponseStatusException forbidden(){return new ResponseStatusException(HttpStatus.FORBIDDEN,"You do not have access to this project operation");}
    private String encrypt(String plain){try{byte[] nonce=new byte[12];RANDOM.nextBytes(nonce);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key(),new GCMParameterSpec(128,nonce));byte[] encrypted=c.doFinal(plain.getBytes(StandardCharsets.UTF_8));ByteBuffer b=ByteBuffer.allocate(nonce.length+encrypted.length);b.put(nonce).put(encrypted);return Base64.getEncoder().encodeToString(b.array());}catch(Exception e){throw new IllegalStateException("Could not secure database credential");}}
    private String decrypt(String cipherText){try{byte[] data=Base64.getDecoder().decode(cipherText);ByteBuffer b=ByteBuffer.wrap(data);byte[] nonce=new byte[12];b.get(nonce);byte[] ct=new byte[b.remaining()];b.get(ct);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,nonce));return new String(c.doFinal(ct),StandardCharsets.UTF_8);}catch(Exception e){throw new IllegalStateException("Could not read stored database credential");}}
    private SecretKeySpec key()throws Exception{return new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(encryptionKey.getBytes(StandardCharsets.UTF_8)),"AES");}
    private record User(long id,String role){}
    private record Source(long id,String url,String username,String password,String schema){}
}
