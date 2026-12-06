CREATE TABLE IF NOT EXISTS expected_window (
    id               uuid PRIMARY KEY,
    host             text NOT NULL,
    trigger_name     text NOT NULL,
    severity         int NOT NULL,
    weekday          smallint NOT NULL CHECK (weekday BETWEEN 0 AND 7), -- 0 ежедневно, иначе ISO
    start_utc        time NOT NULL,
    duration_minutes smallint NOT NULL CHECK (duration_minutes BETWEEN 1 AND 1439),
    confirmed_at     timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS expected_window_signal ON expected_window (host, trigger_name, severity);

-- Незавершённое событие ждёт конца конкретного окна даже после перезапуска сервиса.
-- Для завершившегося вовремя достаточно сохранить event_id для защиты от повторной доставки.
CREATE TABLE IF NOT EXISTS expected_window_event (
    event_id     bigint PRIMARY KEY,
    window_id    uuid NOT NULL,
    started_at   timestamptz NOT NULL,
    window_end   timestamptz NOT NULL,
    resolved_at  timestamptz,
    problem      jsonb
);
CREATE INDEX IF NOT EXISTS expected_event_due ON expected_window_event (window_end) WHERE problem IS NOT NULL;
CREATE INDEX IF NOT EXISTS expected_event_resolved ON expected_window_event (resolved_at) WHERE problem IS NULL;
CREATE INDEX IF NOT EXISTS expected_event_rule ON expected_window_event (window_id) WHERE problem IS NULL;
