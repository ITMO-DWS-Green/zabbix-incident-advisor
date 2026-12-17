CREATE TABLE IF NOT EXISTS measurement155 (
  seq bigserial PRIMARY KEY, saved timestamptz NOT NULL DEFAULT clock_timestamp(),
  id uuid, started timestamptz, revision bigint, events bigint[], status text, error text, answer jsonb
);
CREATE OR REPLACE FUNCTION measurement155_capture() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO measurement155(id,started,revision,events,status,error,answer)
  SELECT NEW.id,NEW.started_at,NEW.revision,ARRAY(SELECT event_id FROM incident_problem
    WHERE incident_id=NEW.id ORDER BY event_id),NEW.analysis_status,NEW.analysis_error,NEW.analysis;
  RETURN NEW;
END $$;
CREATE OR REPLACE TRIGGER measurement155_record AFTER UPDATE OF analysis, analysis_status ON incident
FOR EACH ROW WHEN (NEW.analysis_status IN ('DONE','FAILED') AND (NEW.analysis IS DISTINCT FROM OLD.analysis
  OR NEW.analysis_status IS DISTINCT FROM OLD.analysis_status)) EXECUTE FUNCTION measurement155_capture();
CREATE TABLE IF NOT EXISTS membership155 (
  seq bigserial PRIMARY KEY, saved timestamptz NOT NULL DEFAULT clock_timestamp(), id uuid,
  started timestamptz, resolved timestamptz, revision bigint, status text, events bigint[]);
CREATE OR REPLACE FUNCTION membership155_capture() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO membership155(id,started,resolved,revision,status,events)
  SELECT i.id,i.started_at,i.resolved_at,i.revision,i.analysis_status,ARRAY(
    SELECT event_id FROM incident_problem WHERE incident_id=i.id ORDER BY event_id)
  FROM incident i WHERE i.id=NEW.id;
  RETURN NEW;
END $$;
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='incident'::regclass AND tgname='membership155_record') THEN
    CREATE CONSTRAINT TRIGGER membership155_record AFTER INSERT OR UPDATE ON incident
      DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION membership155_capture();
  END IF;
END $$;
