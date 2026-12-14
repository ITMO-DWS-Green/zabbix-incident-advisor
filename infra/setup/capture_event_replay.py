"""Export observable input for the event replay from local, retained stand databases.

Usage: python3 capture_event_replay.py CAMPAIGN_DIRECTORY OUTPUT_DIRECTORY
The campaign's cases.csv supplies only project names and observation boundaries.
Its labeled matrix is never copied into the input passed to Advisor.
"""
import argparse
import csv
import gzip
import json
import re
import subprocess
import time
from collections import defaultdict
from pathlib import Path


# Observable catalog semantics consumed by Advisor. No experiment labels are needed by either revision.
OBSERVABLE_TAGS = {"advisor", "advisor.derived", "advisor.metric", "advisor.model", "advisor.output", "advisor.signal",
                   "component", "depends_on", "metric", "service", "service_alias", "stand", "team"}
CONTROL_LINE = re.compile(rb"campaign59-|holdout-|\b(?:scenarioId|scenario_id|ground_truth|fault_target)\b"
                          rb"|\bScenario (?:[A-Z0-9_]+ (?:started|finished)|switched to NORMAL)\b")


def dump(project, rows, out, omit_heap=False):
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]+", project):
        raise ValueError(f"Invalid compose project: {project}")
    container = project + "-zabbix-db-1"
    hostnames = sorted(rows[0]["hosts"])
    if not all(re.fullmatch(r"[a-zA-Z0-9_.-]+", h) for h in hostnames):
        raise ValueError("Invalid host in captured catalog")
    control_ids = [re.escape(row["controlId"].encode()) for row in rows if row.get("controlId")]
    private_line = re.compile(b"|".join([CONTROL_LINE.pattern, *control_ids]))
    chosen = ",".join("'" + h + "'" for h in hostnames)
    ps = ["docker", "exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "zabbix", "-d", "zabbix", "-c"]
    cold = subprocess.check_output(["docker", "inspect", "-f", "{{.State.Running}}", container], text=True).strip() == "false"
    if cold:
        subprocess.run(["docker", "start", container], check=True, stdout=subprocess.DEVNULL)
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", container, "pg_isready", "-U", "zabbix"], stdout=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        def select(sql):
            return json.loads(subprocess.check_output([*ps, sql]))
        hosts = select(f"""
          SELECT json_agg(json_build_object('hostid',hostid::text,'host',host,'name',name,
            'tags',(SELECT json_agg(json_build_object('tag',tag,'value',value) ORDER BY tag,value) FROM host_tag ht WHERE ht.hostid=h.hostid),
            'interfaces',(SELECT json_agg(json_build_object('ip',ip,'dns',dns)) FROM interface i WHERE i.hostid=h.hostid))
            ORDER BY host) FROM hosts h WHERE host IN ({chosen})
        """)
        if sorted(h["host"] for h in hosts) != hostnames:
            raise ValueError("Incomplete host catalog in " + project)
        items = select(f"""
          SELECT json_agg(json_build_object('itemid',itemid::text,'hostid',i.hostid::text,'key_',key_,
            'name',i.name,'value_type',value_type,'units',units,'status',i.status,
            'tags',(SELECT json_agg(json_build_object('tag',tag,'value',value) ORDER BY tag,value) FROM item_tag it WHERE it.itemid=i.itemid),
            'hosts',json_build_array(json_build_object('hostid',h.hostid::text,'host',h.host,'name',h.name))) ORDER BY itemid)
          FROM items i JOIN hosts h ON i.hostid=h.hostid WHERE host IN ({chosen}) AND i.status=0
        """)
        keep = [i for i in items if i["value_type"] in (0, 2, 3) or
                {"tag": "component", "value": "logs"} in (i["tags"] or [])]
        queries = []
        trends = []
        for typ, table in enumerate(("history", "history_str", "history_log", "history_uint", "history_text")):
            ids = ",".join(str(int(i["itemid"])) for i in keep if i["value_type"] == typ)
            if not ids:
                continue
            log = ", 'source',source,'severity',severity" if typ == 2 else ""
            queries.append(f"SELECT json_build_object('itemid',itemid::text,'clock',clock,'ns',ns,'value',value::text {log}) FROM {table} WHERE itemid IN ({ids})")
            if typ in (0, 3):
                trends.append(f"SELECT itemid::text,clock,num,value_min,value_avg,value_max FROM {'trends_uint' if typ == 3 else 'trends'} WHERE itemid IN ({ids})")
        archive = out / (project + ".jsonl.gz")
        with gzip.open(archive.with_suffix(".tmp"), "wb", compresslevel=2) as dst:
            with subprocess.Popen([*ps, " UNION ALL ".join(queries)], stdout=subprocess.PIPE) as proc:
                for line in proc.stdout:
                    # Chaos control messages carry the target scenario. Both arms see only service telemetry.
                    if not private_line.search(line):
                        dst.write(line)
                if proc.wait():
                    raise RuntimeError(f"history export failed: {project}")
        archive.with_suffix(".tmp").replace(archive)
        alltrends = select("SELECT coalesce(json_agg(t),'[]') FROM (" + " UNION ALL ".join(trends) + ") t")
        events = select(f"""
          WITH th AS (SELECT DISTINCT f.triggerid,h.host,h.name FROM functions f JOIN items i USING(itemid)
            JOIN hosts h ON h.hostid=i.hostid WHERE h.host IN ({chosen})),
          p AS (SELECT e.* FROM events e WHERE e.source=0 AND e.object=0 AND e.value=1
            AND EXISTS (SELECT 1 FROM th WHERE th.triggerid=e.objectid)),
          timeline AS (
            SELECT e.clock,e.ns,e.value,e.eventid,NULL::bigint AS p_eventid,e.name,e.severity,
              (SELECT json_agg(json_build_object('host',host,'name',name) ORDER BY host) FROM th WHERE triggerid=e.objectid) AS hosts,
              (SELECT json_agg(json_build_object('tag',tag,'value',value) ORDER BY tag,value) FROM event_tag et WHERE et.eventid=e.eventid) AS tags FROM p e
            UNION ALL
            SELECT r.clock,r.ns,r.value,r.eventid,p.eventid,r.name,r.severity,NULL,NULL
            FROM p JOIN event_recovery er USING(eventid) JOIN events r ON r.eventid=er.r_eventid
          ) SELECT coalesce(json_agg(t ORDER BY clock,ns,value,eventid),'[]') FROM timeline t
        """)
        event_ids = {e["eventid"] for e in events if e["value"] == 1}
        for row in rows:
            if not set(row["events"]) <= event_ids:
                raise ValueError("Archive missing recorded events in " + row["id"])
        for entry in [*hosts, *keep, *events]:
            entry["tags"] = [t for t in (entry.get("tags") or []) if t["tag"] in OBSERVABLE_TAGS]
        if omit_heap:
            heap_problems = {e["eventid"] for e in events if e["value"] == 1
                             and {"tag": "advisor.signal", "value": "heap_growth"} in (e["tags"] or [])}
            events = [e for e in events if e["eventid"] not in heap_problems and e["p_eventid"] not in heap_problems]
            for row in rows:
                row["events"] = [event for event in row["events"] if event not in heap_problems]
        manifest = {"name": project, "omitHeapTrigger": omit_heap, "hosts": hosts, "items": keep, "events": events, "trends": alltrends,
                    "cases": [{k: r[k] for k in ("id", "from", "to", "events")} for r in rows]}
        (out / (project + ".json")).write_text(json.dumps(manifest, separators=(",", ":"), ensure_ascii=False))
        print(project, len(rows), "cases", len(events), "events", archive.stat().st_size, "compressed bytes", flush=True)
    finally:
        if cold:
            subprocess.run(["docker", "stop", container], check=True, stdout=subprocess.DEVNULL)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("campaign", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--holdout", type=Path, help="frozen renamed-topology protocol; read *.result.json live cases")
    parser.add_argument("--omit-heap-trigger", action="store_true", help="restore pre-PR trigger set on a fresh stand capture")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    by_project = defaultdict(list)
    if args.holdout:
        hosts = json.loads(args.holdout.read_text())["hosts"]
        windows = sorted((json.loads(p.read_bytes()) for p in args.campaign.glob("*.result.json")), key=lambda r: r["timeFrom"])
        if not windows:
            raise ValueError("No completed holdout windows")
        for ix, obs in enumerate(windows, 1):
            by_project[obs["project"]].append({"id": str(ix), "from": obs["timeFrom"], "to": obs["timeTill"],
                "hosts": hosts, "controlId": obs.get("uid"), "events": [int(e["eventid"]) for e in obs["events"]]})
    else:
        with (args.campaign / "cases.csv").open() as f:
            for ix, case in enumerate(csv.DictReader(f), 1):
                obs = json.loads((args.campaign / case["observation"]).read_text())
                by_project[case["project"]].append({"id": str(ix), "from": obs["startedAt"], "to": obs["endedAt"],
                    "hosts": list(obs["healthHistory"]), "controlId": obs.get("scenarioId"), "events": [int(e["eventid"]) for e in obs["events"]]})
    for project, rows in by_project.items():
        saved = args.output / (project + ".json")
        if saved.exists():
            previous = json.loads(saved.read_bytes())
            bounds = [(r["id"], r["from"], r["to"]) for r in rows]
            old_bounds = [(r["id"], r["from"], r["to"]) for r in previous["cases"]]
            if bounds != old_bounds or previous.get("omitHeapTrigger", False) != args.omit_heap_trigger:
                raise ValueError(f"{saved}: different capture or trigger set; use a new output directory")
        else:
            dump(project, rows, args.output, args.omit_heap_trigger)


if __name__ == "__main__":
    main()
