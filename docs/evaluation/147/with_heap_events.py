"""Add transitions of the candidate's Zabbix trigger to continuous recorded heap samples."""
import argparse
import gzip
import json
from collections import defaultdict
from datetime import datetime
from pathlib import Path

from replay_heap_trigger import intervals


def project(manifest, out):
    capture = json.loads(manifest.read_text())
    source = manifest.with_suffix(".jsonl.gz").resolve()
    if any({"tag": "advisor.signal", "value": "heap_growth"} in (e.get("tags") or []) for e in capture["events"]):
        raise ValueError("Capture already contains heap trigger events")
    hosts = {h["hostid"]: h for h in capture["hosts"]}
    heap = {i["itemid"]: hosts[i["hostid"]] for i in capture["items"] if i["key_"] == "testserver.heap"}
    if len(heap) != len(hosts):
        raise ValueError(f"{manifest}: incomplete heap catalog")
    points = defaultdict(list)
    with gzip.open(source, "rt") as history:
        for line in history:
            r = json.loads(line)
            if r["itemid"] in heap:
                points[r["itemid"]].append((r["clock"], r["ns"], float(r["value"])))
    if set(points) != set(heap):
        raise ValueError("Missing heap samples")
    next_id = max((e["eventid"] for e in capture["events"]), default=0) + 1
    generated = []
    for itemid in sorted(points):
        samples = sorted(points[itemid])
        subsecond = {t: ns for t, ns, _ in samples}
        if len(subsecond) != len(samples):
            raise ValueError("Multiple heap measurements in one second; need subsecond ordering")
        host = heap[itemid]
        timestamps = [(t, v) for t, _, v in samples]
        for opened, closed in intervals(timestamps, samples[0][0], samples[-1][0]):
            eid = next_id
            next_id += 1
            tags = list(host.get("tags") or []) + [
                {"tag": "service", "value": host["host"]},
                {"tag": "advisor.signal", "value": "heap_growth"},
                {"tag": "metric", "value": "testserver.heap"},
            ]
            generated.append({"clock": opened, "ns": subsecond[opened], "eventid": eid, "value": 1,
                              "name": host["host"] + ": устойчивый рост занятой кучи JVM", "severity": 2,
                              "hosts": [{"host": host["host"], "name": host["name"]}], "tags": tags})
            if closed is not None:
                generated.append({"clock": closed, "ns": subsecond[closed], "eventid": next_id, "value": 0, "p_eventid": eid})
                next_id += 1
    capture["events"].extend(generated)
    for window in capture["cases"]:
        start = datetime.fromisoformat(window["from"]).timestamp()
        end = datetime.fromisoformat(window["to"]).timestamp()
        window["events"].extend(e["eventid"] for e in generated if e["value"] == 1
                                and start <= e["clock"] + e["ns"] * 1e-9 <= end)
    (out / manifest.name).write_text(json.dumps(capture, ensure_ascii=False, separators=(",", ":")))
    history = out / source.name
    if not history.exists():
        history.symlink_to(source)
    print(capture["name"], len(generated), "modeled transitions")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    for manifest in sorted(args.input.glob("*.json")):
        project(manifest, args.output)


if __name__ == "__main__":
    main()
