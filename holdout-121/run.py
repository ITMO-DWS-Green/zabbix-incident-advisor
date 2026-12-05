import datetime as dt
import json
import os
from pathlib import Path
import urllib.parse
import urllib.error
import sys
import time

sys.path.insert(0, str(Path.cwd() / "infra/setup"))
os.environ.update(STAND_URL="http://127.0.0.1:18090", ADVISOR_URL="http://127.0.0.1:18095",
                  ZABBIX_URL="http://127.0.0.1:18070")
import e2e_test as api

ROOT = Path(__file__).parent
TARGETS = {"gateway", "orders", "payments", "database"}
CASES = [
    ("database", "ERRORS_5XX", 105, {"rate": 1.0}, "direct-trigger"),
    ("orders", "ERRORS_4XX", 105, {"rate": 0.6}, "direct-trigger"),
    ("payments", "LATENCY", 110, {"delayMs": 1500}, "direct-trigger"),
    ("gateway", "UNAVAILABLE", 95, {}, "direct-trigger"),
    ("payments", "ERRORS_5XX", 105, {"rate": 0.55}, "direct-trigger"),
    ("database", "ERRORS_4XX", 110, {"rate": 0.7}, "direct-trigger"),
    ("orders", "LATENCY", 110, {"delayMs": 1600}, "direct-trigger"),
    ("database", "UNAVAILABLE", 95, {}, "direct-trigger"),
    ("gateway", "ERRORS_5XX", 110, {"rate": 0.25}, "direct-trigger"),
    ("database", "HANG", 105, {"delayMs": 3500}, "direct-or-cascade"),
    ("payments", "ERRORS_4XX", 105, {"rate": 0.6}, "direct-trigger"),
    ("orders", "ERRORS_5XX", 105, {"rate": 0.5}, "direct-trigger"),
    ("payments", "UNAVAILABLE", 95, {}, "direct-trigger"),
    ("gateway", "LATENCY", 110, {"delayMs": 1600}, "direct-trigger"),
    ("orders", "HANG", 105, {"delayMs": 4000}, "direct-or-cascade"),
    ("payments", "CRASH", 20, {}, "brief-may-miss"),
    ("database", "LOG_FLOOD", 75, {"intensity": 25}, "coverage-probe"),
    ("gateway", "CPU_LOAD", 75, {"intensity": 1}, "coverage-probe"),
    ("payments", "LATENCY", 90, {"delayMs": 250}, "negative-control"),
    ("gateway", "TRAFFIC_ONLY", 80, {"rps": 15}, "negative-control"),
]

def utc(ts=None):
    return dt.datetime.fromtimestamp(time.time() if ts is None else ts, dt.timezone.utc).isoformat(timespec="milliseconds")

def stamp(s):
    return dt.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()

def save(name, value):
    path = ROOT / name
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2))
    tmp.replace(path)

def wait(description, fn, max_seconds, interval=5):
    deadline = time.monotonic() + max_seconds
    last_error = None
    while time.monotonic() < deadline:
        try:
            if value := fn():
                return value
        except (OSError, RuntimeError, ValueError) as exc:
            last_error = str(exc)
        time.sleep(interval)
    raise RuntimeError(f"{description}: timeout ({last_error or 'condition unmet'})")

def statuses():
    data = api.http("GET", api.STAND + "/chaos/status/all")
    return {r["service"]: r for r in data if isinstance(r, dict) and "service" in r}

def normal(rows):
    return set(rows) == TARGETS and all(r.get("reachable") and r.get("scenario", {}).get("type") == "NORMAL"
                                       for r in rows.values())

def compact(rows):
    return {name: {"reachable": row.get("reachable"), "scenario": row.get("scenario"),
                   "stats": row.get("stats"), "trafficRps": row.get("trafficRps"), "uptimeSeconds": row.get("uptimeSeconds")}
            for name, row in rows.items()}

def trigger_ids(auth):
    hosts = api.zabbix("host.get", {"filter":{"host": sorted(TARGETS)}, "output":["hostid", "host"]}, auth)
    if {h["host"] for h in hosts} != TARGETS:
        return []
    return [t["triggerid"] for t in api.zabbix("trigger.get",
            {"hostids":[h["hostid"] for h in hosts], "output":["triggerid"], "filter":{"status":0}}, auth)]

def triggers_clear(auth, ids):
    return not api.zabbix("trigger.get", {"triggerids":ids, "output":["triggerid"], "filter":{"value":1}}, auth)

def events(auth, ids, started, end):
    return api.zabbix("event.get", {"objectids":ids, "source":0, "object":0, "value":1,
                      "time_from":int(started), "time_till":int(end),
                      "output":["eventid","objectid","clock","ns","name","r_eventid","severity"],
                      "selectHosts":["host"],"sortfield":"eventid"}, auth)

def incidents(before, started, end, collected_events):
    event_ids = {str(e["eventid"]) for e in collected_events}
    rows = api.advisor("/api/incidents?limit=1000")
    selected = []
    for row in rows:
        at = stamp(row["startedAt"])
        if row["id"] in before or not started - 1 <= at <= end + 1:
            continue
        detail = api.advisor("/api/incidents/" + row["id"])
        attached = {str(p["eventId"]) for p in detail["problems"]} | {str(row["problemEventId"])}
        if not attached.intersection(event_ids):
            continue
        selected.append({"summary":row, "details":detail})
    return selected

def main():
    save("cases.json", CASES)
    print("Waiting for isolated setup", flush=True)
    info = wait("Advisor and Zabbix ready", lambda: api.advisor("/api/info").get("zabbixVersion")
                and api.advisor("/api/info"), 450)
    auth = wait("Zabbix login", lambda: api.zabbix("user.login", {"username":"Admin","password":"zabbix"}), 100)
    ids = wait("Four stand hosts configured", lambda: trigger_ids(auth), 120)
    wait("Healthy stand", lambda: normal(statuses()) and triggers_clear(auth, ids), 240)
    print(f"Waiting for 6 min of healthy history. Analysis delay: {info['analysisDelaySeconds']} s.", flush=True)
    baseline = time.time()
    while time.time() - baseline < 360:
        if not normal(statuses()) or not triggers_clear(auth, ids):
            baseline = time.time()
        time.sleep(10)
    run_id = "eval20-" + dt.datetime.now(dt.timezone.utc).strftime("%Y%m%d-%H%M%S")
    save("run.json", {"runId":run_id, "startedAt":utc(), "advisorInfo":info, "triggerIds":ids})
    rows = []
    for index, (target, kind, duration, params, expectation) in enumerate(CASES, 1):
        try:
            result = one(index, run_id, target, kind, duration, params, expectation, auth, ids)
            rows.append(result)
            save("results.json", rows)
            tops = [i["summary"]["topSuspect"] for i in result["incidents"]]
            print(f"END {index:02} {utc()} events={len(result['events'])} analyses={len(tops)} top={tops}", flush=True)
        except Exception as exc:
            save("interrupted.json", {"index":index, "error":repr(exc), "at":utc()})
            raise
    print(f"FINISHED {run_id} ({len(rows)} cases)", flush=True)

def one(index, run_id, target, kind, duration, params, expectation, auth, ids):
    wait("Prior triggers recovered", lambda: normal(statuses()) and triggers_clear(auth, ids), 280)
    before_status = statuses()
    before = {i["id"] for i in api.advisor("/api/incidents?limit=1000")}
    scenario = f"{run_id}-{index:02}"
    query = "?" + urllib.parse.urlencode({"target":target})
    started = time.time()
    result = {"case":index, "target":target, "type":kind, "duration":duration, "params":params,
              "expectation":expectation, "scenarioId":scenario, "startedAt":utc(started),
              "baseline":compact(before_status), "samples":[]}
    print(f"START {index:02} {utc()} {target} {kind} {params} {duration}s", flush=True)
    restore_traffic = kind == "TRAFFIC_ONLY"
    end_fault = started + duration
    try:
        try:
            if restore_traffic:
                result["applied"] = api.http("PUT", api.STAND + "/chaos/traffic" + query, params)
            else:
                result["applied"] = api.http("POST", api.STAND + "/chaos/scenario" + query,
                                             {"type":kind, "durationSeconds":duration, "scenarioId":scenario, **params})
        except (OSError, ValueError) as exc:
            result["applyError"] = repr(exc)
            # CRASH can close the HTTP connection while the stand restarts the process.
            if kind != "CRASH":
                actual = statuses().get(target, {})
                if restore_traffic and actual.get("trafficRps") != params["rps"]:
                    raise
                if not restore_traffic and actual.get("scenario", {}).get("type") != kind:
                    raise
        while time.time() < end_fault:
            try:
                result["samples"].append({"at":utc(), "services":compact(statuses())})
            except (OSError, ValueError) as exc:
                result["samples"].append({"at":utc(), "error":repr(exc)})
            save("active.json", result)
            time.sleep(max(0, min(10, end_fault - time.time())))
    finally:
        if restore_traffic:
            api.http("PUT", api.STAND + "/chaos/traffic" + query, {"rps":before_status[target]["trafficRps"]})
    if kind == "CRASH":
        result["crashObserved"] = any(not (s.get("services",{}).get(target) or {}).get("reachable")
           or ((s.get("services",{}).get(target) or {}).get("uptimeSeconds") is not None
               and s["services"][target]["uptimeSeconds"] < before_status[target]["uptimeSeconds"])
           for s in result["samples"])
    result["faultEndedAt"] = utc(end_fault)
    # Allow a rolling trigger to settle and the default 60s delayed analysis to finish.
    min_end = started + duration + (65 if kind == "CRASH" else 75)
    max_end = started + duration + 210
    processed = False
    while time.time() < max_end:
        try:
            through = time.time()
            zrows = events(auth, ids, started, through)
            matches = incidents(before, started, through, zrows)
            normal_now = normal(statuses())
            clear = triggers_clear(auth, ids)
            event_ids = {str(e["eventid"]) for e in zrows}
            attached = {str(p["eventId"]) for item in matches for p in item["details"]["problems"]}
            processed = event_ids <= attached and all(i["summary"]["analysisStatus"] in {"DONE","FAILED"} for i in matches)
            if through >= min_end and normal_now and clear and processed:
                break
        except (OSError, RuntimeError, ValueError):
            pass
        time.sleep(8)
    through = time.time()
    result["events"] = events(auth, ids, started, through)
    result["incidents"] = incidents(before, started, through, result["events"])
    result["fullyProcessed"] = processed
    result["cleanRecovery"] = normal(statuses()) and triggers_clear(auth, ids)
    try:
        result["evaluation"] = api.advisor("/api/evaluation?" + urllib.parse.urlencode({"scenarioId":scenario}))
    except (OSError, ValueError) as exc:
        result["evaluationError"] = repr(exc)
    result["endedAt"] = utc(through)
    return result

if __name__ == "__main__":
    main()
