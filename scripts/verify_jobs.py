"""Exercise the released engine and current Python SDK in a new scratch project."""
import argparse
import json
import os
from pathlib import Path
import shutil
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "sdk/python"))
from rsl import Client
from observations import read_original


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


class Job:
    def __init__(self, client, ticket):
        self.client = client
        self.id = ticket["jobId"]
        self.operation = ticket["operation"]
        self.events = []
        self.pages = []
        self.controls = []
        print(self.operation, self.id, flush=True)

    def poll(self):
        cursor = len(self.events)
        response = self.client.job_events(self.id, after=cursor)
        items = response["events"]
        assert [row["seq"] for row in items] == list(range(cursor + 1, response["next"] + 1))
        self.events.extend(items)
        if items:
            self.pages.append(dict(after=cursor, next=response["next"]))
        assert response["next"] == len(self.events) == response["eventCount"]
        return response

    def wait(self, condition):
        while True:
            page = self.poll()
            if condition(page):
                return page
            if page["done"]:
                raise RuntimeError(self.client.job_result(self.id))
            time.sleep(.01 if self.operation == "design_optimize" else .25)

    def pause_after_candidate(self):
        self.wait(lambda state: state["completedCount"] > 0)
        self.controls.append(self.client.job_pause(self.id))
        pause = self.wait(lambda state: state["status"] == "PAUSED")
        retained = self.client.job_result(self.id)["completed"]
        self.reread(retained)
        unchanged = self.client.job_status(self.id)
        assert unchanged["status"] == "PAUSED" and unchanged["eventCount"] == pause["next"]
        assert not self.poll()["events"]
        self.controls.append(unchanged)
        self.controls.append(self.client.job_resume(self.id))
        self.wait(lambda state: state["completedCount"] > len(retained))
        return retained

    def reread(self, rows):
        for row in rows:
            saved = self.client.design_query(row["blueprint"])
            assert saved["candidateId"] == row["candidateId"] and saved["cells"] == row["cells"]

    def finish(self, status="SUCCEEDED"):
        done = self.wait(lambda state: state["done"])
        result = self.client.job_result(self.id)
        if result["status"] != status:
            raise RuntimeError(result)
        assert len(result["completed"]) == done["completedCount"]
        assert not self.poll()["events"]
        assert self.client.job_events(self.id, after=0)["events"] == self.events
        return result

    def record(self):
        return dict(jobId=self.id, operation=self.operation, pages=self.pages, controls=self.controls, events=self.events)


def optimize(client, project, cancel):
    variants = [dict(gap=n) for n in (8, 5, 2, 6, 4, 3, 7, 9)]
    folder = project/"out/candidates"
    before = {file.parent.name for file in folder.glob("*/compile.json")}
    job = Job(client, client.design_optimize(project=project, entry="demo.twin.TwinDelay", test="demo.twin.Timing",
                                            variants=variants, objectives=["volume", "blocks"]))
    paused = job.pause_after_candidate()
    if cancel:
        job.controls.append(client.job_cancel(job.id))
    result = job.finish("CANCELLED" if cancel else "SUCCEEDED")
    complete = result["completed"]
    assert complete[:len(paused)] == paused
    job.reread(complete)
    produced = {file.parent.name for file in folder.glob("*/compile.json")} - before
    assert produced == {item["candidateId"] for item in complete}, "Stored candidates missing from job_result"
    summary = dict(jobId=job.id, status=result["status"], requested=len(variants), pausedAfter=len(paused),
                   storedCandidates=len(produced), allStoredCandidatesRetained=True,
                   retainedAndReopened=[item["candidateId"] for item in complete])
    if cancel:
        assert len(paused) < len(complete) < len(variants)
        return summary, job.record(), None
    outcome = result["result"]
    assert len(complete) == len(variants) == outcome["totalChoices"] and outcome["status"] == "STATIC_OK"
    assert outcome["stopReason"] == "STATIC_FEASIBILITY" and not outcome["unfinished"]
    ranking = outcome["ranking"]
    assert [row["metrics"]["volume"] for row in ranking] == sorted(8*(v["gap"]+1) for v in variants)
    assert all(row["metrics"]["blocks"] == 16 for row in ranking)
    gap = ranking[0]["parameters"]["gap"]
    if isinstance(gap, dict):
        assert gap["type"] == "Int"
        gap = int(gap["value"])
    assert gap == 2 and outcome["selected"] == ranking[0]["candidateId"]
    summary.update(selected=outcome["selected"], objectives=outcome["objectives"], scope=outcome["scope"],
                   conclusion=outcome["status"], reason=outcome["stopReason"],
                   ranking=[{k: row[k] for k in ("candidateId", "parameters", "metrics")} for row in ranking])
    return summary, job.record(), ranking[0]


def load_run(row, selected):
    directory = Path(row["report"]).parent
    report = read(directory/"report.json")
    raw = read_original(directory)
    for key in ("runId", "specId", "profileId", "candidateId", "designId"):
        assert raw[key] == report[key]
    assert report["candidateId"] == selected["candidateId"]
    assert report["runId"] == row["runId"] and report["status"] == row["status"]
    assert read(directory/"execution.json")["mode"] == "execute"
    assert (directory/"gametest.xml").is_file()
    return report, raw["trials"][0]


def window(client, row, trial):
    samples, events, offsets = [], [], []
    while True:
        offsets.append(len(samples))
        page = client.trace_read(row["report"], port="inA", start=3, end=5, trial="default",
                                 offset=len(samples), limit=3)
        assert page["runId"] == row["runId"] and page["offset"] == len(samples)
        samples.extend(page["samples"])
        events.extend(page["events"])
        if "next" not in page:
            break
        assert page["next"] == len(samples)
    assert len(samples) == page["total"] == 6
    assert samples == [dict(trial="default", gt=s["gt"], phase=s["phase"], port="inA", value=s["values"]["inA"])
                       for s in trial["samples"] if 3 <= s["gt"] <= 5]
    return dict(runId=row["runId"], offsets=offsets, samples=samples, events=events)


def simulations(client, project, selected):
    cases = [dict(trial="default"), dict(trial="default", inputs=[dict(gt=0, port="inB", value=False)])]
    single = Job(client, client.sim_run(selected["blueprint"], project=project, spec=selected["spec"],
                                       offline=True, budget={"simulationTicks": 96}))
    first = single.finish()
    baseline, baseline_trace = load_run(first["result"], selected)
    assert baseline["status"] == "PASS" and baseline["specId"] == selected["specId"]
    batch = Job(client, client.sim_batch(selected["blueprint"], project=project, spec=selected["spec"],
                                         cases=cases, offline=True, root_job_id=single.id))
    result = batch.finish()
    control, muted = result["result"]["completed"]
    assert result["result"]["baseSpecId"] == selected["specId"]
    assert [v["runId"] for v in result["completed"]] == [baseline["runId"], control["runId"], muted["runId"]]
    parent, original = load_run(control, selected)
    alternative, altered = load_run(muted, selected)
    # Keep the original held-high assertions. Low inputs deliberately violate the diagnostic fixture.
    assert [parent["status"], alternative["status"]] == ["PASS", "ERROR"]
    assert {"TEST_INPUT", "NO_EDGE"} <= {error["code"] for error in alternative["diagnostics"]}
    assert original["samples"][-1]["values"]["outB"] == 15 and altered["samples"][-1]["values"]["outB"] == 0
    at = 4
    branch = Job(client, client.sim_branch(control["runId"], at, [dict(port="inA", value=False)],
                                           project=project, trial="default", offline=True, root_job_id=single.id))
    outcome = branch.finish()
    child = outcome["result"]
    assert outcome["completed"][-1]["runId"] == child["runId"]
    fork, replay = load_run(child, selected)
    assert fork["branch"] == child["branch"] and fork["branch"]["comparison"] == "MATCH"
    assert fork["branch"]["parentRunId"] == control["runId"] and fork["branch"]["at"] == at
    assert fork["branch"]["mode"] == "L2" and fork["branch"]["baseSpecId"] == parent["specId"]
    assert len({selected["specId"], parent["specId"], alternative["specId"], fork["specId"]}) == 4
    prefix = {}
    for key in ("samples", "events"):
        def before(trial):
            rows = []
            for row in trial[key]:
                if row["gt"] < at or row["gt"] == at and row["phase"] in ("pre", "tick"):
                    item = row.copy()
                    if "nativeTime" in item:
                        item["nativeTime"] -= trial["nativeT0"]
                    rows.append(item)
            return rows
        assert before(original) == before(replay)
        prefix[key] = len(before(replay))
    left, right = window(client, control, original), window(client, child, replay)
    assert [s["value"] for s in left["samples"]] == [15]*6
    assert [s["value"] for s in right["samples"]] == [15, 15, 15, 0, 0, 0]
    assert fork["status"] == "ERROR" and any(e["code"] == "TEST_INPUT" for e in fork["diagnostics"])
    assert replay["samples"][-1]["values"]["outA"] == 0
    receipts = []
    reports = [baseline, parent, alternative, fork]
    assert len({row["runId"] for row in reports}) == 4
    assert [v["runId"] for v in outcome["completed"]] == [v["runId"] for v in reports]
    for idx, (entry, count) in enumerate(zip((first, result, outcome), (1, 3, 4)), 1):
        funds = entry["budget"]
        assert entry["rootJobId"] == single.id and entry["attempt"] == idx
        assert funds["limits"]["simulationTicks"] == 96 and not funds["allocated"]
        assert funds["counts"]["SIMULATION"] == sum(v["advancedGt"] for v in reports[:count]) == 24*count
        assert funds["remaining"] + funds["used"] == funds["limits"]["work"]
        if receipts:
            assert funds["remaining"] < receipts[-1]["budget"]["remaining"]
        receipts.append(dict(attempt=idx, operation=entry["operation"], budget=funds, runCount=count))
    for report in reports:
        reread = client.sim_run(report=report["runId"], project=project)
        assert reread["rootJobId"] == single.id and reread["status"] == report["status"]
        assert all(reread[k] == report[k] for k in ("specId", "runId", "assertions", "checks"))
        assert reread["environment"]["assumptions"] == report["environment"]["assumptions"]
    assert client.job_result(single.id, project=project)["budget"] == outcome["budget"]
    def summary(report, trial):
        keys = ("runId", "candidateId", "specId", "status", "assertions", "observedEdges", "branch", "rootJobId", "advancedGt", "checks", "environment")
        diagnostics = [{k: item[k] for k in ("code", "firstViolationGt", "ports")} for item in report["diagnostics"]]
        return dict({k: report[k] for k in keys if k in report}, final=trial["samples"][-1]["values"], diagnostics=diagnostics)
    runs = dict(candidateId=selected["candidateId"], profileId=selected["profileId"], designId=selected["designId"],
                baseSpecId=selected["specId"], rootJobId=single.id, receipts=receipts, baseline=summary(baseline, baseline_trace),
                batchJob=batch.id, branchJob=branch.id, matchingPrefix=prefix,
                control=summary(parent, original), muted=summary(alternative, altered), branch=summary(fork, replay))
    return runs, [single.record(), batch.record(), branch.record()], dict(control=left, branch=right)


def main(kit, work):
    if not any(kit.glob("tools/lib/rsl-tools-*.jar")):
        raise FileNotFoundError("Expected a packaged RSL tool directory")
    work.mkdir(parents=True, exist_ok=False)
    project = work/"twin"
    shutil.copytree(kit/"examples/twin", project, ignore=shutil.ignore_patterns("out"))
    src = project/"src/twin.rsl"
    source = src.read_text(encoding="utf-8")
    source = source.replace("machine TwinDelay {", "machine TwinDelay(gap: PositiveInt = 2) {")
    source = source.replace("place Lane(tail = 3rt) as b at (0, 0, 2)", "place Lane(tail = 2rt) as b at (0, 0, gap)")
    src.write_text(source, encoding="utf-8")
    os.environ.update(TEMP=str(work), TMP=str(work), RSL_LIBRARY=str(kit/"library"))
    with Client(kit/"rsl.bat", cwd=work, journal=work/"messages.jsonl") as client:
        selection = client.library_search("延迟", project=project, tags=["timing"], interfaces=["Signal<Bool>"], max_volume=24)
        choices = selection["results"]
        assert all(item["volume"] <= 24 and "timing" in item["tags"] and "Signal<Bool>" in item["interfaces"] for item in choices)
        comparison = client.library_compare(["std.timing.Lane", "std.timing.TwinDelay"], project=project)["results"]
        assert {"std.timing.Lane", "std.timing.TwinDelay"} <= {item["id"] for item in choices}
        assert {row["id"] for row in comparison} == {"std.timing.Lane", "std.timing.TwinDelay"}
        normal, search_log, chosen = optimize(client, project, False)
        cancelled, cancel_log, _ = optimize(client, project, True)
        runs, sim_log, traces = simulations(client, project, chosen)
    out = work/"summary"
    out.mkdir()
    write(out/"events.json", [search_log, cancel_log, *sim_log])
    write(out/"trace.json", traces)
    write(out/"verification.json", dict(status="PASS", kitVersion=read(kit/"manifest.json")["version"],
          filtered=[dict(id=c["id"], score=c["score"], volume=c["volume"]) for c in choices], compared=comparison,
          optimization=normal, cancellation=cancelled, simulations=runs))
    print(out)


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("work", type=Path)
    args.add_argument("--kit", type=Path, required=True)
    options = args.parse_args()
    main(options.kit.resolve(), options.work.resolve())
