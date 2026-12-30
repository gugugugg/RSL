"""D1. Reopen archived members and exercise the read-only selection through the Python client."""
from pathlib import Path
from tempfile import TemporaryDirectory
import argparse
import copy
import json
import os
import shutil
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[3]
MACHINES = ROOT / "六台机器"
LAB = ROOT / ".lab/wide14/diagnosis"
FIELD = "unverifiedRequirements"
FILES = ("report.json", "scenario.json", "candidate.rsbp", "observations.json", "history.rsev",
         "acceptance.json", "profile.json", "execution.json", "tick-usage.json", "reservation.json",
         "installation.json", "evidence.rsi")


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def member(project, path, name):
    with zipfile.ZipFile(path) as z:
        prefix = name[:-len("report.json")]
        record = json.loads(z.read(name))
        folder = project / "out/runs" / record["runId"]
        folder.mkdir(parents=True)
        for f in FILES:
            if prefix + f in z.namelist():
                with z.open(prefix + f) as src, (folder / f).open("wb") as out:
                    shutil.copyfileobj(src, out)
        return folder, record


def fixture_ledger(work, folder, report):
    # The original ZIP preserved the member and receipt, not the coordinator's ledger.
    # A private ledger exercises selection. No generated timestamps represent measured costs.
    job = report["rootJobId"]
    base = work / "jobs" / job
    base.mkdir(parents=True)
    project = str(folder.parents[2])
    request = dict(operation="sim_run", args=dict(project=project), startedEpochMs=0, completedFrom=0)
    state = dict(jobId=job, attempt=1, meteringVersion="rsl-work-1.2.1", completedCount=1,
                 startedEpochMs=0, endedEpochMs=0, status="COMPLETED", budget=dict(limits=dict(deadlineEpochMs=0)))
    receipt = {k: report[k] for k in ("runId", "specId", "candidateId", "status", "role", "member", "attempt")}
    receipt["report"] = str(folder / "report.json")
    write(base / "state.json", state)
    write(base / "completed-0.json", receipt)
    write(base / "request-1.json", request)
    write(base / "result-1.json", dict(operation="sim_run", attempt=1, completedTo=1, endedEpochMs=0,
                                      status="COMPLETED", result=dict(report=receipt["report"], **report)))
    return dict(project=project, jobId=job, view="summary", attempt=1)


def run(client, work, error_type, mcp):
    originals = {}
    checks = {}
    if mcp:
        schema = {t["name"]: t["inputSchema"]["properties"] for t in client.tools()}
        assert schema["job_result"]["includeRequirements"]["type"] == "boolean"
        assert "requirements" in schema["design_diagnose"]["section"]["enum"]

    def reject(label, op, args, code):
        try:
            client.call(op, args)
        except error_type as ex:
            assert code in str(ex) or code in repr(ex.error), (code, ex.error)
            checks[label] = code
            return
        raise AssertionError(label)

    def explain(folder, **opts):
        return client.design_diagnose(str(folder.parents[2]), folder.name, view="explain",
                                      section="requirements", **opts)

    def compact(page):
        result = {k: page[k] for k in ("runId", "verdict", "historicalStatus", "assertionStatus", "verified", "counts",
                                         "requirementsStatus", "assertionStatusReview", "requirementsImpact",
                                         "total", "replayedRequirements", "historicalOnly", "missing") if k in page}
        result["valueAssertions"] = {k: v for k, v in page["valueAssertions"].items() if k != "items"}
        result["rows"] = [{k: row[k] for k in ("reportRequirementIndex", "id", "entityName", "review",
                                                 "replayIndex", "instance", "operation") if k in row}
                          for row in page["requirements"]]
        return result

    entries = read(MACHINES / "复盘/查询摘录.json")["报告复核"]
    for test, ref in entries.items():
        path = MACHINES / ref["原始证据"]
        with zipfile.ZipFile(path) as z:
            name, = (n for n in z.namelist() if Path(n).name == "report.json")
        folder, report = member(work / test, path, name)
        assert report["runId"] == ref["runId"] and report["test"] == test
        originals[test.split(".")[-1]] = folder, report
        result = explain(folder)
        assert result["verified"] and result["viewVersion"] == 2
        assert result["assertionStatus"] == "PASS" and result["verdict"] == "INCONCLUSIVE"
        assert result["counts"] == dict(ref["counts"], requirements=len(ref[FIELD]))
        assert result["valueAssertions"]["count"] == sum("mode" in v for v in report["checks"])
        assert "evidenceRef" not in json.dumps(result)
        for i, row in enumerate(result["requirements"]):
            old = report[FIELD][i]
            assert row["reportRequirementIndex"] == i and row["review"] == "MATCH"
            assert all(row[k] == old[k] for k in ("source", "indices", "id", "entityName", "text"))
            assert all(row[k] is None for k in ("stage", "phase", "gt", "samplingReason"))
            assert row["declaredEntity"]["name"] == old["entityName"]
        checks[test] = compact(result)
        checks[test]["sourceArchive"] = ref["原始证据"]
        checks[test]["sourceLines"] = [row["source"]["line"] for row in result["requirements"]]
        checks[test]["entityTypes"] = [row["declaredEntity"]["id"] for row in result["requirements"]]
        checks[test]["valueAssertions"]["items"] = [
            {k: item[k] for k in ("reportCheckIndex", "trial", "status", "evaluatedGt", "frozenCheck") if k in item}
            for item in result["valueAssertions"]["items"]]
        old = client.design_diagnose(str(folder.parents[2]), folder.name, view="explain")
        assert old["viewVersion"] == 1 and old["counts"] == ref["counts"]
        print(test, result["counts"], flush=True)

    iron, original = originals["FirstDelivery"]
    selector = fixture_ledger(work, iron, original)
    baseline = client.call("job_result", selector)
    assert baseline["viewVersion"] == 1 and "firstRequirement" not in baseline["members"][0]
    summary = client.job_result(selector["jobId"], project=selector["project"], view="summary", attempt=1,
                                include_requirements=True) if mcp else client.call("job_result", selector, includeRequirements=True)
    head, = summary["members"]
    assert summary["viewVersion"] == 2 and head["assertionStatus"] == "PASS"
    assert head["unverifiedRequirementCount"] == 4 and head["firstRequirement"]["source"] == original[FIELD][0]["source"]
    assert summary["unfinishedMembers"] == [] and summary["access"]["fullDecodes"] == 0
    checks["fixtureSummary"] = head
    reject("summaryScope", "job_result", dict(selector, pageRef=summary["pageRef"]), "REFERENCE_MISMATCH")
    reject("wrongView", "job_result", dict(selector, view="logic", includeRequirements=True), "INVALID_VIEW")
    # Same root, a later cancelled group with no sealed members. Never borrow the first run.
    ledger = work / "jobs" / selector["jobId"]
    todo = [dict(member=i, role=role, groupRunId="group-fixture", specId="spec-fixture")
            for i, role in enumerate(("left", "right"))]
    write(ledger / "request-2.json", dict(read(ledger / "request-1.json"), completedFrom=1))
    write(ledger / "plan-2.json", dict(attempt=2, members=todo))
    write(ledger / "result-2.json", dict(operation="sim_run", attempt=2, completedTo=1, endedEpochMs=0,
                                         status="CANCELLED", unfinished=todo))
    write(ledger / "state.json", dict(read(ledger / "state.json"), attempt=2, status="CANCELLED", unfinished=todo))
    cancelled = client.call("job_result", dict(selector, attempt=2, includeRequirements=True))
    assert cancelled["members"] == [] and cancelled["unfinishedMembers"] == todo and cancelled["verdict"] is None
    assert client.call("job_result", selector, includeRequirements=True)["members"][0] == head
    checks["cancelledGroupFixture"] = {k: cancelled[k] for k in ("attempt", "members", "unfinishedMembers", "verdict")}
    first = client.design_diagnose(selector["project"], head["report"], view="explain", section="requirements", limit=2)
    second = explain(iron, limit=2, page_ref=first["pageRef"], offset=first["next"])
    rows = first["requirements"] + second["requirements"]
    assert [r["id"] for r in rows] == [r["id"] for r in original[FIELD]]
    assert second["next"] is None and second["access"]["fullDecodes"] == 0
    checks["pagination"] = dict(total=second["total"], first=first["returned"], second=second["returned"],
                                secondAccess=second["access"])
    base = dict(report=iron.name, project=selector["project"], view="explain", section="requirements", limit=2)
    reject("wrongSection", "design_diagnose", dict(base, section="gaps", pageRef=first["pageRef"]), "STALE_PAGE")
    reject("wrongMember", "design_diagnose", dict(base, role="other"), "ROLE_MISMATCH")
    reject("conflictingProblem", "design_diagnose", dict(base, problemRef="none"), "SELECTOR_CONFLICT")
    changed = copy.deepcopy(original)
    changed[FIELD].reverse()
    write(iron / "report.json", changed)
    result = explain(iron)
    assert not result["verified"] and all(r["review"] == "OUT_OF_ORDER" for r in result["requirements"])
    checks["reordered"] = compact(result)
    reject("staleReport", "design_diagnose", dict(base, pageRef=first["pageRef"], offset=2), "STALE_PAGE")
    order, source = originals["QuickOrder"]
    for variant in ("removed", "empty", "duplicate", "altered", "assertionMissing", "assertionChanged"):
        data = copy.deepcopy(source)
        if variant == "removed":
            del data[FIELD]
        elif variant == "empty":
            data[FIELD] = []
        elif variant == "duplicate":
            data[FIELD] *= 2
        elif variant == "altered":
            data[FIELD][0]["source"]["line"] += 1
        elif variant == "assertionMissing":
            del data["assertionStatus"]
        else:
            data["assertionStatus"] = "FAIL"
        write(order / "report.json", data)
        result = explain(order)
        assert not result["verified"] and result["verdict"] == source["status"]
        if variant == "removed":
            assert result["counts"]["requirements"] is None and result["total"] is None
        if variant == "duplicate":
            assert [r["reportRequirementIndex"] for r in result["requirements"]] == [0, 1]
        if variant.startswith("assertion"):
            assert result["assertionStatusReview"] in ("MISSING", "MISMATCH")
        checks[variant] = compact(result)
    only = work / "historical/out/runs" / order.name
    only.mkdir(parents=True)
    write(only / "report.json", source)
    historical = explain(only)
    assert historical["historicalOnly"] and not historical["verified"] and "evidenceRef" not in json.dumps(historical)
    assert historical["requirements"][0]["id"] == source[FIELD][0]["id"]
    checks["reportOnly"] = compact(historical)
    measure, report = member(work / "measurement", ROOT / "evidence/phase8-v12/native/terminal.zip", "runs/measure01/report.json")
    old = explain(measure)
    assert old["valueAssertions"]["status"] == "NOT_APPLICABLE" and old["counts"]["requirements"] is None
    assert old["verdict"] is None and not old["verified"]
    checks["oldMeasurement"] = compact(old)
    write(measure / "report.json", dict(report, unverifiedRequirements=[]))
    current = explain(measure)
    assert current["verified"] and current["total"] == 0 and current["verdict"] is None
    checks["explicitEmptyCopy"] = compact(current)
    return checks


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--kit", type=Path, default=ROOT)
    parser.add_argument("--classes", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--output", type=Path, default=LAB / "results.json")
    args = parser.parse_args()
    sys.dont_write_bytecode = True
    sys.path.insert(0, str((ROOT if args.classes else args.kit) / "sdk/python"))
    from rsl import Client, RslError
    LAB.mkdir(parents=True, exist_ok=True)
    cmd = args.kit.resolve() / ("rsl.bat" if os.name == "nt" else "rsl")
    if args.classes or args.kit.resolve() == ROOT:
        lib = ROOT / "rsl-tools/build/install/rsl/lib" if args.kit.resolve() == ROOT else args.kit.resolve() / "tools/lib"
        cp = os.pathsep.join((str(args.classes.resolve()), str(lib / "*"))) if args.classes else str(lib / "*")
        cmd = [args.java, "-XX:TieredStopAtLevel=1", "-Dfile.encoding=UTF-8", "-cp", cp, "dev.rsl.tools.Main"]
    with TemporaryDirectory(dir=LAB) as tmp:
        work = Path(tmp)
        os.environ["RSL_JOBS"] = str(work / "jobs")
        with Client(cmd, cwd=ROOT, mcp=not args.serve) as client:
            data = run(client, work, RslError, not args.serve)
    write(args.output, dict(transport="serve" if args.serve else "MCP",
                            kit="rsl-tools/build/install/rsl" if args.kit.resolve() == ROOT else args.kit.name,
                            overlay=bool(args.classes), checks=data))
    print(args.output, flush=True)
