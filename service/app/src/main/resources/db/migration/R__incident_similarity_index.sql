-- Производный индекс можно перестроить из сохранённых разборов, в том числе старых.
CREATE OR REPLACE FUNCTION advisor_incident_signature(report jsonb) RETURNS text[]
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT ARRAY(
        SELECT 'S' || (report #>> '{suspects,0,host}')
        WHERE nullif(report #>> '{suspects,0,host}', '') IS NOT NULL
          AND coalesce(report #>> '{suspects,0,hypothesis,location}', 'SERVICE') = 'SERVICE'
        UNION
        SELECT 'M' || md5(jsonb_build_array(d->>'host', d->>'metric')::text)
        FROM jsonb_array_elements(nullif(report->'deviations', 'null')) d
        WHERE nullif(d->>'host', '') IS NOT NULL AND nullif(d->>'metric', '') IS NOT NULL
        UNION
        SELECT 'L' || md5(jsonb_build_array(l->>'host', l->>'pattern')::text)
        FROM jsonb_array_elements(nullif(report->'logEvidence', 'null')) l
        WHERE nullif(l->>'host', '') IS NOT NULL AND nullif(l->>'pattern', '') IS NOT NULL
          AND coalesce(l #>> '{assessment,strength}', '') <> 'CONTEXT'
        ORDER BY 1
    )
$$;

-- Flyway повторяет миграцию только при изменении определения сигнатуры.
DROP INDEX IF EXISTS incident_similarity_signals;
CREATE INDEX incident_similarity_signals ON incident USING gin (advisor_incident_signature(analysis))
    WHERE analysis_status = 'DONE' AND resolved_at IS NOT NULL;
