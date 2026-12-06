-- Старые оценки остаются в отчёте. Признаки прошлой версии разбора восстановить достоверно нельзя.
ALTER TABLE feedback
    ADD COLUMN IF NOT EXISTS analyzed_at timestamptz,
    ADD COLUMN IF NOT EXISTS confirmed_signals text[] NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS rejected_signals text[] NOT NULL DEFAULT '{}';

CREATE INDEX IF NOT EXISTS feedback_latest_review ON feedback (incident_id, analyzed_at, created_at DESC, id DESC);
