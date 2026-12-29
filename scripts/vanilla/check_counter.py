"""Read the declared trial and its native observations without modifying either."""
import csv
import json
import sys
from pathlib import Path


def read(directory, name):
    return json.loads((directory / name).read_text(encoding="utf-8-sig"))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def word(sample):
    return sum(1 << bit for bit in range(4) if sample["values"][f"count[{bit}]"] > 0)


def check(directory):
    trace = read(directory, "observations.json")
    plan = read(directory, "scenario.json")
    report = read(directory, "report.json")
    identifiers = ("specId", "designId", "profileId", "candidateId", "runId")
    require(all(trace[key] == report[key] for key in identifiers) and plan["specId"] == trace["specId"],
            "Trace, report and specification are from different runs")
    require(len(trace["trials"]) == len(plan["trials"]) == 1, "Expected one continuous trial")
    trial = trace["trials"][0]
    spec = plan["trials"][0]
    require(trial["id"] == spec["id"] and trial["duration"] == spec["duration"]
            and trial["warmup"] == spec["warmup"], "Mismatched trial")

    times = range(-spec["warmup"], spec["duration"] + 1)
    samples = trial["samples"]
    require([(s["gt"], s["phase"]) for s in samples] == [(gt, phase) for gt in times for phase in ("pre", "post")],
            "Missing or duplicated sample boundary")
    pre = {s["gt"]: s for s in samples if s["phase"] == "pre"}
    post = {s["gt"]: s for s in samples if s["phase"] == "post"}
    requested = {"clk": 0, "reset": 0}
    rising = []
    for gt in times:
        for sample in (pre[gt], post[gt]):
            if sample["phase"] == "post":
                for action in spec["actions"]:
                    if action["gt"] == gt:
                        requested[action["port"]] = action["data"]["value"]
            require(all(sample["values"][name] == sample["drivers"][name] == value
                        for name, value in requested.items()), f"Driver mismatch at {gt} {sample['phase']}")
        if pre[gt]["values"]["clk"] == 0 and post[gt]["values"]["clk"] == 15:
            rising.append(gt)
    require(rising == list(range(0, 253, 12)), "Missing or unexpected input edges")

    rows = []
    old = 0
    for i, edge in enumerate(rising):
        reset = post[edge]["values"]["reset"]
        require(all(post[t]["values"]["reset"] == reset for t in range(edge - 2, edge + 3)),
                f"Reset changed during setup or hold at {edge}")
        require(all(pre[t]["values"]["reset"] == reset for t in range(edge - 1, edge + 3)),
                f"Reset changed between actions at {edge}")
        target = 0 if reset else (old + 1) % 16
        next_edge = rising[i + 1] if i + 1 < len(rising) else None
        end = next_edge if next_edge is not None else spec["duration"]
        require(end - edge >= 12, f"Short period at {edge}")
        window = [s for s in samples if edge + 8 <= s["gt"] <= end
                  and not (s["gt"] == next_edge and s["phase"] == "post")]
        require(window and all(word(s) == target for s in window), f"Invalid output window after {edge}")
        require(word(pre[edge]) == old, f"Lost state before {edge}")
        first = next(t for t in range(edge, end + 1) if word(pre[t]) == target)
        rows.append(dict(edgeGt=edge, reset=reset, old=old, expected=target, validFromGt=edge + 8,
                         firstObservedGt=first, lastGt=end, lastPhase="pre" if next_edge else "post",
                         samples=len(window), status="PASS"))
        old = target
    require([row["expected"] for row in rows] == [0, *range(1, 16), 0, 1, 2, 3, 0, 1],
            "Reset, wraparound or hold stimulus is absent")

    # The producer satisfies its contract at e+8. A consumer sampling there needs the word earlier.
    edge = next(row["edgeGt"] for row in rows if row["old"] == 7 and row["expected"] == 8)
    deadline = edge + 8
    transitions = []
    current = word(post[deadline - 1])
    require(current == 7, "Expected old word 0111 immediately before the transition")
    for event in trial["events"]:
        port = event.get("port") or ""
        if event["kind"] == "power" and event["gt"] == deadline and port.startswith("count["):
            bit = int(port[6:-1])
            require((current >> bit) & 1 == (event["before"] > 0), "Inconsistent wire event order")
            current = (current & ~(1 << bit)) | (int(event["after"] > 0) << bit)
            transitions.append(dict(seq=event["seq"], port=port, word=current))
    require(len(transitions) == 4 and current == word(pre[deadline]) == 8, "Missing carry events")
    receivers = []
    for at in (deadline, deadline + 2):
        values = [word(pre[gt]) for gt in range(at - 2, at + 1)]
        status = "PASS" if values == [8, 8, 8] else "FAIL"
        receivers.append(dict(sampleGt=at, setupGt=2, firstGt=at - 2, values=values, status=status))
    require([item["status"] for item in receivers] == ["FAIL", "PASS"], "Expected short-setup counterexample")
    with (directory / "clock-windows.tsv").open("w", encoding="utf-8", newline="") as file:
        writer = csv.DictWriter(file, fieldnames=rows[0].keys(), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    result = {key: trace[key] for key in identifiers}
    result.update(status="PASS", originalReport=report["status"], inputBoundaries=len(samples),
                  risingEdges=len(rows), outputBoundaries=sum(r["samples"] for r in rows),
                  setupGt=2, holdGt=2, validAfterGt=8, minPeriodGt=12,
                  transition=dict(edgeGt=edge, boundaryGt=deadline, before=7, after=8, events=transitions),
                  downstreamSetup=receivers, lastPostGt=spec["duration"], finalWord=word(post[spec["duration"]]))
    (directory / "clock-review.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    check(Path(sys.argv[1] if len(sys.argv) > 1 else "evidence/03/counter"))
