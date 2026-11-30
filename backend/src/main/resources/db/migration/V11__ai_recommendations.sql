-- AI recommendations are separate from deterministic issues and preserve each generation run.
-- The context table contains only detector metadata; raw evidence remains in issue_samples.
CREATE TABLE issue_detection_context (
  issue_id BIGINT PRIMARY KEY,
  detector_type VARCHAR(60) NOT NULL,
  rule_id VARCHAR(255) NULL,
  context_json JSON NOT NULL,
  CONSTRAINT fk_issue_context_issue FOREIGN KEY (issue_id) REFERENCES issues(issue_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

ALTER TABLE issues ADD UNIQUE KEY uq_issue_id_scan (issue_id, scan_id);

CREATE TABLE ai_recommendation_runs (
  run_id BIGINT AUTO_INCREMENT PRIMARY KEY,
  scan_id BIGINT NOT NULL,
  created_by BIGINT NOT NULL,
  status ENUM('IN_PROGRESS','COMPLETED','PARTIAL','FAILED','NO_FINDINGS') NOT NULL,
  model_name VARCHAR(80) NOT NULL,
  prompt_version VARCHAR(20) NOT NULL,
  total_findings INT NOT NULL,
  completed_findings INT NOT NULL DEFAULT 0,
  failure_code VARCHAR(40) NULL,
  started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  completed_at TIMESTAMP NULL,
  active_scan_id BIGINT GENERATED ALWAYS AS
    (CASE WHEN status = 'IN_PROGRESS' THEN scan_id ELSE NULL END) STORED,
  UNIQUE KEY uq_ai_run_scan (run_id, scan_id),
  UNIQUE KEY uq_ai_one_active_run_per_scan (active_scan_id),
  KEY idx_ai_runs_scan (scan_id, run_id),
  CONSTRAINT fk_ai_run_scan FOREIGN KEY (scan_id) REFERENCES scans(scan_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT fk_ai_run_user FOREIGN KEY (created_by) REFERENCES users(user_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

CREATE TABLE ai_recommendations (
  recommendation_id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id BIGINT NOT NULL,
  scan_id BIGINT NOT NULL,
  issue_id BIGINT NOT NULL,
  recommended_priority ENUM('CRITICAL','HIGH','MEDIUM','LOW') NOT NULL,
  explanation TEXT NOT NULL,
  likely_causes JSON NOT NULL,
  business_impact TEXT NOT NULL,
  recommended_actions JSON NOT NULL,
  risks JSON NOT NULL,
  verification_steps JSON NOT NULL,
  confidence DECIMAL(4,3) NOT NULL,
  generated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_ai_recommendation_run_issue (run_id, issue_id),
  KEY idx_ai_recommendation_scan_issue (scan_id, issue_id),
  CONSTRAINT fk_ai_recommendation_run FOREIGN KEY (run_id, scan_id)
    REFERENCES ai_recommendation_runs(run_id, scan_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT fk_ai_recommendation_issue FOREIGN KEY (issue_id, scan_id)
    REFERENCES issues(issue_id, scan_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;
