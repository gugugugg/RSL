"""Audit the legacy series with its original raw timestamps, without modifying any samples."""
from pathlib import Path
import copy, json, sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from protocol import read, same
from workloads import at_origin
from decisions import pairs


def audit(base):
    plan = read(base / "fixed/local/plan.json")
    assert read(base / "locked.json")["task"] == "legacy"
    for pair in pairs(plan):
        rows = [read(base / slot["id"] / "row.json") for slot in pair]
        before, after = [], []
        timeline = []
        for row in rows:
            assert row["state"] == "OK"
            run = base / row["id"] / "project/out/runs" / row["runId"]
            report = read(run / "report.json")
            trial, = read(run / "observations.json")["trials"]
            origin = trial["nativeT0"]
            assert origin == row["origins"][0]["nativeT0"]
            initial = row["signature"]
            before.append(initial)
            changed = copy.deepcopy(initial)
            changed["diagnostics"] = at_origin(report["diagnostics"], origin)
            after.append(changed)
            times = []
            for diag in report["diagnostics"]:
                for event in diag.get("upstreamPath", []):
                    if "nativeTime" in event:
                        times.append(dict(nativeTime=event["nativeTime"], nativeT0=origin,
                                          relative=event["nativeTime"]-origin, gt=event["gt"]))
            assert times and all(t["relative"] == t["gt"] for t in times)
            timeline.append({"arm":row["id"], "runId":row["runId"], "timestamps":times})
        yield {"pair":pair[0]["pair"], "originallyEqual":same(*before),
               "equalWithRelativeDiagnosticTimes":same(*after), "arms":timeline}


if __name__ == "__main__":
    result = list(audit(Path(sys.argv[1])))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if not all(p["equalWithRelativeDiagnosticTimes"] for p in result):
        raise SystemExit(1)
