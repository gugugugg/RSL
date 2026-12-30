"""Read-only SDK replay. Only the named members of a prototype ZIP are copied to the scratch project."""
from pathlib import Path
import argparse
import json
import os
import shutil
import sys
import zipfile


def legacy(archive, scratch, prefix):
    files = {"report.json", "scenario.json", "candidate.rsbp", "installation.json", "observations.json",
             "history.rsev", "evidence.rsi", "profile.json", "execution.json", "reservation.json",
             "acceptance.json", "tick-usage.json"}
    project = scratch / "import"
    with zipfile.ZipFile(archive) as z:
        choices = [s for s in z.namelist() if f"/worlds/trials/run-{prefix}" in s and s.endswith("/report.json")]
        if len(choices) != 1:
            raise ValueError(choices)
        start = choices[0].removesuffix("report.json")
        run = start.strip("/").split("/")[-1]
        out = project / "out" / "runs" / run
        out.mkdir(parents=True, exist_ok=True)
        for f in files:
            if start + f in z.namelist():
                with z.open(start + f) as src, (out / f).open("wb") as dst:
                    shutil.copyfileobj(src, dst)
    return project, run


def inspect(client, project, report):
    def page(**options):
        return client.design_diagnose(project, report, view="explain", section="comparison", limit=31, **options)
    first = current = page()
    summary = first["comparisonSummary"]
    rows = list(first["comparison"])
    while current.get("next") is not None:
        current = page(offset=current["next"], page_ref=first["pageRef"])
        assert current["comparisonSummary"] == summary and current["total"] == first["total"]
        rows.extend(current["comparison"])
    assert [row["rowIndex"] for row in rows] == list(range(first["total"]))
    assert first["viewVersion"] == 2 and first["verified"] is True
    traces = []
    for row in [summary.get("firstDifference"), summary.get("firstCheckpointDifference"),
                summary.get("firstArrivalDifference"), summary.get("firstEventGap"),
                next((r for r in rows if r.get("kind") == "drive" and r.get("paired")), None),
                next((r for r in rows if r.get("kind") == "edge"), None),
                *(r for r in rows if r.get("kind") == "receiverEdge")]:
        if not row:
            continue
        for where in [row, row.get("edge", {}), row.get("observedEdge", {}), row.get("server", {}),
                      row.get("readback", {}), row.get("previousMatch", {}), row.get("before", {}), row.get("after", {})]:
            if not isinstance(where, dict):
                continue
            ref = where.get("evidenceRef")
            if ref is None or any(x["evidenceRef"] == ref for x in traces):
                continue
            result = client.call("trace_read", project=os.fspath(project), report=report, view="evidence", evidenceRef=ref)
            record, = result["records"]
            assert result["verified"] and result["trial"] == row["trial"]
            if "seq" in where:
                assert all(where[k] == record[k] for k in ("gt", "phase", "seq", "world"))
            elif "requestSeq" in where:
                assert all(where[k] == record[k] for k in ("requestSeq", "actionSeq", "requestedPort", "status"))
            elif row["kind"] == "checkpoint":
                assert where["gt"] == record["gt"] and where["phase"] == record["phase"]
            traces.append({"evidenceRef": ref, "kind": result["recordKind"],
                           **{k: record[k] for k in ("gt", "phase", "seq", "requestSeq", "actionSeq", "actionIndex", "port") if k in record}})
    return {**{k: first[k] for k in ("runId", "verdict", "test", "total", "viewVersion", "verified")},
            "comparisonSummary": summary, "traces": traces, "rows": rows}


def compact(data):
    def portable(x):
        if isinstance(x, dict):
            return {k: portable(v) for k, v in x.items() if k != "evidenceRef"}
        if isinstance(x, list):
            return [portable(v) for v in x]
        return x
    summary = data["comparisonSummary"]
    result = {k: v for k, v in data.items() if k not in ("rows", "comparisonSummary")}
    for k in ("status", "counts", "observationPlan", "receiverBinding", "candidateModelId", "frozenModelId", "sameModel",
              "firstDifference", "firstArrivalDifference", "firstCheckpointDifference", "firstUnresolved", "firstEventGap"):
        if k in summary:
            if k == "firstCheckpointDifference" and summary[k] == summary.get("firstDifference"):
                continue
            result[k] = summary[k]
    edges = [r for r in data["rows"] if r["kind"] == "edge"]
    if edges:
        result["receivedReferenceEdges"] = sum("candidateOnReceived" in r for r in edges)
        result["frozenReferenceEdges"] = sum("frozenOnReceived" in r for r in edges)
    receivers = [r for r in data["rows"] if r["kind"] == "receiverEdge"]
    if receivers:
        result["receiverEdges"] = [{"clock": r["receiver"]["clock"], "gt": r["gt"], "phase": r["phase"],
                                    **{k: r[k] for k in ("edge", "sampledInputs", "outputsStatus") if k in r}}
                                   for r in receivers]
    subscriptions = [r for r in data["rows"] if r["kind"] == "subscription"]
    if subscriptions:
        result["subscriptions"] = []
        for r in subscriptions:
            cuts = r.get("preview", {}).get("ranges", [])
            pins = next((c["total"] for c in cuts if c["field"] == "/pins"), len(r["pins"]))
            result["subscriptions"].append({**{k: r[k] for k in ("trial", "channel", "source", "planned", "observability")},
                                            "pinCount": pins, "missing": r["missing"]})
        drives = [r for r in data["rows"] if r["kind"] == "drive" and r.get("paired")]
        recorded = [r for r in drives if r.get("binding") == "RECORDED_ACTION_INDEX"]
        for r in recorded:
            assert r["actionIndex"] == r["server"]["actionIndex"] == r["readback"]["actionIndex"]
            assert r["server"]["actionSeq"] == r["readback"]["actionSeq"]
            assert r["server"]["seq"] == r["readback"]["requestSeq"]
        result["verifiedActionIndices"] = len(recorded)
        result["outputChecks"] = [{k: r[k] for k in ("trial", "planCheckIndex", "port", "gt", "expected", "ideal",
                                    "candidateOnReceived", "frozenOnReceived", "observed", "status") if k in r}
                                  for r in data["rows"] if r["kind"] == "checkpoint"]
    return portable(result)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--kit", required=True, type=Path)
    p.add_argument("--java", default="java")
    p.add_argument("--classes", type=Path)
    p.add_argument("--scratch", required=True, type=Path)
    p.add_argument("--prototype-zip", type=Path)
    p.add_argument("--runs", nargs="*", default=[], help="Run ID prefixes inside the prototype ZIP")
    p.add_argument("--project", type=Path)
    p.add_argument("--reports", nargs="*", default=[])
    p.add_argument("--summary", type=Path, help="Write compact readback records without host-bound references")
    args = p.parse_args()
    kit = args.kit.resolve()
    sys.path.insert(0, str(kit / "sdk" / "python"))
    from rsl import Client
    cp = str(kit / "tools" / "lib" / "*")
    if args.classes:
        cp = str(args.classes.resolve()) + os.pathsep + cp
    command = [args.java, "-Xmx2300m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
               "-Dfile.encoding=UTF-8", "-cp", cp, "dev.rsl.tools.Main"]
    scratch = args.scratch.resolve()
    scratch.mkdir(parents=True, exist_ok=True)
    with Client(command, mcp=True) as client:
        results = []
        targets = [(args.project.resolve(), run) for run in args.reports]
        targets.extend(legacy(args.prototype_zip, scratch, prefix) for prefix in args.runs)
        for project, report in targets:
            data = inspect(client, project, report)
            dest = scratch / (data["runId"] + ".json")
            dest.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            results.append(compact(data))
            s = data["comparisonSummary"]
            print(data["runId"], data["verdict"], s["status"], s["counts"], flush=True)
        if args.summary:
            args.summary.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
