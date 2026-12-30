"""Replay the summary checks through the supplied distribution's Python MCP client."""
from pathlib import Path
import json, os, shutil, sys, tempfile

ROOT = Path(__file__).resolve().parents[3]
LAB = ROOT / ".lab"
# Existing, independently produced jobs. Their recorded paths must still resolve.
CASES = [
    ("smelter", "workshop/smelter/jobs", "47fed0c1-84a2-4a97-af9b-ef54ab17b693", 2),
    ("batch", "phase8-v12/job-2-state/jobs", "911757ed-9760-45f6-a8b4-6d9882710565", 2),
    ("all", "phase8-v12/final/replace-final-state/jobs", "a8d0b5da-9b01-4267-9450-29ffbe73c2ed", 1),
    ("measurement", "phase8-v12/history/catchR/state/jobs", "45b2cf84-4424-4da6-9bfb-fc66571005b8", 1),
    ("fixture", "phase8-v12/dev2-mcp/group-final/state-env-only-state/jobs", "f9417e0a-d0b9-4d01-84db-91ea2c3e7577", 1),
    ("tower", "workshop/tower/jobs", "7b0cec18-6218-4225-a991-bcd3b2c872b6", 2),
    ("engineError", "phase8-v12/history/combo11/state/jobs", "eb013dd8-3eb7-4c68-99c3-b76e560e8f03", 1),
    ("any", "phase2-v12/roles5/state/jobs", "3ad6fcb3-1671-4416-81b6-9b85404338c9", 1),
    ("nested", "phase2-v12/roles5/state/jobs", "e03a9382-cb9d-4864-bf80-7628a96e0d3a", 1),
    ("twoTrials", "v13/run/two/.rsl/jobs", "3d41848d-cefa-4cdb-869b-58c761ff78e3", 1),
]


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def pick(row, *keys):
    return {k: row[k] for k in keys if k in row}


def snapshot(folders):
    return {p: (p.stat().st_size, p.stat().st_mtime_ns)
            for folder in folders if folder.is_dir() for p in folder.iterdir() if p.is_file()}


def cut_group(folder):
    """Expose just the first committed member, using an isolated copy of the all-group ledger."""
    state = read(folder / "state.json")
    record = read(folder / "result-1.json")
    member = record["result"]["members"][1]
    todo = [pick(member, "member", "groupRunId", "test", "specId", "planId", "role")]
    lines = (folder / "events.jsonl").read_bytes().splitlines(keepends=True)
    for row in map(json.loads, lines):
        if row["kind"] == "progress" and "progress" in row["data"]:
            budget = row["data"]["progress"]
        if row["kind"] == "retained":
            break
    end = row["timeEpochMs"]
    state.update(status="CANCELLED", outcome="CANCELLED", completedCount=1, unfinished=todo,
                 eventCount=row["seq"], eventBytes=sum(map(len, lines[:row["seq"]])), endedEpochMs=end, budget=budget)
    record.update(status="CANCELLED", endedEpochMs=end, budget=budget, unfinished=todo,
                  result=dict(status="CANCELLED", attempt=1, rootJobId=state["jobId"], unfinished=todo))
    write(folder / "state.json", state)
    write(folder / "result-1.json", record)


def copy_receipt(folder):
    """Redirect only the copied ledger to a private copy of the merged member files."""
    entry = read(folder / "completed-0.json")
    old = Path(entry["report"])
    runs = folder / "runs"
    member = runs / entry["runId"]
    shutil.copytree(old.parent, member, ignore=shutil.ignore_patterns("trials"))
    request = read(folder / "request-1.json")
    request["args"]["results"] = str(runs)
    entry["report"] = str(member / old.name)
    write(folder / "request-1.json", request)
    write(folder / "completed-0.json", entry)
    return member


def run(kit, work):
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client, RslError
    samples, inputs, checks = {}, set(), {}
    for name, path, uid, attempt in CASES:
        job = "job-" + uid
        src = LAB / path / job
        project = Path(read(src / f"request-{attempt}.json")["args"]["project"])
        inputs.update([src, project, project / "src"])
        for item in src.glob("completed-*.json"):
            row = read(item)
            if "runId" in row and "report" in row:
                inputs.add(Path(row["report"]).parent)
        # Keep control requests and every modified ledger strictly inside the temporary workspace.
        shutil.copytree(src, work / job, ignore=shutil.ignore_patterns("state.lock"))
        if name == "twoTrials":
            copied = copy_receipt(work / job)
        samples[name] = dict(jobId=job, project=str(project), view="summary", attempt=attempt, limit=1)
    before = snapshot(inputs)
    os.environ.update(RSL_JOBS=str(work), RSL_STATE_HOME=str(LAB / "phase2-v12/roles5/state"),
                      TMP=str(work), TEMP=str(work))
    launcher = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    assert list((kit / "tools/lib").glob("rsl-tools-*.jar"))
    rows = []
    with Client(launcher, cwd=ROOT, mcp=True) as c:
        schema = next(t for t in c.tools() if t["name"] == "job_result")["inputSchema"]["properties"]
        assert schema["view"]["enum"] == ["summary"] and {"attempt", "offset", "pageRef", "limit"} <= schema.keys()

        def reject(label, code, op, args):
            try:
                c.call(op, args)
            except RslError as exc:
                err = exc.error
                assert err["code"] == code, err
                assert not ({"members", "job", "pageRef", "firstProblem", "events", "report", "budget"} & err.keys())
                checks[label] = code
                return err
            raise AssertionError(label)

        def summary(q):
            return c.job_result(q["jobId"], project=q["project"], view="summary", attempt=q["attempt"], limit=1)

        for name, q in samples.items():
            first, again = summary(q), summary(q)
            assert first["viewVersion"] == 1 and first["attempt"] == q["attempt"]
            assert all(first.get(k) == again.get(k) for k in ["job", "pageRef", "members", "verdict", "firstProblem"])
            assert first["access"]["observationBytes"] == again["access"]["observationBytes"] == 0
            page, members = first, []
            while True:
                assert page["pageRef"] == first["pageRef"] and page["offset"] == len(members)
                assert page["returned"] == len(page["members"]) <= 1
                members.extend(page["members"])
                if page["next"] is None:
                    break
                page = c.call("job_result", q | dict(pageRef=page["pageRef"], offset=page["next"]))
            assert len({m["runId"] for m in members}) == len(members) == first["total"] == first["sealedCount"]
            assert all("_archiveVersion" not in m and m["report"] == m["runId"] for m in members)
            r = dict(case=name, jobId=q["jobId"], attempt=q["attempt"], status=first["job"]["status"],
                     verdict=first["verdict"], complete=first["complete"], rootCompleted=first["root"]["completedCount"],
                     sealed=len(members), unfinished=first["unfinishedCount"], ticks=first["job"]["simulationTicks"],
                     members=[pick(m, "runId", "role", "verdict", "caseIndex") for m in members])
            if name in ("smelter", "batch", "all"):
                issue = first["firstProblem"]
                assert issue["runId"] == members[-1]["runId"]
                ex = c.design_diagnose(q["project"], issue["report"], role=issue["role"], view="explain",
                                       problem_ref=issue["problemRef"], limit=1)
                problem = ex["problems"][0]
                assert ex["verified"] and problem["problemRef"] == issue["problemRef"] and problem["code"] == issue["code"]
                r["readback"] = pick(issue, "code", "runId")
                if name == "smelter":
                    r["elapsedMs"] = first["job"]["elapsedMs"]
                    r["readback"].update(pick(problem, "planCheckIndex", "reportCheckIndex"))
                    r["readback"].update(pick(problem["comparison"], "expected", "actual", "delta"))
                    assert (r["elapsedMs"], r["sealed"], r["rootCompleted"], r["verdict"]) == (30989, 1, 2, "FAIL")
                    assert (problem["reportCheckIndex"], problem["planCheckIndex"]) == (4, 16)
                    assert (r["readback"]["actual"], r["readback"]["expected"], r["readback"]["delta"]) == (7, 8, -1)
                    old = c.job_result(q["jobId"], project=q["project"])
                    assert old["completedCount"] == 2 and old["result"]["status"] == "FAIL"
                    rejected = reject("compile", "NO_SIMULATION_SUMMARY", "job_result", q | dict(attempt=1))
                    assert rejected["operation"] == "design_compile" and rejected["attempt"] == 1
                if name == "batch":
                    assert first["verdict"] is None and [m["caseIndex"] for m in members] == [0, 1]
                    assert [m["verdict"] for m in members] == ["PASS", "ERROR"]
                    r["baseSpecId"] = first["baseSpecId"]
                    for i, member in enumerate(members):
                        r["members"][i]["specId"] = member["specId"]
                    assert len({first["baseSpecId"], *(m["specId"] for m in members)}) == 3
                    bound = q | dict(pageRef=first["pageRef"], offset=1)
                    reject("changedLimit", "REFERENCE_MISMATCH", "job_result", bound | dict(limit=2))
                    reject("changedAttempt", "REFERENCE_MISMATCH", "job_result", bound | dict(attempt=1))
                    reject("missingPageRef", "INVALID_PAGE", "job_result", q | dict(offset=1))
                    reject("wrongProjectPage", "JOB_PROJECT_MISMATCH", "job_result", bound | dict(project=samples["tower"]["project"]))
                    reject("wrongJobPage", "REFERENCE_MISMATCH", "job_result", samples["all"] | dict(pageRef=first["pageRef"], offset=1))
                if name == "all":
                    assert first["verdict"] == "FAIL" and [m["verdict"] for m in members] == ["PASS", "FAIL"]
                    assert members[0]["role"] == members[1]["role"]
            if name in ("any", "nested"):
                expected = ["FAIL", "PASS"] + (["PASS"] if name == "nested" else [])
                assert [m["verdict"] for m in members] == expected
                assert first["complete"] and first["verdict"] == "PASS" and "firstProblem" not in first
                r["firstProblem"] = None
                r["rule"] = read(work / q["jobId"] / "result-1.json")["result"]["rule"]
            if name == "measurement":
                assert first["measurementOnly"] and first["verdict"] is None
                r["firstValue"] = members[0]["metrics"][0]["value"]
                assert r["firstValue"] == 40
            if name == "fixture":
                r["fixtureId"] = members[0]["fixtureId"]
                assert "candidateId" not in members[0]
            if name == "tower":
                assert first["verdict"] == "PASS" and first["complete"]
            if name == "engineError":
                assert not members and not first["complete"] and first["verdict"] is None
                r["error"] = first["job"]["error"]["code"]
            if name == "twoTrials":
                assert first["complete"] and first["verdict"] == "PASS" and again["access"]["cacheHit"]
                assert first["job"]["asOfEpochMs"] == first["job"]["endedEpochMs"]
                bill = read(copied / "tick-usage.json")
                ticket = read(copied / "reservation.json")
                assert ticket == bill["receipt"]
                holds = ticket["allocations"]
                assert len({hold["allocation"] for hold in holds}) == len(holds) == 2
                r["trials"] = [pick(t, "trial", "advancedGt") for t in bill["tickUsage"]]
                assert [t["advancedGt"] for t in r["trials"]] == [14, 13]
                assert sum(t["advancedGt"] for t in r["trials"]) == r["ticks"] == 27
                holds[1]["allocation"] = holds[0]["allocation"]
                write(copied / "reservation.json", ticket)
                reject("reusedAllocationPage", "STALE_PAGE", "job_result", q | dict(offset=0, pageRef=first["pageRef"]))
                reject("reusedAllocation", "ATTEMPT_UNAVAILABLE", "job_result", q)
                # A second copy of the same forged number cannot make it a separate reservation.
                bill["receipt"] = ticket
                write(copied / "tick-usage.json", bill)
                reject("reusedAllocationBothFiles", "ATTEMPT_UNAVAILABLE", "job_result", q)
            rows.append(r)

        q = samples["smelter"]
        wrong = dict(jobId=q["jobId"], project=samples["tower"]["project"])
        for op in ("job_result", "job_events", "job_status", "job_cancel"):
            reject(op, "JOB_PROJECT_MISMATCH", op, wrong)
        reject("missingProject", "JOB_PROJECT_UNVERIFIED", "job_result", q | dict(project=str(work / "absent")))
        assert summary(q)["verdict"] == "FAIL"
        q = samples["all"]
        folder = work / q["jobId"]
        cut_group(folder)
        partial = summary(q)
        assert partial["job"]["status"] == "CANCELLED" and not partial["complete"]
        assert partial["verdict"] is None and partial["sealedCount"] == partial["unfinishedCount"] == 1
        assert partial["members"][0]["verdict"] == "PASS" and "problemRef" not in partial["firstProblem"]
        assert not (folder / "state.lock").exists()
        rows.append(dict(case="partialLedgerCopy", jobId=q["jobId"], attempt=1, status="CANCELLED",
                         verdict=None, complete=False, sealed=1, unfinished=1, issue=partial["firstProblem"]["code"]))
        q = samples["batch"]
        folder = work / q["jobId"]
        page = summary(q)
        retained = folder / "completed-2.json"
        forged = read(retained)
        assert forged["status"] == "ERROR"
        forged["status"] = "PASS"
        write(retained, forged)
        reject("replacedLedgerPage", "STALE_PAGE", "job_result", q | dict(offset=1, pageRef=page["pageRef"]))
        reject("replacedLedgerFirst", "ATTEMPT_UNAVAILABLE", "job_result", q)
    assert before == snapshot(inputs)
    return dict(build=read(kit / "manifest.json")["build"], transport="Python SDK + MCP",
                originalFilesWithUnchangedSizeAndMtime=len(before), cases=rows, rejections=checks)


if __name__ == "__main__":
    scratch = LAB / "v13/jobs"
    scratch.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=scratch) as temporary:
        result = run(Path(sys.argv[1]).resolve(), Path(temporary))
    print(json.dumps(result, ensure_ascii=False, indent=2))
