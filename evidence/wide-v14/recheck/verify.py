"""Read the recorded I4 plans, native observations, settlement receipts and rejudgments."""
from pathlib import Path, PureWindowsPath
import argparse
import json
from run import load, require, save, PROBE, QUIET, UNIT


def read_run(root, result, candidate, spec_id, trial_rows):
    folder = root / "runs" / result["runId"]
    report = load(folder / "report.json")
    raw = load(folder / "observations.json")
    plan = load(folder / "scenario.json")
    timing = load(folder / "timing.json")
    bill = load(folder / "tick-usage.json")
    for field in ("runId", "specId", "candidateId", "designId", "planId", "profileId", "semanticRevision"):
        require(report[field] == raw[field], field)
    require(report["runId"] == folder.name and raw["candidateId"] == candidate["candidateId"]
            and raw["designId"] == candidate["designId"] and plan["specId"] == spec_id == report["specId"], folder)
    require(report["complete"] and plan["trials"] == trial_rows and report["status"] == result["status"], folder)
    require(report["advancedGt"] == bill["advancedGt"] == timing["advancedGt"] == raw["advancedGt"]
            and bill["receipt"] == raw["receipt"] and bill["tickUsage"] == raw["tickUsage"], "metering")
    require(len(raw["trials"]) == report["runs"] == len(plan["trials"]), "sample count")
    samples = []
    for i, (trial, original, coverage, cost, launch) in enumerate(zip(raw["trials"], plan["trials"],
            report["sampleCoverage"], bill["tickUsage"], timing["trials"], strict=True)):
        name = trial["id"]
        require(name == original["id"] == cost["trial"] == coverage["trial"] == launch["trial"], "trial")
        require(trial["complete"] and cost["complete"] and coverage["complete"] and coverage["eventStreamComplete"]
                and launch["exitCode"] == 0 and launch["execution"]["minecraft"] == "26.4.1", name)
        require(launch["execution"]["runId"] == folder.name and launch["execution"]["mode"] == "execute"
                and launch["tickUsage"] == [cost] and launch["trialIndex"] == i, "native execution")
        require(cost["setupGt"] == trial["warmup"] == original["warmup"] == 8 and
                cost["timelineGt"] == trial["duration"] == original["duration"], name)
        drives = [(d["gt"], d["port"], d["data"]["value"]) for d in original["actions"]]
        observed = [(d["gt"], d["port"], d["contact"]) for d in trial["driveReadbacks"]]
        require(drives == observed and all(d["status"] == "APPLIED" for d in trial["driveReadbacks"]), observed)
        samples_by_gt = {s["gt"]: s["values"] for s in trial["samples"] if s["phase"] == "post"}
        require(len(samples_by_gt) == original["warmup"] + original["duration"] + 1, name)
        failed = [item for item in report["checks"] if item["trial"] == name and item["status"] == "FAIL"]
        locked = {item["gt"]: item["value"] for item in report.get("metrics", []) if item["trial"] == name}
        check_gt = 14 if plan["name"] == QUIET else 15
        active = plan["name"] == PROBE and name == "case-1"
        at = samples_by_gt[check_gt]
        require(at["data"] == 15 and at["received"] == (0 if active else 15), at)
        require(samples_by_gt[trial["duration"]]["received"] == 15, "failed to recover")
        if plan["name"] == PROBE:
            require(locked == {15: "true" if active else "false", 24: "false"}, locked)
        edges = [{k: event[k] for k in ("gt", "world", "before", "after")}
                 for event in trial["events"] if event["kind"] == "repeater"]
        expected = [(2, 31, 0, 15), (18, 31, 15, 0), (22, 32, 0, 15)] if active else [
            (10 if plan["name"] == QUIET else 11, 32, 0, 15)]
        require(edges == [dict(gt=t, world=dict(x=33, y=97, z=z), before=a, after=b)
                          for t, z, a, b in expected], edges)
        if active:
            require(len(failed) == 1 and failed[0]["ports"] == ["received"] and failed[0]["gt"] == 15, failed)
        else:
            require(not failed, failed)
        samples.append(dict(trial=name, trialIndex=i, advancedGt=cost["advancedGt"], setupGt=cost["setupGt"],
                            dataDrives=[(t,v) for t,k,v in drives if k == "data"], atGt=check_gt, readings=at,
                            lockReadings=locked, repeaterEdges=edges,
                            end=samples_by_gt[trial["duration"]], failedChecks=len(failed)))
    return dict(runId=folder.name, candidateId=candidate["candidateId"], test=plan["name"], specId=spec_id,
                member=report["member"], planId=report["planId"], status=report["status"], attempt=report["attempt"],
                rootJobId=report["rootJobId"], advancedGt=report["advancedGt"], nativeTrials=len(samples), trials=samples)


def verify(root):
    def data(name):
        return load(root / (name + ".json"))
    base, child, unit, whole = (data(name) for name in ("base", "changed", "unit", "whole"))
    batch, group, standalone = data("batch"), data("frozen"), data("single")
    diagnostic, = batch["completed"]
    require(base["specId"] == standalone["specId"] == batch["baseSpecId"], "diagnostic binding")
    require(len({diagnostic["specId"], base["specId"], unit["specId"], group["specId"]}) == 4, "mixed spec")
    require(whole["specId"] == group["specId"] == child["specId"] and whole["complete"]
            and whole["bindings"] == {"dut": child["candidateId"]}, "whole binding")
    require([unit["status"], diagnostic["status"], whole["status"]] == ["PASS", "FAIL", "FAIL"], "verdict")
    require(standalone["members"] == group["members"][:1] and data("group")["members"] == group["members"],
            "frozen member changed")
    require(all(a["scenario"]["trials"] != b["scenario"]["trials"] for a,b in
                zip(group["members"], data("workspace")["members"], strict=True)), "workspace did not diverge")
    impact = data("impact-group")
    require(impact["physical"]["modified"] == 1 and impact["physical"]["portSectionsChanged"] == 0, "candidate delta")
    require(impact["regression"]["requiredOperation"] == "sim_run" and
            "recommendation" not in impact["regression"], "group operation")
    rec = data("impact-single")["regression"]["recommendation"]
    require(rec["operation"] == "sim_batch" and rec["arguments"]["spec"] == standalone["specId"] and
            rec["arguments"]["blueprint"] == child["blueprint"] and
            {"trial": "case-1"} in rec["arguments"]["cases"], rec)
    rows = [item for item in impact["items"] if "trialIndex" in item]
    local = read_run(root, unit, data("isolated"), unit["specId"],
                     load(root / "runs" / unit["runId"] / "acceptance.json")["members"][0]["scenario"]["trials"])
    batch_run = read_run(root, diagnostic, child, diagnostic["specId"], standalone["members"][0]["scenario"]["trials"][:1])
    branch = load(root / "runs" / diagnostic["runId"] / "branch.json")
    require(branch == {"mode":"batch","baseSpecId":base["specId"],"caseIndex":0,"case":{"trial":"case-1"}}, branch)
    full = []
    for i, (report, member) in enumerate(zip(whole["members"], group["members"], strict=True)):
        entry = read_run(root, report, child, group["specId"], member["scenario"]["trials"])
        matching = [row for row in rows if row["memberIndex"] == i]
        require(entry["member"] == i and report["groupRunId"] == whole["runId"]
                and [s["trial"] for s in entry["trials"]] == [r["trial"] for r in matching]
                and all(r["planId"] == entry["planId"] and r["test"] == entry["test"] for r in matching), entry)
        full.append(entry)
    require([s["test"] for s in full] == [PROBE, QUIET] and [s["status"] for s in full] == ["FAIL", "PASS"],
            "wrong group members")
    require(local["test"] == UNIT and local["trials"][0]["dataDrives"] == batch_run["trials"][0]["dataDrives"]
            and batch_run["trials"][0] == full[0]["trials"][0], "changed initial conditions")
    runs = [local, batch_run, *full]
    require(len({e["runId"] for e in runs}) == len(runs) and len({e["rootJobId"] for e in runs}) == 1, "lineage")
    require(sum(e["advancedGt"] for e in runs) == whole["budget"]["counts"]["SIMULATION"], "settlement total")
    with (root / "mcp.jsonl").open(encoding="utf-8") as journal:
        calls = [row["message"]["params"] for row in map(json.loads, journal)
                 if row["direction"] == "request" and row["message"].get("method") == "tools/call"]
    batches = [call["arguments"] for call in calls if call["name"] == "sim_batch"]
    require(all(args["cases"] == [{"trial":"case-1"}] and args["blueprint"] == child["blueprint"]
                for args in batches), batches)
    require([(args.get("spec"), args.get("specFromRun")) for args in batches] == [
        (base["specId"], None), (group["specId"], None), (None, full[0]["runId"])], "batch selectors")
    real = [c["arguments"]["specId"] for c in calls if c["name"] == "sim_run" and "report" not in c["arguments"]]
    require(real == [unit["specId"], group["specId"]], real)
    for label, original in [("unit", unit), ("batch", diagnostic), ("whole", whole)]:
        replay = data(label+"-rejudge")
        require(all(original[k] == replay[k] for k in ("runId","specId","status")), label)
        reuse = data(label+"-reuse")
        require(reuse["newIndependentSamples"] == reuse["newRuns"] == 0, label)
        require(reuse["independentSamples"] == {"unit":1,"batch":0,"whole":3}[label], reuse)
    reason = data("batch-reuse")["rejected"][0]["reason"]
    require(reason == "DIAGNOSTIC_ONLY " + diagnostic["runId"], reason)
    rejects = {}
    for label in ("reject-group", "reject-member"):
        error = data(label)
        require(error["status"] == "ERROR" and "批次诊断须选一项基准" in error["message"] and
                not error["budget"]["counts"].get("SIMULATION") and not error.get("completed"), error)
        rejects[label] = error["message"]
    return dict(kit=PureWindowsPath(data("kit")["kit"]).name, changedPhysicalCells=impact["physical"]["modified"],
                component=local, diagnostic=dict(baseSpecId=base["specId"], **batch_run),
                group=dict(runId=whole["runId"], originalSpecId=group["specId"], workspaceSpecId=data("workspace")["specId"],
                           status=whole["status"], nativeTrials=sum(e["nativeTrials"] for e in full),
                           advancedGt=sum(e["advancedGt"] for e in full), members=full),
                independentSamples={label:data(label+"-reuse")["independentSamples"] for label in ("unit","batch","whole")},
                batchExclusion=reason, rejected=rejects, newTrialsOnRejudge=0,
                advancedGt=whole["budget"]["counts"]["SIMULATION"])


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("work", type=Path)
    args = p.parse_args()
    result = verify(args.work.resolve())
    save(args.work / "verified.json", result)
    for key in ("component", "diagnostic", "group"):
        print(key, result[key]["status"], result[key]["nativeTrials"])
