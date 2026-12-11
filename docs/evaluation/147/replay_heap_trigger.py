"""Re-evaluate the shipped Zabbix heap trigger on archived samples. Run with the stand-eval directory as argument."""
import csv
import gzip
import json
import sys
from collections import defaultdict, deque
from datetime import datetime
from pathlib import Path


def intervals(samples, start, end):
    recent = deque()
    prior = deque()
    pending = deque()
    peaks = deque()
    before_recent = deque()
    result = []
    opened = None
    for clock, value in sorted(samples):
        if clock > end:
            break
        recent.append((clock, value))
        pending.append((clock, value))
        before_recent.append((clock, value))
        while before_recent and before_recent[0][0] <= clock - 20:
            peaks.append(before_recent.popleft())
        while peaks and peaks[0][0] <= clock - 140:
            peaks.popleft()
        while pending and pending[0][0] <= clock - 30:
            prior.append(pending.popleft())
        while prior and prior[0][0] <= clock - 90:
            prior.popleft()
        while recent and recent[0][0] <= clock - 20:
            recent.popleft()
        if clock < start or not prior or not recent:
            continue
        high = max(v for _, v in prior)
        problem = len(prior) >= 9 and len(recent) >= 4 and high > 0 and min(v for _, v in recent) > 1.35 * high
        if opened is None and problem:
            opened = clock
        elif (opened is not None and not problem and len(recent) >= 4 and peaks
              and max(v for _, v in recent) < min(1.10 * high, 0.90 * max(v for _, v in peaks))):
            result.append((opened, clock))
            opened = None
    if opened is not None:
        result.append((opened, None))
    return result


def main(root):
    writer = csv.writer(sys.stdout, lineterminator="\n")
    writer.writerow(["case", "host", "open_seconds_after_injection", "close_seconds_after_injection"])
    cases = json.loads((root / "matrix.json").read_text())["cases"]
    for case in cases:
        attempts = (root / "observations" / case["id"]).glob("*.json")
        observation = json.loads(max(attempts, key=lambda p: int(p.stem)).read_text())
        start = datetime.fromisoformat(observation["startedAt"]).timestamp()
        end = datetime.fromisoformat(observation["endedAt"]).timestamp()
        by_host = defaultdict(list)
        with gzip.open(root / "telemetry" / (case["id"] + ".csv.gz"), "rt") as source:
            for row in csv.DictReader(source):
                if row["metric"] == "testserver.heap":
                    by_host[row["host"]].append((int(row["clock"]), float(row["value"])))
        assert by_host, f"{case['id']}: missing input samples"
        for host, samples in sorted(by_host.items()):
            for opened, closed in intervals(samples, start, end):
                writer.writerow([case["id"], host, int(opened - start), "" if closed is None else int(closed - start)])


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        plateau = [(t, 100 if t < 100 else 200) for t in range(0, 600, 5)]
        assert intervals(plateau, 0, 599) == [(115, None)]
        assert intervals(plateau + [(t, 100) for t in range(600, 680, 5)], 0, 679) == [(115, 615)]
        assert not intervals([(t, 100 + t % 20) for t in range(0, 600, 5)], 0, 599)
    else:
        main(Path(sys.argv[1]))
