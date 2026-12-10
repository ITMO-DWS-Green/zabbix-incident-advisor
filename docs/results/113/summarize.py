"""Summarize the #15 time-overlap-v2 development snapshots without running Advisor."""
import json
import re
from collections import Counter
from decimal import Decimal
from math import ceil
from pathlib import Path
from statistics import median


def seconds(duration):
    match = re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?", duration)
    hours, minutes, secs = (Decimal(value or "0") for value in match.groups())
    return 3600 * hours + 60 * minutes + secs


def summarize(directory):
    suite = json.loads((directory / "suite.json").read_text())
    rows = []
    seen_incidents = set()
    outside_fault_windows = set()
    baseline_outside_fault_windows = set()
    workloads = []
    cascade = []
    for run in suite["playbooks"]:
        name = run["playbook"]
        scenario = run["scenarioId"]
        snapshot = json.loads((directory / f"{name}.snapshot.json").read_text())
        if snapshot["methodologyVersion"] != "time-overlap-v2" or snapshot["id"] != run["snapshotId"]:
            raise ValueError(f"Unexpected snapshot for {scenario}")
        report = snapshot["scenarioMetrics"][scenario]
        metrics = [row for row in snapshot["report"]["rows"] if row["scenarioId"] == scenario]
        if metrics != run["scenarioReport"]["rows"]:
            raise ValueError(f"Runner and snapshot rows differ for {scenario}")
        label_ids = {label["faultId"] for label in snapshot["labels"] if label["scenarioId"] == scenario}
        if (len(metrics) != run["expectedLabels"]
                or label_ids != {row["faultId"] for row in metrics}
                or any(row["scenarioId"] != scenario for row in metrics)):
            raise ValueError(f"Invalid scenario membership for {scenario}")
        selected = [row["incidentId"] for row in metrics if row["matchStatus"] == "MATCHED"]
        if seen_incidents.intersection(selected) or len(selected) != len(set(selected)):
            raise ValueError(f"Incident counted twice in {scenario}")
        seen_incidents.update(selected)
        outside_fault_windows.update(snapshot["report"]["outsideWindowIncidentIds"])
        baseline_outside_fault_windows.update(snapshot["report"]["baselineOutsideWindowIncidentIds"])
        workloads.append({"playbook": name, "scenario": scenario, "advisor": report["advisor"],
                          "firstTrigger": report["baseline"]})
        rows.extend(metrics)
        if name == "cascade-database":
            cascade.extend(metrics)

    ranks = [row["rankOfExpected"] for row in rows]
    matched = sum(row["matchStatus"] == "MATCHED" for row in rows)
    named = [row for row in rows if row["outcome"] == "ANSWERED" and row["predictedSource"]]
    elapsed = sorted(seconds(row["timeToAnswer"]) for row in rows if row["timeToAnswer"])
    baseline_elapsed = sorted(seconds(row["triggerBaseline"]["timeToTrigger"]) for row in rows
                              if row["triggerBaseline"]["timeToTrigger"])

    def timing(values):
        if not values:
            return {"count": 0, "medianSeconds": None, "p95Seconds": None}
        return {"count": len(values), "medianSeconds": str(median(values)),
                "p95Seconds": str(values[ceil(len(values) * 0.95) - 1])}

    return {
        "faults": len(rows),
        "matched": matched,
        "outcomes": dict(Counter(row["outcome"] for row in rows)),
        "top1": sum(rank == 1 for rank in ranks),
        "top3": sum(rank is not None and rank <= 3 for rank in ranks),
        "firstTriggerCorrect": sum(row["triggerBaseline"]["correct"] is True for row in rows),
        "namedLeader": len(named),
        "correctNamedLeader": sum(row["predictedSource"] == row["expectedSource"] for row in named),
        "wrongNamedLeader": sum(row["predictedSource"] != row["expectedSource"] for row in named),
        "outsideFaultWindowIncidentIds": sorted(outside_fault_windows),
        "baselineOutsideFaultWindowIncidentIds": sorted(baseline_outside_fault_windows),
        "firstTriggerTiming": timing(baseline_elapsed),
        "readyTiming": timing(elapsed),
        "cascadeTop1Within180Seconds": {
            "count": sum(row["rankOfExpected"] == 1 and bool(row["timeToAnswer"])
                         and seconds(row["timeToAnswer"]) <= 180 for row in cascade),
            "total": len(cascade),
        },
        "workloads": workloads,
    }


if __name__ == "__main__":
    directory = Path(__file__).resolve().parent / "development"
    print(json.dumps(summarize(directory), ensure_ascii=False, indent=2))
