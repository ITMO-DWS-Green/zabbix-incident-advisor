"""Score live PR and paired main/PR replays of the frozen, renamed holdout topology."""
import argparse
import json
from collections import Counter
from pathlib import Path

from score_event_replay import answers, instant_key, load_results, trigger_data, write


def live_answers(window, expected):
    """Vote using owners at cutoff even when their first analysis is pending or failed."""
    episodes = []
    cutoff = instant_key(window["timeTill"])
    for owner in sorted(window["owners"], key=lambda item: (instant_key(item["start"]), item["id"])):
        first = window["first"].get(owner["id"])
        answer = None
        if first and instant_key(first["published"]) <= cutoff:
            answer = {"published": first["published"], "top": (first["diagnosis"] or {}).get("source"),
                      "top3": list(dict.fromkeys(first["suspects"]))[:3]}
        episodes.append({"first": answer})
    result = answers(episodes, expected, len(window["events"]))
    if not window.get("valid", True):
        result.update(top="", top3="", outcome="invalid", published="", publishedHit=False,
                      sources="", both=False, exactSet=False)
    return result


def run(protocol, campaign, fixed_input, baseline, candidate):
    plan = json.loads(protocol.read_bytes())
    windows = sorted((json.loads(p.read_bytes()) for p in campaign.glob("*.result.json")), key=lambda r: r["timeFrom"])
    if any(not w.get("complete", True) for w in windows):
        raise ValueError("Holdout contains unfinished windows")
    if len({w["jar"] for w in windows}) != 1:
        raise ValueError("Holdout contains multiple candidate builds")
    required = Counter({((h, f),): 1 for h in plan["hosts"] for f in plan["singleFaults"]})
    required[()] = plan["healthyIntervals"]
    required[tuple(sorted(tuple(x.split("/")) for x in plan["doubleFault"]))] = 1
    observed = Counter(tuple(sorted((f["host"], f["type"]) for f in w["faults"])) for w in windows)
    for w in windows:
        for fault in w["faults"]:
            parameters = plan["parameters"].get(fault["type"], {})
            expected = {"host": fault["host"], "type": fault["type"], "durationSeconds": plan["durationSeconds"], **parameters}
            if fault != expected:
                raise ValueError(f"{w['id']}: injection parameters differ from the frozen plan")
    if observed != required:
        raise ValueError(f"Holdout differs from frozen plan; missing {required - observed}, excess {observed - required}")
    captures = [json.loads(p.read_bytes()) for p in fixed_input.glob("*.json")]
    if not captures or not all(c.get("omitHeapTrigger") for c in captures):
        raise ValueError("Both paired arms must use the recorded stream with the new heap trigger removed")
    if any({"tag": "advisor.signal", "value": "heap_growth"} in (e.get("tags") or []) for c in captures for e in c["events"]):
        raise ValueError("New trigger labels present in the baseline stream")
    bounds = {w["id"]: (w["from"], w["to"]) for c in captures for w in c["cases"]}
    first_events = trigger_data(fixed_input)
    main, pr = load_results(baseline), load_results(candidate)
    ids = {str(i) for i in range(1, len(windows) + 1)}
    if set(main) != ids or set(pr) != ids or set(bounds) != ids:
        raise ValueError("Incomplete paired measurements")
    rows = []
    for ix, w in enumerate(windows, 1):
        key = str(ix)
        if bounds[key] != (w["timeFrom"], w["timeTill"]):
            raise ValueError(f"Observation window mismatch: {key}")
        expected = {f["host"] for f in w["faults"]}
        mode = {0: "control", 1: "single", 2: "double"}[len(w["faults"])]
        events = sorted(w["events"], key=lambda e: (int(e["clock"]), int(e["ns"]), int(e["eventid"])))
        first = (events[0]["clock"], events[0]["ns"]) if events else None
        original_trigger = {h["host"] for e in events if (e["clock"], e["ns"]) == first for h in e["hosts"]}
        old_n, old_trigger = first_events[key]
        row = dict(case=w["id"], topology="holdout", mode=mode, type=";".join(f["type"] for f in w["faults"]),
                   expected=";".join(sorted(expected)), injections=json.dumps(w["faults"], separators=(",", ":"), sort_keys=True),
                   start=w["timeFrom"], end=w["timeTill"], project=w["project"], jar=w["jar"], clean=w["clean"],
                   processed=w["processed"], valid=w.get("valid", True), rightCensored=w.get("rightCensored", False),
                   events=old_n, firstTrigger=old_trigger, firstTriggerHit=old_trigger in expected,
                   liveEvents=len(events), liveFirstTrigger=";".join(sorted(original_trigger)),
                   liveFirstTriggerHit=len(original_trigger) == 1 and original_trigger <= expected)
        for arm, score in (("live", live_answers(w, expected)), ("main", answers(main[key], expected, old_n)),
                           ("pr", answers(pr[key], expected, old_n))):
            if not row["valid"]:
                score.update(top="", top3="", outcome="invalid", publishedHit=False, both=False, exactSet=False)
            for field, value in score.items():
                row[arm + field[0].upper() + field[1:]] = value
        rows.append(row)
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("protocol", "campaign", "fixed_input", "baseline_results", "candidate_results", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    write(run(args.protocol, args.campaign, args.fixed_input, args.baseline_results, args.candidate_results),
          args.output, arms=["main", "pr", "live"])
