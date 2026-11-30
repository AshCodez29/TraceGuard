ALTER TABLE ai_recommendation_runs
  ADD COLUMN last_progress_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  ADD KEY idx_ai_runs_stale (status, last_progress_at);
