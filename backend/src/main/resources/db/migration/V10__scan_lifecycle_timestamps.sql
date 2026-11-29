-- Separate scan creation time from execution start time while preserving history.
-- Existing rows use their original started_at value as the closest available creation time.
ALTER TABLE scans
  ADD COLUMN created_at TIMESTAMP NULL;

UPDATE scans
SET created_at = started_at
WHERE created_at IS NULL;

ALTER TABLE scans
  MODIFY COLUMN created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  MODIFY COLUMN started_at TIMESTAMP NULL DEFAULT CURRENT_TIMESTAMP;
