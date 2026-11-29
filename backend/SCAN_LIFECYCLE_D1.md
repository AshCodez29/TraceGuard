# Scan lifecycle model (D1)

TraceGuard persists scan lifecycle data in the existing MySQL `scans` table. Persistence follows the project's existing `JdbcTemplate` pattern; D1 does not add a second ORM mapping or repository for the same table.

## Lifecycle fields

- `scan_id` is the durable scan identifier.
- `source_id`, `project_id`, `rule_pack_id`, and `started_by` associate the scan with its configured source, project, rule pack, and initiating user. The V9 composite foreign key ensures a non-null scan `project_id` matches the project assigned to its datasource.
- `status` retains the existing `QUEUED`, `RUNNING`, `COMPLETED`, and `FAILED` enum. `QUEUED` is the existing pending state; no duplicate `PENDING` value is introduced.
- `created_at` records creation time. V10 initializes it from historical `started_at` values before making it non-null with a current-time default.
- `started_at` is nullable so a queued scan can have no execution start time when its creator explicitly supplies `NULL`. The `CURRENT_TIMESTAMP` default is retained to preserve the existing synchronous scan path, which inserts `RUNNING` without naming this column.
- `finished_at` remains nullable and is populated by the existing completion/failure updates.
- `error_message` remains bounded by the existing 500-character column. The existing scan path stores its sanitized failure reason or a generic fallback; target credentials and connection strings are not part of the scan model.

Existing scan creation/execution and scan-related endpoints predate D1. D1 does not add orchestration, findings/evidence persistence, or API routes.

## Migration compatibility

V10 is forward-only. It adds `created_at`, copies each existing scan's `started_at` into it, then makes creation time required and execution start nullable. Existing foreign keys, statuses, and scan data are retained.
