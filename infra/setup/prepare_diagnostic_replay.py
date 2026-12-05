"""Prepare an offline replay from isolated stand captures without passing fault labels to Advisor.

Input: captures/{history,items}-{old,a,b,c}.{csv,json}, eval20/results.json,
eval30/results.json, eval30/topologies.json. History columns: itemid,clock,ns,value.
"""
import argparse
import csv
import gzip
import json
from pathlib import Path
import re

MARKER = re.compile(r"\bScenario (?:[A-Z0-9_]+ (?:started|finished)|switched to NORMAL)\b")


def load(path):
    return json.loads(path.read_text())


def export_group(key, rows, dependencies, captures, output):
    items = load(captures / f"items-{key}.json")
    numeric = {item["itemid"] for item in items if item["valueType"] in (0, 3)}
    logs = {item["itemid"] for item in items if item["valueType"] == 2}
    keep = numeric | logs
    cases = []
    for row in rows:
        number = row["case"]
        if key == "old":
            expected = [] if row["expectation"] == "negative-control" else [row["target"]]
            # Both original runs were affected by a shared monitoring outage. The
            # clean repeats had no trigger and contribute coverage only.
            corrected_repeat = number in (18, 19)
        else:
            c = row["config"]
            expected = sorted({f["host"] for f in c["faults"]}) if c["intent"] != "control" else []
            corrected_repeat = False
        incidents = []
        for bundle in [] if corrected_repeat else row["incidents"]:
            detail = bundle["details"]
            incident = {k: v for k, v in detail.items() if k not in ("feedback", "analysis")}
            incident["analysisStatus"] = "PENDING"
            # Replay at the recorded cutoff. No incremental diagnosis is reused
            # from either version when processing the same history.
            cutoff = ((detail.get("analysis") or {}).get("episode") or {}).get("loadWindow", {}).get("to")
            if cutoff is None:
                cutoff = detail["resolvedAt"] or row["endedAt"]
            incidents.append({"incident": incident, "cutoff": cutoff})
        first = None
        if row["events"] and not corrected_repeat and len(row["events"][0]["hosts"]) == 1:
            first = row["events"][0]["hosts"][0]["host"]
        cases.append({"id":number, "expected":expected, "firstTrigger":first, "incidents":incidents})

    (output / f"input-{key}.json").write_text(json.dumps({
        "name":key, "dependencies":dependencies, "items":[i for i in items if i["itemid"] in keep], "cases":cases
    }, ensure_ascii=False))
    with (captures / f"history-{key}.csv").open(newline="") as src, gzip.open(
            output / f"history-{key}.jsonl.gz", "wt", encoding="utf-8") as dst:
        for row in csv.DictReader(src):
            iid = row["itemid"]
            if iid not in keep or iid in logs and MARKER.search(row["value"]):
                continue
            dst.write(json.dumps({"itemid":iid, "clock":int(row["clock"]), "ns":int(row["ns"]),
                                  "value":row["value"]}, ensure_ascii=False, separators=(",", ":")) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("captures", "eval20", "eval30", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    old = load(args.eval20 / "results.json")
    new = load(args.eval30 / "results.json")
    topology = load(args.eval30 / "topologies.json")
    for key in ("old", "a", "b", "c"):
        graph = topology["a" if key == "old" else key]
        deps = {host: neighbors if graph["configured"] else [] for host, neighbors in graph["map"].items()}
        rows = old if key == "old" else [r for r in new if r["group"] == key]
        export_group(key, rows, deps, args.captures, args.output)


if __name__ == "__main__":
    main()
