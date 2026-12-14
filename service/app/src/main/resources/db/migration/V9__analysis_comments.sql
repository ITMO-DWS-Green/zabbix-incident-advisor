-- Pending delivery can outlive the incident under the retention policy.
CREATE TABLE analysis_comment (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id     UUID NOT NULL,
    event_id        BIGINT NOT NULL,
    body            TEXT NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts        INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX analysis_comment_due ON analysis_comment (next_attempt_at, id);
CREATE INDEX analysis_comment_incident ON analysis_comment (incident_id, next_attempt_at, id);
