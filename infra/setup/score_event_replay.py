"""Score paired outputs once per injection, with labels kept outside both replays."""
import argparse
import csv
import json
import re
from datetime import datetime, timezone
from pathlib import Path


def load_results(folder):
    observations = {}
    for part in sorted(folder.glob("*.json")):
        for record in json.loads(part.read_text()):
            if record["id"] in observations:
                raise ValueError(f"Duplicated window {record['id']} in {folder}")
            observations[record["id"]] = record["episodes"]
    return observations


def instant_key(value):
    # PostgreSQL may serialize its session offset. datetime keeps six digits but JVM timestamps have nine.
    timestamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if timestamp.tzinfo is None:
        raise ValueError(f"Missing UTC offset: {value}")
    fraction = re.search(r"T\d{2}:\d{2}:\d{2}\.(\d{1,9})", value)
    nanos = int(fraction.group(1).ljust(9, "0")) if fraction else 0
    return timestamp.astimezone(timezone.utc).replace(microsecond=0), nanos


def answers(incidents, expected, event_count):
    primary = (incidents[0]["first"] if incidents else None) or {}
    top = primary.get("top") or ""
    responses = [i["first"] for i in incidents if i["first"]]
    all_sources = {a["top"] for a in responses if a["top"]}
    # All simultaneous publications must agree to count as a unique first named source.
    published = set()
    if responses:
        earliest = min(instant_key(a["published"]) for a in responses)
        published = {a["top"] or "" for a in responses if instant_key(a["published"]) == earliest}
    if not event_count:
        status = "no_event"
    elif not incidents:
        status = "no_incident"
    elif not primary:
        status = "no_analysis"
    elif not top:
        status = "abstain"
    else:
        status = "correct" if top in expected else "wrong"
    return dict(top=top, top3=";".join(primary.get("top3", [])), outcome=status, ids=len(incidents),
                published=";".join(sorted(published)), publishedHit=len(published) == 1 and published <= expected,
                sources=";".join(sorted(all_sources)), both=bool(expected) and expected <= all_sources,
                exactSet=bool(expected) and expected == all_sources)


def trigger_data(folder):
    result = {}
    for part in sorted(folder.glob("*.json")):
        capture = json.loads(part.read_text())
        problems = {e["eventid"]: e for e in capture["events"] if e["value"] == 1}
        for window in capture["cases"]:
            if window["id"] in result:
                raise ValueError(f"Duplicated case {window['id']}")
            events = sorted((problems[k] for k in window["events"]), key=lambda e: (e["clock"], e["ns"], e["eventid"]))
            first = (events[0]["clock"], events[0]["ns"]) if events else None
            initial_hosts = {h["host"] for e in events if (e["clock"], e["ns"]) == first for h in e["hosts"]}
            result[window["id"]] = (len(events), ";".join(sorted(initial_hosts)))
    return result


def prepare(campaign, baseline, candidate, extended_input=None, extended_results=None):
    matrix = {c["id"]: c for c in json.loads((campaign / "matrix.json").read_text())["cases"]}
    with (campaign / "cases.csv").open() as f:
        cases = list(csv.DictReader(f))
    data = {"main": load_results(baseline), "pr": load_results(candidate)}
    supplemental = {}
    if extended_input is not None:
        supplemental = trigger_data(extended_input)
        data["full"] = load_results(extended_results)
    ids = {str(i) for i in range(1, len(cases) + 1)}
    if any(obs.keys() != ids for obs in data.values()) or (extended_input is not None and supplemental.keys() != ids):
        raise ValueError("Both runs must contain exactly the same complete set of case IDs.")
    results = []
    for ix, c in enumerate(cases, 1):
        m = matrix[c["case"]]
        expected = {f["host"] for f in m["faults"]}
        base = dict(case=c["case"], topology=c["topology"], mode=c["mode"], type=c["types"], expected=c["expected"],
                    injections=json.dumps(m["faults"], separators=(",", ":"), sort_keys=True),
                    start=c["started"], end=c["ended"], project=c["project"], rightCensored=c["rightCensored"],
                    events=int(c["events"]), firstTrigger=c["firstTrigger"],
                    firstTriggerHit=c["firstTriggerHit"] == "True", liveTop=c["firstTop"], liveTop3=c["top3"],
                    liveOutcome=c["classification"], livePublished=c["earliestPublishedSource"],
                    livePublishedHit=c["earliestPublishedCorrect"] == "True", liveSources=c["initialSources"],
                    liveIds=int(c["incidents"]), liveBoth=c["allExpected"] == "True", liveExactSet=c["exactInitialSet"] == "True")
        for arm, obs in data.items():
            count = base["events"]
            if arm == "full":
                count, first = supplemental[str(ix)]
                base.update(fullEvents=count, fullFirstTrigger=first, fullFirstTriggerHit=first in expected)
            for k, v in answers(obs[str(ix)], expected, count).items():
                base[arm + k[0].upper() + k[1:]] = v
        results.append(base)
    return results


def statistics(label, rows, arm):
    def col(k): return [r[arm + k] for r in rows]
    top1 = [r[arm + "Top"] in set(r["expected"].split(";")) for r in rows]
    trigger = [r.get(arm + "FirstTriggerHit", r["firstTriggerHit"]) for r in rows]
    return [label, arm, len(rows), sum(top1),
            sum(r["expected"] in r[arm + "Top3"].split(";") for r in rows),
            *[col("Outcome").count(k) for k in ("wrong", "abstain", "no_event", "no_analysis", "no_incident", "invalid")],
            sum(col("PublishedHit")), sum(t and not f for t, f in zip(top1, trigger)),
            sum(f and not t for t, f in zip(top1, trigger)), sum(n > 1 for n in col("Ids"))]


def write(cases, out, *, arms=None):
    out.mkdir(parents=True, exist_ok=True)
    with (out / "cases.csv").open("w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=cases[0].keys(), lineterminator="\n")
        w.writeheader()
        w.writerows(cases)
    if arms is None:
        arms = ["live", "main", "pr"] + (["full"] if "fullEvents" in cases[0] else [])
    singles = [r for r in cases if r["mode"] == "single"]
    groups = {"all": singles}
    for key in ("topology", "type"):
        for name in sorted({r[key] for r in singles}):
            groups[name] = [r for r in singles if r[key] == name]
    with (out / "summary.csv").open("w", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(["group", "arm", "n", "top1", "top3", "wrong", "abstain", "no_event", "no_analysis",
                    "no_incident", "invalid", "published_correct", "gained_vs_trigger", "lost_vs_trigger", "fragmented"])
        for group, rows in groups.items():
            for arm in arms:
                w.writerow(statistics(group, rows, arm))
    with (out / "paired.csv").open("w", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(["from", "to", "group", "n", "both_right", "gained", "lost", "both_missed"])
        for arm in (a for a in arms if a not in ("main", "live")):
            for group, rows in groups.items():
                pairs = [(r["mainOutcome"] == "correct", r[arm + "Outcome"] == "correct") for r in rows]
                w.writerow(["main", arm, group, len(rows), pairs.count((True, True)), pairs.count((False, True)),
                            pairs.count((True, False)), pairs.count((False, False))])
    for arm in arms:
        print(statistics("all", singles, arm))
        print("doubles:", [(r["topology"], r[arm + "Sources"]) for r in cases if r["mode"] == "double"])
        print("healthy alarm windows:", sum(r[arm + "Ids"] > 0 for r in cases if r["mode"] == "control"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("campaign", "baseline", "candidate", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--with-heap-events", nargs=2, type=Path, metavar=("INPUT", "RESULTS"))
    args = parser.parse_args()
    write(prepare(args.campaign, args.baseline, args.candidate, *(args.with_heap_events or [])), args.output)


if __name__ == "__main__":
    main()
