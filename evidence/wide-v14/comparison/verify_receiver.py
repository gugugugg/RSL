"""Audit paged receiver comparisons. Inputs are saved replay.py SDK views, not hand-built fixtures."""
import argparse
from collections import defaultdict
from pathlib import Path
import json
from verify_v3 import records


def fields(row, *names):
    return {name: row[name] for name in names if name in row}


def cross_check(report_path, data, edges, checks):
    report = json.loads(report_path.read_bytes())
    assert data["runId"] == report["runId"] and data["verdict"] == report["status"]
    timeline = {}
    for e in edges:
        at = e["outputSample"]
        timeline[(at["gt"], at["phase"])] = e["observed"]
    metrics = [r for r in checks if r["mode"] == "report"]
    for r in metrics:
        native, = [m for m in report["metrics"] if all(
            m[k] == r[k] for k in ("trial", "gt", "phase", "source", "mode"))]
        assert native["value"] == r["nativeMetric"] and r["observed"] == timeline[r["gt"], r["phase"]][r["port"]]
    total = 0
    for sample in records(report_path.with_name("observations.json"), "samples"):
        values = timeline.pop((sample["gt"], sample["phase"]), None)
        if values is None:
            continue
        buses = defaultdict(dict)
        for key, level in sample["values"].items():
            if key.endswith("]"):
                name, bit = key[:-1].rsplit("[", 1)
                buses[name][int(bit)] = level
        for name, value in values.items():
            if name in buses:
                lanes = buses[name]
                assert set(lanes) == set(range(len(lanes)))
                raw = sum((1 << i) for i, level in lanes.items() if level > 0)
                total += len(lanes)
            else:
                raw = sample["values"][name] > 0
                total += 1
            assert value == raw
        if not timeline:
            break
    assert not timeline
    return {"outputPinReadings": total, "metrics": len(metrics)}


def verify(path, report_path):
    data = json.loads(path.read_bytes())
    summary, rows = data["comparisonSummary"], data["rows"]
    assert data["verified"] and [x["rowIndex"] for x in rows] == list(range(data["total"]))
    binding = summary["receiverBinding"]
    assert summary["observationPlan"]["status"] == "VERIFIED"
    out = {**fields(data, "runId", "test", "verdict", "total", "verified"), "traceReads": len(data["traces"]),
           **fields(summary, "status", "counts", "receiverBinding", "candidateModelId", "frozenModelId", "sameModel")}
    drives = [r for r in rows if r["kind"] == "drive"]
    for r in drives:
        assert r["paired"] and r["arrivalMatches"] and r["actionIndex"] == r["readback"]["actionIndex"]
        assert r["server"]["seq"] == r["readback"]["requestSeq"] and r["server"]["actionSeq"] == r["readback"]["actionSeq"]
    receivers = [r for r in rows if r["kind"] == "receiverEdge"]
    assert receivers and all(r["status"] == "OBSERVED" for r in receivers)
    assert all(r["receiver"]["clock"] == binding["receiverClock"] for r in receivers)
    if data["verdict"] == "INCONCLUSIVE":
        assert summary["status"] == "PARTIAL" and binding["reason"] == "MISSING_PUBLIC_RECEIVER_MODEL"
        assert all(r["kind"] != "edge" for r in rows)
        out["receiverEdges"] = [fields(r["edge"], "port", "gt", "phase", "seq") for r in receivers]
        return out
    assert data["verdict"] == "PASS" and summary["status"] == "MATCH"
    assert binding["status"] == "VERIFIED" and summary["sameModel"]
    assert len({binding[k] for k in ("publicRequirement", "acceptanceRequirement", "implementationRequirement")}) == 3
    initial = [fields(r, "model", "registerBits", "witness", "status") for r in rows if r["kind"] == "initial"]
    assert len(initial) == 2 and all(r["witness"] == "RECORDED_STORAGE" and r["status"] == "MATCH" for r in initial)
    out["initial"] = initial
    clocks = [r for r in rows if r["kind"] == "edge"]
    checks = [r for r in rows if r["kind"] == "checkpoint"]
    assert clocks and checks and len(clocks) == len(receivers)
    for r in clocks + checks:
        assert r["paired"] and r["status"] == "MATCH"
        assert r["candidateOnReceived"] == r["frozenOnReceived"] == r["ideal"] == r["observed"]
    for r in checks:
        if r["mode"] == "report":
            assert r["metricMatches"] and "nativeMetric" in r
        else:
            assert r["nativeStatus"] == "PASS" and r["expected"] == r["observed"]
    if report_path:
        out["rawCrossCheck"] = cross_check(report_path, data, clocks, checks)
    out["edges"] = []
    for e, receiver in zip(clocks, receivers):
        # The two rows can point at different slots for the same physical event.
        def event(row):
            return {k: v for k, v in row["edge"].items() if k != "evidenceRef"}
        assert event(e) == event(receiver) and e["edgeOnTime"] and not e["changedInputs"]
        linked = [r for r in checks if r["receivedEdgeIndex"] == e["receivedEdgeIndex"]]
        reports = [fields(r, "port", "gt", "nativeMetric", "observed") for r in linked if r["mode"] == "report"]
        out["edges"].append({**fields(e["edge"], "gt", "phase", "port", "seq"),
                             "inputBits": len(receiver["sampledInputs"]), "validFrom": e["outputSample"],
                             "outputs": len(e["observed"]), "checks": len(linked), "reports": reports})
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--reader-kit", required=True)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("views", type=Path, nargs="+")
    p.add_argument("--reports", type=Path, nargs="+", help="Original single-trial R16 reports in the same order as views")
    args = p.parse_args()
    reports = args.reports or [None] * len(args.views)
    output = {"readerKit": args.reader_kit, "records": [verify(path, rep) for path, rep in zip(args.views, reports, strict=True)]}
    args.output.write_text(json.dumps(output, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    for item in output["records"]:
        print(item["runId"], item["verdict"], item["status"], item["total"], item["traceReads"])


if __name__ == "__main__":
    main()
