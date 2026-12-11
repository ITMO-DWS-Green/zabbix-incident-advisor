"""Run the frozen prospective holdout. See holdout.md for invocation and scoring."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import fcntl
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid

from holdout_stand import HERE, REPO, SPEC, Stand, digest, local_docker, save, stand_jar_hash

sys.path.insert(0, str(REPO / "infra/setup"))
# The disposable stack uses the repository's local defaults, independently of other stacks.
for key in ("ADVISOR_UI_TOKEN", "ZABBIX_USER", "ZABBIX_PASSWORD"):
    os.environ.pop(key, None)
import e2e_test as api
import setup
from score_event_replay import write
from score_holdout_replay import live_answers

# A test-only journal preserves intermediate publications overwritten by later revisions.
# It contains no injected labels. It is installed only in the isolated project's Advisor DB.
AUDIT = """
CREATE TABLE IF NOT EXISTS holdout_decisions (
  seq bigserial PRIMARY KEY, published timestamptz NOT NULL DEFAULT clock_timestamp(),
  id uuid, start timestamptz, revision bigint, events bigint[], status text, error text, answer jsonb);
CREATE OR REPLACE FUNCTION holdout_record() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO holdout_decisions(id,start,revision,events,status,error,answer)
  SELECT NEW.id,NEW.started_at,NEW.revision,ARRAY(SELECT event_id FROM incident_problem
    WHERE incident_id=NEW.id ORDER BY event_id),NEW.analysis_status,NEW.analysis_error,
    CASE WHEN NEW.analysis_status='DONE' THEN jsonb_build_object('diagnosis',NEW.analysis->'diagnosis',
      'suspects',NEW.analysis->'suspects','completed',NEW.analysis->'completedAt',
      'algorithm',NEW.analysis->'algorithmVersion') END;
  RETURN NEW;
END $$;
CREATE OR REPLACE TRIGGER holdout_record AFTER UPDATE OF analysis, analysis_status ON incident
FOR EACH ROW WHEN (NEW.analysis_status IN ('DONE','FAILED') AND (NEW.analysis IS DISTINCT FROM OLD.analysis
  OR NEW.analysis_status IS DISTINCT FROM OLD.analysis_status)) EXECUTE FUNCTION holdout_record();

CREATE TABLE IF NOT EXISTS holdout_owners (
  seq bigserial PRIMARY KEY, sampled timestamptz NOT NULL DEFAULT clock_timestamp(), id uuid,
  start timestamptz, resolved_at timestamptz, analysis_status text, events bigint[]);
CREATE OR REPLACE FUNCTION holdout_owner_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO holdout_owners(id,start,resolved_at,analysis_status,events)
  SELECT i.id,i.started_at,i.resolved_at,i.analysis_status,ARRAY(
    SELECT event_id FROM incident_problem WHERE incident_id=i.id ORDER BY event_id)
  FROM incident i WHERE i.id=NEW.id;
  RETURN NEW;
END $$;
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='incident'::regclass AND tgname='holdout_members') THEN
    CREATE CONSTRAINT TRIGGER holdout_members AFTER INSERT OR UPDATE ON incident
      DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION holdout_owner_snapshot();
  END IF;
END $$;
"""

RETRYABLE = (ValueError, OSError, RuntimeError, subprocess.SubprocessError)


def utc(t):
    return datetime.fromtimestamp(t, timezone.utc).isoformat()


def wait(check, seconds, what):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            if value := check():
                return value
        except RETRYABLE as exc:
            print(what, type(exc).__name__, flush=True)
        time.sleep(5)
    raise RuntimeError(f"Timed out waiting for {what}")


def cases():
    faults = SPEC["singleFaults"]
    hosts = SPEC["hosts"]
    if SPEC["healthyIntervals"] != len(hosts):
        raise ValueError("This protocol uses one healthy control per host")
    for idx, host in enumerate(hosts):
        yield "control-" + str(idx), []
        for j in range(len(faults)):
            kind = faults[(idx + j) % len(faults)]
            yield f"{host}-{kind.lower()}", [(host, kind)]
    yield "double", [tuple(pair.split("/")) for pair in SPEC["doubleFault"]]


class Campaign:
    def __init__(self, stand, work):
        self.stand = stand
        stand.cli("up", "-d", "--no-recreate", "--no-build", timeout=600)
        api.ADVISOR, api.ZABBIX = stand.port("advisor"), stand.port("zabbix-web")
        self.urls = {h: stand.port(h) for h in SPEC["hosts"]}
        def connected():
            info = api.advisor("/api/info")
            return info if info.get("zabbixVersion") else None
        info = wait(connected, 240, "Advisor")
        if info["zabbixVersion"] != "7.0.32" or info["analysisDelaySeconds"] != 60 or info["llmProvider"] != "stub":
            raise ValueError(f"Unexpected Advisor/Zabbix configuration: {info}")
        self.token = api.zabbix("user.login", {"username": setup.USER, "password": setup.PASSWORD})
        hosts = self.rpc("host.get", {"filter": {"host": list(self.urls)}, "output": ["hostid", "host"], "selectTags": "extend"})
        if {h["host"] for h in hosts} != self.urls.keys() or any(
                t["tag"] == "depends_on" for h in hosts for t in h["tags"]):
            raise ValueError("Unexpected Zabbix host catalog or dependency tags")
        ids = [h["hostid"] for h in hosts]
        triggers = self.rpc("trigger.get", {"hostids": ids, "output": ["triggerid"], "selectTags": "extend",
                                            "selectHosts": ["host"], "filter": {"status": 0}})
        heap = {h["host"] for t in triggers if {"tag": "advisor.signal", "value": "heap_growth"} in t["tags"] for h in t["hosts"]}
        if heap != self.urls.keys():
            raise ValueError("Missing heap-growth triggers")
        self.triggers = [t["triggerid"] for t in triggers]
        self.health = self.rpc("item.get", {"hostids": ids, "filter": {"key_": "testserver.health"},
                                            "output": ["hostid", "itemid", "value_type"]})
        if {i["hostid"] for i in self.health} != set(ids):
            raise ValueError("Missing health history")
        for host in self.urls:
            s = wait(lambda: self.status(host), 120, host)
            if set(s["downstream"]) != set(SPEC["calls"].get(host, [])) or s["trafficRps"] != SPEC["ingressRps"].get(host, 0):
                raise ValueError("Frozen topology mismatch on " + host)
        stand.sql(AUDIT)
        save(work / (stand.project + ".versions.json"), {"info": info, "images": stand.cli("images", "--format", "json")})

    def rpc(self, method, params):
        return api.zabbix(method, params, self.token)

    def status(self, host):
        return api.http("GET", self.urls[host] + "/chaos/status")

    def clean(self):
        return all(self.status(h)["scenario"]["type"] == "NORMAL" for h in self.urls) and not self.rpc(
            "trigger.get", {"triggerids": self.triggers, "output": ["triggerid"], "filter": {"value": 1}})

    def coverage(self, left, right, *, every_host=False):
        timestamps = [int(left), int(right)]
        counts = {}
        def max_gap(samples):
            stamps = sorted(set(samples))
            return max((b - a for a, b in zip(stamps, stamps[1:])), default=0)
        largest_host_gap = 0
        for item in self.health:
            rows = self.rpc("history.get", {"history": item["value_type"], "itemids": [item["itemid"]],
                "time_from": int(left), "time_till": int(right), "output": ["clock"]})
            counts[item["itemid"]] = len(rows)
            samples = [int(r["clock"]) for r in rows]
            largest_host_gap = max(largest_host_gap, max_gap([int(left), *samples, int(right)]))
            timestamps.extend(samples)
        return min(counts.values()), largest_host_gap if every_host else max_gap(timestamps)

    def warm(self):
        def warmed():
            minimum, gap = self.coverage(time.time() - 960, time.time() - 2, every_host=True)
            return minimum > 0 and gap < 30
        wait(warmed, 2100, "16 minutes of continuous telemetry")

    def snapshot(self, row, end):
        start = row["started"]
        events = self.rpc("event.get", {"source": 0, "object": 0, "objectids": self.triggers,
            "time_from": int(start), "time_till": int(end), "value": 1, "output": ["eventid", "clock", "ns", "r_eventid", "name"],
            "selectHosts": ["host"]})
        events = [e for e in events if start <= int(e["clock"]) + int(e["ns"])*1e-9 <= end]
        eventids = sorted(int(e["eventid"]) for e in events)
        sqlids = "ARRAY[" + ",".join(map(str, eventids)) + "]::bigint[]"
        sql = f"""SELECT COALESCE(json_agg(d ORDER BY d.published,d.seq),'[]') FROM holdout_decisions d
          WHERE events && {sqlids} AND published <= to_timestamp({end});"""
        decisions = json.loads(self.stand.sql(sql)) if events else []
        first, covered = {}, set()
        for d in decisions:
            covered.update(d["events"])
            if d["status"] == "DONE":
                answer = d["answer"]
                first.setdefault(d["id"], {"start": d["start"], "diagnosis": answer["diagnosis"],
                    "suspects": [s["host"] for s in answer["suspects"] if (s.get("hypothesis") or {}).get("location", "SERVICE") == "SERVICE"],
                    "published": d["published"], "completed": answer["completed"], "algorithm": answer["algorithm"]})
        # Membership changes on split. Read it at the same cutoff, including owners with no saved answer.
        membership = f"""WITH owners AS (
            SELECT DISTINCT ON (id) id,start,resolved_at,analysis_status,events FROM holdout_owners
            WHERE sampled <= to_timestamp({end}) ORDER BY id,sampled DESC,seq DESC
          ) SELECT COALESCE(json_agg(owners ORDER BY start,id),'[]') FROM owners WHERE events && {sqlids}"""
        owners = json.loads(self.stand.sql(membership)) if events else []
        settled = all(i["resolved_at"] and i["analysis_status"] in ("DONE", "FAILED") for i in owners)
        row.update(events=events, first=first, owners=owners, decisions=decisions, processed=set(eventids) <= covered and settled,
                   clean=self.clean(), timeTill=utc(end))


def run_case(c, path, pairs, manifest):
    if path.exists():
        row = json.loads(path.read_text())
        if row.get("complete"):
            return row
    else:
        wait(c.clean, 900, "previous episode to close")
        start = time.time()
        row = {"id": "holdout-" + path.name.removesuffix(".result.json"), "project": c.stand.project, "uid": str(uuid.uuid4()),
               "started": start, "timeFrom": utc(start), "duration": SPEC["durationSeconds"] if pairs else 90,
               "faults": [dict(host=h, type=k, durationSeconds=SPEC["durationSeconds"], **SPEC["parameters"].get(k, {})) for h, k in pairs],
               "before": {h:c.stand.restarts(h) for h, k in pairs if k == "CRASH"}, "verified": [], "jar": manifest["advisor"],
               "errors": [], "decisions": [], "first": {}, "events": [], "processed": False, "clean": False}
        save(path, row)  # On resume, never repeat an injection whose response may have been lost.
        def inject(f):
            host = f["host"]
            body = {k:v for k, v in f.items() if k != "host"}
            ack = api.http("POST", c.urls[host] + "/chaos/scenario", dict(body, scenarioId=row["uid"]))
            return ack["type"] == f["type"] and ack["scenarioId"] == row["uid"]
        with ThreadPoolExecutor(max_workers=2) as pool:
            jobs = [(f, pool.submit(inject, f)) for f in row["faults"]]
            for f, job in jobs:
                try:
                    if job.result() and f["type"] != "CRASH":
                        row["verified"].append(f["host"])
                except RETRYABLE as exc:
                    row["errors"].append([utc(time.time()), "inject", type(exc).__name__])
                save(path, row)
    deadline = row["started"] + row["duration"] + 480
    earliest = row["started"] + row["duration"] + (70 if pairs else 0)
    print(row["id"], row["timeFrom"], flush=True)
    complete = False
    recent = False
    while True:
        now = time.time()
        try:
            for host, kind in pairs:
                if host in row["verified"] or kind == "CRASH":
                    continue
                scenario = c.status(host)["scenario"]
                if scenario["type"] == kind and scenario["scenarioId"] == row["uid"]:
                    row["verified"].append(host)
            c.snapshot(row, min(now, deadline))
            recent = time.time() <= deadline + 20
            complete = earliest <= now < deadline and row["clean"] and row["processed"]
        except RETRYABLE as exc:
            row["errors"].append([utc(now), "observe", type(exc).__name__])
        save(path, row)
        if complete or now >= deadline:
            break
        time.sleep(5)
    cutoff = min(time.time(), deadline) - 2
    try:
        for host, before in row["before"].items():
            if c.stand.restarts(host) > before and host not in row["verified"]:
                row["verified"].append(host)
        _, gap = c.coverage(row["started"] - 960, cutoff)
        count, _ = c.coverage(row["started"], cutoff)
    except RETRYABLE as exc:
        row["errors"].append([utc(time.time()), "verify", type(exc).__name__])
        gap, count = None, 0
    row.update(complete=True, rightCensored=not complete, maxSharedHealthGapSeconds=gap,
               valid=all(h in row["verified"] for h, k in pairs) and count >= 2 and gap < 30
               and recent and cutoff - datetime.fromisoformat(row["timeTill"]).timestamp() < 25)
    # Without a successful snapshot this is the planned observation boundary, not a measured result.
    row.setdefault("timeTill", utc(deadline))
    row.setdefault("owners", [])
    save(path, row)
    return row


def run(args):
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    with (work / "run.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        docker = local_docker()
        manifest = {"advisor": args.advisor_sha256.lower(), "testserver": stand_jar_hash(args.test_server),
                    "spec": digest(HERE / "holdout.json"), "socket": docker[0][-1]}
        record = work / "manifest.json"
        if record.exists() and json.loads(record.read_text()) != manifest:
            raise ValueError("This directory contains a different experiment; select another --work")
        for src, name, sha in [(args.candidate, "candidate.jar", manifest["advisor"]),
                               (args.test_server, "test-server.jar", manifest["testserver"])]:
            target = work / name
            if not target.exists():
                tmp = target.with_suffix(".tmp")
                shutil.copyfile(src, tmp)
                if digest(tmp) != sha:
                    raise ValueError("Unexpected SHA-256 for " + name)
                tmp.replace(target)
            if digest(target) != sha:
                raise ValueError("Staged JAR changed: " + name)
        save(record, manifest)
        generation, campaign = 1, None
        rows = []
        for name, pairs in cases():
            path = work / (name + ".result.json")
            row = json.loads(path.read_text()) if path.exists() else {}
            if not row.get("complete"):
                if campaign is None:
                    campaign = Campaign(Stand(work, generation, docker), work)
                    if not row:
                        campaign.warm()
                if row and row["project"] != campaign.stand.project:
                    raise ValueError("Partial case belongs to another stack")
                row = run_case(campaign, path, pairs, manifest)
            rows.append(row)
            if row["rightCensored"] or not row["valid"]:
                # Preserve the old databases for audit. Start a fresh baseline for the next case.
                Stand(work, generation, docker).cli("stop", "--timeout", "10", timeout=120)
                campaign = None
                generation += 1
        if rows and rows[-1]["valid"] and not rows[-1]["rightCensored"]:
            Stand(work, generation, docker).cli("stop", "--timeout", "10", timeout=120)
        write([score(row) for row in rows], work, arms=["live"])


def score(row):
    expected = {f["host"] for f in row["faults"]}
    events = row["events"]
    earliest = min(((int(e["clock"]), int(e["ns"])) for e in events), default=None)
    triggers = {h["host"] for e in events if (int(e["clock"]), int(e["ns"])) == earliest for h in e["hosts"]}
    details = live_answers(row, expected)
    return dict(case=row["id"], topology="holdout", mode={0:"control", 1:"single", 2:"double"}[len(expected)],
                type=";".join(f["type"] for f in row["faults"]), expected=";".join(sorted(expected)),
                project=row["project"], jar=row["jar"], start=row["timeFrom"], end=row.get("timeTill"),
                events=len(events), firstTrigger=";".join(sorted(triggers)),
                firstTriggerHit=len(triggers) == 1 and triggers <= expected, valid=row["valid"],
                rightCensored=row["rightCensored"], **{"live" + k[0].upper() + k[1:]: v for k, v in details.items()})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--candidate", required=True, type=Path)
    parser.add_argument("--advisor-sha256", required=True)
    parser.add_argument("--test-server", required=True, type=Path)
    parser.add_argument("--work", required=True, type=Path)
    os.umask(0o077)
    run(parser.parse_args())
