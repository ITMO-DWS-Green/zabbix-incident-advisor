ALTER TABLE incident ADD COLUMN revision bigint NOT NULL DEFAULT 1;

-- Восстановление может опередить проблему в коннекторе и пережить перезапуск.
CREATE TABLE incident_pending_recovery (
    event_id bigint PRIMARY KEY,
    resolved_at timestamptz NOT NULL
);
CREATE INDEX incident_problem_recovery ON incident_problem (resolved_at DESC) WHERE resolved_at IS NOT NULL;
CREATE INDEX incident_problem_start ON incident_problem (started_at, event_id);
