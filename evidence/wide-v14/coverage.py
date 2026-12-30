"""V2. Exercise coverage and interrupted previews through a kit's Python SDK and MCP."""
import argparse
import json
import os
from pathlib import Path
import shutil
import sys
import time


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def wait(client, project, job, *, paused=False):
    while True:
        status = client.job_status(job, project=project)
        if status["done"] or (paused and status["status"] == "PAUSED"):
            return status
        time.sleep(0.04)


def preview(client, project, test, *, cancel=False, budget=None):
    job = client.logic_preview(project, "bench.coverage." + test, budget=budget)
    jid = job["jobId"]
    if cancel:
        client.job_pause(jid, project=project)
        assert wait(client, project, jid, paused=True)["status"] == "PAUSED"
        client.job_cancel(jid, project=project)
    state = wait(client, project, jid)
    query = dict(project=project, view="logic", attempt=job["attempt"])
    page = client.job_result(jid, **query)
    record = client.job_result(jid, project=project)
    assert page["kind"] == "logic" and page["verdict"] is None and page["job"]["done"]
    assert state["budget"] == page["budget"] == record["budget"]
    assert not record["completed"] and len(record["attempts"]) == 1
    assert page["checkpoints"] == record["result"].get("checkpoints", []) and page["next"] is None
    assert not {"candidateId", "specId", "blueprint", "runId", "report"} & record["result"].keys()
    counts = state["budget"]["counts"]
    assert not state["budget"]["reservations"]
    assert not any(counts.get(key, 0) for key in ("SIMULATION", "CANDIDATE"))
    if cancel or budget:
        assert page["complete"] is False and page["stopReason"]
        assert page["status"] == ("CANCELLED" if cancel else "BUDGET_EXHAUSTED")
        if budget:
            assert counts["VERIFY"] > 0 and page["budget"]["limits"]["work"] == budget["work"]
    else:
        assert state["status"] == "SUCCEEDED" and page["complete"]
        assert 0 < page["metrics"]["verify"] <= counts["VERIFY"]
        for key in ("nativeTrials", "independentSamples", "simulationTicks", "candidates"):
            assert page["metrics"][key] == 0
    return dict(state=state, page=page, drives=record["result"].get("drives", []))


def verify(records):
    stock = records["Stock"]["page"]
    assert (stock["match"], stock["mismatch"], stock["unresolved"], stock["unreached"]) == (7, 0, 2, 2)
    coverage = stock["coverage"]
    assert coverage["logic"]["checks"] == 9 and coverage["logic"]["reports"] == 3
    assert coverage["logic"]["missingReports"] == 2 and coverage["nativeOnly"]["checks"] == 3
    assert [t["trialIndex"] for t in coverage["nativeOnly"]["teardown"]] == [0, 1]
    assert coverage["unreached"] == dict(actions=1, checks=2, trials=1)
    stop, = stock["stops"]
    assert (stop["trialIndex"], stop["mode"], stop["requestedGt"], stop["windowGt"]) == (0, "eventually", 1, 7)
    assert (stop["nextActionIndex"], stop["nextPlanCheckIndex"]) == (2, 7)
    assert [r["stopped"] for r in stock["trialSummary"]] == [True, False]
    assert [d["previous"] for d in records["Stock"]["drives"] if d["port"] == "demand"] == [None, None]
    for trial in (0, 1):
        rows = [r for r in stock["checkpoints"] if r["trialIndex"] == trial]
        assert rows[0]["expected"] is rows[0]["ideal"] is rows[0]["reads"]["dut.closed"] is False
        assert rows[1]["status"] == "nativeOnly" and rows[1]["object"] == "quantity"
        assert all(r["status"] == "unresolved" and r["ideal"] is None and
                   r["reason"] == "LOGIC_UNDRIVEN dut.demand" for r in rows[2:4])
        assert rows[4]["status"] == rows[5]["status"] == "match"
        assert rows[5]["ideal"] is True
    last = stock["checkpoints"][-1]
    assert last["status"] == "report" and last["ideal"] is True

    world = records["StockOnly"]["page"]
    assert world["match"] == world["mismatch"] == world["unresolved"] == 0
    assert world["coverage"]["reason"] == "NO_APPLICABLE_VALUE_CHECKS"
    assert not world["coverage"]["logic"]["applicable"]
    assert world["coverage"]["nativeOnly"]["checks"] == 2
    assert world["coverage"]["nativeOnly"]["reports"] == 1
    assert all(r["status"] == "nativeOnly" for r in world["checkpoints"])

    warmup = records["Warmup"]["page"]
    assert warmup["stops"][0]["stage"] == "setup"
    assert warmup["coverage"]["unreached"] == dict(actions=1, checks=1, trials=1)
    assert all(r["stage"] == "setup" for r in warmup["checkpoints"] + records["Warmup"]["drives"])

    feedback = records["Feedback"]["page"]
    assert feedback["coverage"]["nativeOnly"]["actions"] == 3
    assert feedback["match"] == 5 and feedback["unreached"] == 3
    assert [r["trialIndex"] for r in feedback["checkpoints"]] == [0, 1, 2, 3, 3]
    assert [(s["trialIndex"], s["requestedGt"], s["nextPlanCheckIndex"]) for s in feedback["stops"]] == [
        (0, 1, 1), (1, 0, 1), (2, 1, 1)]
    assert [d["trialIndex"] for d in records["Feedback"]["drives"] if d["port"] == "demand"] == [3]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    args = parser.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    project = work / "project"
    shutil.copytree(Path(__file__).with_name("coverage"), project)
    profile = Path("profiles/lab-fabric.json")
    (project / "profiles").mkdir()
    shutil.copyfile(kit / "examples/twin" / profile, project / profile)
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(kit / "sdk/python"))
    import rsl
    launcher = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    options = dict(cwd=project, mcp=True, journal=work / "mcp.jsonl")
    records = {}
    with rsl.Client(launcher, **options) as client:
        info = client.project_inspect(project)
        save(work / "project.json", info)
        for name in ("Stock", "StockOnly", "Warmup", "Cancel", "Budget", "Feedback"):
            if name == "Cancel":
                record = preview(client, project, "Cycle", cancel=True)
            elif name == "Budget":
                work_limit = records["Stock"]["state"]["budget"]["used"] - 1
                record = preview(client, project, "Stock", budget={"work": work_limit})
            else:
                record = preview(client, project, name)
                assert record["page"]["revision"] == info["revision"]
            records[name] = record
            save(work / (name + ".json"), record)
            print(name, record["page"].get("status", "complete"), record["page"]["total"], flush=True)

    summary = {}
    with rsl.Client(launcher, **options) as client:
        for name, record in records.items():
            page = record["page"]
            jid = page["jobId"]
            if name == "Cancel":
                assert client.job_resume(jid, project=project)["status"] == "CANCELLED"
            again = client.job_result(jid, project=project, view="logic", attempt=page["attempt"],
                                      page_ref=page["pageRef"], offset=0)
            assert again == page and client.job_status(jid, project=project) == record["state"]
            summary[name] = {k: page[k] for k in ("jobId", "attempt", "complete", "status", "match",
                             "mismatch", "unresolved", "unreached", "stopReason", "metrics") if k in page}
            if "coverage" in page:
                summary[name]["nativeOnly"] = {k: page["coverage"]["nativeOnly"].get(k, 0)
                                               for k in ("checks", "reports", "actions")}
            summary[name]["counts"] = page["budget"]["counts"]
    assert not any(p for p in project.rglob("*") if p.suffix == ".rsbp" or
                   p.name in ("observations.json", "report.json"))
    verify(records)
    save(work / "summary.json", dict(revision=info["revision"], reread=len(records), jobs=summary))
    print("V2 verified", work / "summary.json")


if __name__ == "__main__":
    main()
