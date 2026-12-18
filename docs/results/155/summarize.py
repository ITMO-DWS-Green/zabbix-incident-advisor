"""Recompute the acceptance table from checked-in observations. Python 3.11+, offline."""
import csv
import json
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import datetime
from itertools import product
from math import ceil
from pathlib import Path
from statistics import median

ROOT = Path(__file__).resolve().parent
MAIN = ("cascade-database", "payments-errors-then-crash", "two-incidents")
EXTRA = "all-fault-types"
CONTROL = "control"
SCHEDULE = (CONTROL, *MAIN) * 4 + (EXTRA,)
STAND = {"gateway", "orders", "payments", "database"}
CASCADE_INJECTIONS = ("LATENCY", "ERRORS_5XX", "CRASH")
# test-server ScenarioType.faultType. Keep the more specific injection as well.
LABEL_TYPES = {
    "ERRORS_5XX": "ERROR_BURST", "ERRORS_4XX": "ERROR_BURST", "LOG_FLOOD": "ERROR_BURST",
    "LATENCY": "LATENCY_SPIKE", "CRASH": "SERVICE_DOWN", "UNAVAILABLE": "SERVICE_DOWN",
    "CPU_LOAD": "RESOURCE_LEAK", "MEMORY_LEAK": "RESOURCE_LEAK",
}


def instant(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def seconds(end, start):
    if not end or not start:
        return None
    return (instant(end) - instant(start)).total_seconds()


def distribution(values):
    times = sorted(v for v in values if v is not None)
    if not times:
        return {"n": 0}
    return {"n": len(times), "median": round(median(times), 3),
            "p95": round(times[ceil(0.95 * len(times)) - 1], 3),
            "max": round(times[-1], 3), "within180": sum(0 <= v <= 180 for v in times)}


def predictions(answer):
    if not answer:
        return "MISSING", []
    diagnosis = answer["diagnosis"]
    kind = diagnosis["kind"]
    if kind in ("PATH", "INSUFFICIENT_DATA"):
        return kind, []
    ranked = list(dict.fromkeys(s["host"] for s in answer["suspects"] if s["location"] == "SERVICE"))
    if kind == "SERVICE":
        assert ranked and ranked[0] == diagnosis["source"]
    else:
        assert kind == "ALTERNATIVES"
    return kind, ranked


def by_id(items, key):
    index = {x[key]: x for x in items}
    assert len(index) == len(items), f"Duplicate {key}"
    return index


def check_parts(run):
    """Validate a lossless concatenation of incident inputs, never of scores."""
    snapshot = run["snapshot"]
    parts = run.get("parts")
    if not parts:
        assert snapshot["id"]
        return snapshot["id"]
    assert snapshot["id"] is None
    assert snapshot["partIds"] == [x["id"] for x in parts]
    assert len(set(snapshot["partIds"])) == len(parts)
    labels = by_id(snapshot["labels"], "faultId")
    assert set(labels) == {x["faultId"] for part in parts for x in part["labels"]}
    start = instant(snapshot["from"])
    for part in parts:
        assert instant(part["from"]) == start < instant(part["to"])
        assert all(part[k] == snapshot[k] for k in ("methodologyVersion", "algorithmVersion", "scope"))
        assert all(labels[x["faultId"]] == x for x in part["labels"])
        assert all(start <= instant(i["startedAt"]) < instant(part["to"]) for i in part["incidents"])
        start = instant(part["to"])
    assert start == instant(snapshot["to"])
    assert snapshot["incidents"] == [i for part in parts for i in part["incidents"]]
    return "|".join(snapshot["partIds"])


def expected_cascade(playbook, step, calls):
    """Classify the planned fault independently of detection, grouping and answers."""
    if playbook not in MAIN:
        return None
    target = step["target"]
    has_caller = any(host != target and target in deps for host, deps in calls.items())
    return step["scenario"]["type"] in CASCADE_INJECTIONS and has_caller


def timely(hit, delay):
    return hit and delay is not None and 0 <= delay <= 180


def evaluate(run, steps, calls):
    snapshot = run["snapshot"]
    ids = check_parts(run)
    assert snapshot["methodologyVersion"] == "time-overlap-v3"
    assert snapshot["algorithmVersion"] == "advisor-diagnosis-v2"
    assert set(run["health"]["healthSamples"]) == STAND
    assert run["health"]["maxSharedGapSeconds"] < 30 and min(run["health"]["healthSamples"].values()) > 1
    assert sum(h["markers"] for h in run["health"]["logs"]) == 0
    assert instant(snapshot["from"]) < instant(snapshot["to"])
    events = defaultdict(list)
    for event in sorted(run["events"], key=lambda e: (e["opened"], int(e["eventId"]))):
        events[event["incidentId"]].append(event)
    incidents = by_id(snapshot["incidents"], "id")
    assert set(events) <= set(incidents) | {None}
    answers = defaultdict(list)
    for answer in sorted(run["answers"], key=lambda a: a["seq"]):
        if answer["status"] == "DONE":
            answers[answer["id"]].append(answer)
    for uid, incident in incidents.items():
        assert events[uid], f"{uid}: no captured events"
        assert abs(seconds(incident["startedAt"], events[uid][0]["opened"])) < 0.000002
        if incident["analysisStatus"] == "DONE":
            assert answers[uid] and answers[uid][0]["completedAt"] == incident["firstCompletedAt"], uid
            assert answers[uid][-1]["completedAt"] == incident["completedAt"], uid

    labels = sorted(snapshot["labels"], key=lambda item: instant(item["start"]))
    report = snapshot["report"]
    rows = by_id(report["rows"], "faultId")
    assert set(rows) == set(by_id(labels, "faultId"))
    assert report["faults"] == len(labels)
    if run["playbook"] == CONTROL:
        assert not labels and seconds(snapshot["to"], snapshot["from"]) == 180
        return []
    scenario = run["start"]["scenarioId"]
    assert run["finish"]["scenarioId"] == scenario and not run["finish"]["running"]
    assert run["finish"]["stepsDone"] == len(labels)
    assert all(item["scenarioId"] == scenario for item in labels)
    if run["playbook"] == MAIN[1]:
        assert run["restarts"]["payments"] == 1
    live = by_id(run["live"]["rows"], "faultId") if "live" in run else {}
    if "live" in run:
        assert set(live) == set(rows)
    else:
        assert run["liveError"] == 413
    used = {"advisor": set(), "baseline": set()}
    results = []
    for label, step in zip(labels, steps, strict=True):
        cascade = expected_cascade(run["playbook"], step, calls)
        injection = step["scenario"]["type"]
        assert (label["source"], label["type"]) == (step["target"], LABEL_TYPES[injection])
        assert instant(snapshot["from"]) <= instant(label["start"]) < instant(label["end"])
        assert seconds(snapshot["to"], label["end"]) >= 125
        row = rows[label["faultId"]]
        expected = label["source"]
        assert row["expectedSource"] == expected and row["scenarioId"] == scenario
        baseline = row["triggerBaseline"]
        uid, bid = row["incidentId"], baseline["incidentId"]
        latest = live.get(label["faultId"])
        if latest:
            assert latest["incidentId"] == uid and latest["triggerBaseline"]["incidentId"] == bid
            assert latest["triggerBaseline"]["source"] == baseline["source"]
        for method, selected in (("advisor", uid), ("baseline", bid)):
            if selected:
                assert selected not in used[method] and selected in incidents
                used[method].add(selected)
                t = incidents[selected]["startedAt"] if method == "advisor" else events[selected][0]["opened"]
                assert seconds(t, label["start"]) >= 0 and seconds(t, label["end"]) < 120
        first = answers[uid][0] if uid else None
        # Observed spread is an audit field only. A missed incident still counts.
        first_ids = set(first["events"]) if first else set()
        observed = {h for e in run["events"] if int(e["eventId"]) in first_ids for h in e["hosts"]}
        kind, ranked = predictions(first)
        top = ranked[0] if ranked else None
        opening = events[uid][0] if uid else {}
        completed = first["completedAt"] if first else None
        trigger = events[bid][0]["opened"] if bid else None
        candidates = sorted({h for e in events[bid] if e["opened"] == trigger for h in e["hosts"]}) if bid else []
        source = candidates[0] if len(candidates) == 1 else None
        order = list(dict.fromkeys(h for e in events[bid] for h in e["hosts"])) if bid else []
        assert source == baseline["source"], (scenario, source, baseline)
        ready_sec = seconds(completed, label["start"])
        trigger_sec = seconds(trigger, label["start"])
        results.append(dict(run=run["index"], playbook=run["playbook"], scenarioId=scenario,
            snapshotIds=ids, faultId=label["faultId"], injection=injection,
            type=label["type"], expected=expected,
            start=label["start"], end=label["end"], incidentId=uid, match=row["matchStatus"],
            firstRevision=first["revision"] if first else None, kind=kind, firstTop=top,
            firstTop3="|".join(ranked[:3]), top1=top == expected, top3=expected in ranked[:3],
            completedAt=completed, readySec=ready_sec,
            eventToReadySec=seconds(completed, opening.get("opened")),
            eventToCommentSec=seconds(opening.get("commentAt"), opening.get("opened")),
            zabbixIncidentId=bid, zabbixEventId=events[bid][0]["eventId"] if bid else None,
            zabbixTop=source, firstHosts="|".join(candidates), zabbixHit=source == expected,
            zabbixSec=trigger_sec,
            zabbixHosts="|".join(order[:3]), zabbixHostsHit=expected in order[:3],
            liveAvailable=latest is not None, liveTop=latest["predictedSource"] if latest else None,
            liveRank=latest["rankOfExpected"] if latest else None,
            snapshotTop=row["predictedSource"], snapshotRank=row["rankOfExpected"],
            expectedCascade=cascade, firstDoneHosts="|".join(sorted(observed)),
            timelyTop1=timely(top == expected, ready_sec), timelyTrigger=timely(source == expected, trigger_sec)))
    assert report["baseline"]["top1"] == sum(x["zabbixHit"] for x in results)
    assert report["baseline"]["top3"] == report["baseline"]["top1"]
    assert report["advisor"]["top1"] == sum(x["snapshotRank"] == 1 for x in results)
    assert report["advisor"]["top3"] == sum(x["snapshotRank"] in (1, 2, 3) for x in results)
    return results


def stats(rows):
    confident = [x for x in rows if x["kind"] == "SERVICE"]
    named = [x for x in rows if x["zabbixTop"]]
    return dict(n=len(rows), top1=sum(x["top1"] for x in rows), top3=sum(x["top3"] for x in rows),
                kinds=dict(Counter(x["kind"] for x in rows)),
                covered=sum(x["kind"] in ("SERVICE", "ALTERNATIVES") for x in rows),
                confident=len(confident), wrongConfident=sum(not x["top1"] for x in confident),
                ready=distribution(x["readySec"] for x in rows),
                eventToReady=distribution(x["eventToReadySec"] for x in rows),
                comment=distribution(x["eventToCommentSec"] for x in rows),
                timely=sum(x["timelyTop1"] for x in rows),
                trigger=sum(x["zabbixHit"] for x in rows), named=len(named),
                amongFirstHosts=sum(x["expected"] in x["firstHosts"].split("|") for x in rows),
                wrongTrigger=sum(not x["zabbixHit"] for x in named),
                triggerTimes=distribution(x["zabbixSec"] for x in rows),
                timelyTrigger=sum(x["timelyTrigger"] for x in rows),
                threeHosts=sum(x["zabbixHostsHit"] for x in rows),
                liveN=sum(x["liveAvailable"] for x in rows),
                liveTop1=sum(x["liveRank"] == 1 for x in rows),
                liveTop3=sum(x["liveRank"] in (1, 2, 3) for x in rows),
                snapshotTop1=sum(x["snapshotRank"] == 1 for x in rows),
                snapshotTop3=sum(x["snapshotRank"] in (1, 2, 3) for x in rows))


def load_runs():
    runs = [json.loads(p.read_bytes()) for p in sorted((ROOT / "runs").glob("*.json"))]
    assert tuple(run["playbook"] for run in runs) == SCHEDULE
    by_id([part for run in runs for part in run.get("parts", [run["snapshot"]])], "id")
    by_id([run["start"] for run in runs if run["start"]], "scenarioId")
    by_id([event for run in runs for event in run["events"]], "eventId")
    by_id([inc for run in runs for inc in run["snapshot"]["incidents"]], "id")
    previous = None
    for i, run in enumerate(runs, 1):
        assert run["index"] == i
        snapshot = run["snapshot"]
        assert not previous or instant(snapshot["from"]) >= previous
        previous = instant(snapshot["to"])
    return runs


def cascade_stats(rows):
    metrics = stats(rows)
    keys = ("n", "timely", "top1", "top3", "timelyTrigger", "ready", "wrongConfident", "confident")
    return {**{k: metrics[k] for k in keys},
            "multiHostFirstDone": sum("|" in r["firstDoneHosts"] for r in rows)}


def summary(runs, results):
    controls = [run for run in runs if run["playbook"] == CONTROL]
    combined = {"controls": dict(n=len(controls), events=sum(len(r["events"]) for r in controls),
                                 incidents=sum(len(r["snapshot"]["incidents"]) for r in controls))}
    groups = {"main": MAIN, **{name: (name,) for name in (*MAIN, EXTRA)}}
    for key, names in groups.items():
        rows = [r for r in results if r["playbook"] in names]
        group = [run for run in runs if run["playbook"] in names]
        ids = {i["id"] for run in group for i in run["snapshot"]["incidents"]}
        combined[key] = dict(stats(rows), incidents=len(ids), events=sum(len(r["events"]) for r in group),
                             matches=dict(Counter(x["match"] for x in rows)),
                             noTriggerPair=sum(not x["zabbixIncidentId"] for x in rows),
                             extraIds=sorted(ids - {x["incidentId"] for x in rows}),
                             extraTriggerIds=sorted(ids - {x["zabbixIncidentId"] for x in rows}))
    cascades = [r for r in results if r["expectedCascade"] is True]
    combined["cascades"] = {
        "total": cascade_stats(cascades),
        "byInjection": {kind: cascade_stats([r for r in cascades if r["injection"] == kind])
                        for kind in CASCADE_INJECTIONS},
    }
    combined["nonCascades"] = cascade_stats([r for r in results if r["expectedCascade"] is False])
    return combined


def write_csv(name, rows):
    with (ROOT / name).open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def attribution(run, event, labels, memory):
    """Use only the injection timeline and the observed symptoms, never the answer."""
    hosts = set(event["hosts"])
    if not hosts & STAND:
        return "external", []
    assert len(hosts) == 1
    t = event["opened"]
    candidates = [i for i, label in enumerate(labels)
                  if seconds(t, label["start"]) >= 0 and seconds(t, label["end"]) < 120]
    if not candidates:
        return "outside", []
    if run["playbook"] == MAIN[0]:
        return "single_cascade", [0]
    second = seconds(t, labels[1]["start"]) >= 0
    if run["playbook"] == MAIN[1]:
        return ("after_restart", [1]) if second else ("before_restart", [0])
    if not second:
        return "before_heap_injection", [0]
    if "gateway" not in hosts or event["signal"] == "server_errors":
        return ("database_chain", [0]) if 0 in candidates else ("unrelated", [])
    if event["signal"] == "heap_growth":
        return "heap_growth", [1]
    if (event["signal"] == "advisor.log.new_signatures_5m" and memory["first"]
            and 0 <= seconds(t, memory["first"]) <= 30):
        return "heap_log", [1]
    return "ambiguous", candidates


def grouping(runs):
    with (ROOT / "memory-log.csv").open(encoding="utf-8") as stream:
        memory = by_id(list(csv.DictReader(stream)), "scenarioId")
    records, totals = [], Counter()
    for run in runs:
        if run["playbook"] not in MAIN:
            continue
        labels = sorted(run["snapshot"]["labels"], key=lambda x: instant(x["start"]))
        evidence = memory.get(run["start"]["scenarioId"])
        certain, uncertain = set(), []
        for e in run["events"]:
            why, choices = attribution(run, e, labels, evidence)
            uid = e["incidentId"]
            assert all(i < len(labels) for i in choices)
            records.append(dict(run=run["index"], eventId=e["eventId"], opened=e["opened"],
                                hosts="|".join(e["hosts"]), signal=e["signal"], incidentId=uid, rule=why,
                                possibleFaultIds="|".join(labels[i]["faultId"] for i in choices)))
            if uid and why == "ambiguous":
                uncertain.append([None] + [(uid, i) for i in choices])
            elif uid and choices:
                certain.add((uid, choices[0]))
        # Each disputed signal can be unrelated, or belong to one candidate fault.
        # Minima and maxima are evaluated separately for each criterion.
        bounds = []
        for option in product(*uncertain):
            pairs = certain.union(x for x in option if x is not None)
            shared = {uid for uid, count in Counter(u for u, i in pairs).items() if count > 1}
            merged = len({i for uid, i in pairs if uid in shared})
            split = sum(count > 1 for count in Counter(i for uid, i in pairs).values())
            bounds.append((merged, split))
        for key, counts in zip(("merged", "split"), zip(*bounds), strict=True):
            totals[key] += min(counts)
            totals[key + "Max"] += max(counts)
            if run["playbook"] == MAIN[2]:
                totals["two_" + key] += min(counts)
                totals["two_" + key + "Max"] += max(counts)
    return records, dict(totals)


def main():
    if not __debug__:
        raise SystemExit("Run without -O so validation is enabled")
    if sys.argv[1:] not in ([], ["--replay"]):
        raise SystemExit("usage: summarize.py [--replay]")
    runs = load_runs()
    if "--replay" in sys.argv:
        for run in runs:
            snapshot = run["snapshot"]
            inputs = {k: snapshot[k] for k in ("from", "to", "labels", "incidents")}
            result = subprocess.check_output(["java", "-cp", ".:BOOT-INF/classes:BOOT-INF/lib/*", "Evaluate"],
                                             input=json.dumps(inputs), text=True)
            assert json.loads(result) == snapshot["report"], run["index"]
    env = json.loads((ROOT / "environment.json").read_bytes())
    results = [row for run in runs
               for row in evaluate(run, env["playbooks"].get(run["playbook"]), env["stand"]["calls"])]
    combined = summary(runs, results)
    assert combined["main"]["n"] == 20 and combined[EXTRA]["n"] == 7
    events, combined["grouping"] = grouping(runs)
    write_csv("events.csv", events)
    write_csv("faults.csv", results)
    (ROOT / "summary.json").write_text(json.dumps(combined, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
