"""Lock, run and audit one local edit series or the limited v1.3 TwinDelay comparison."""
import argparse
import json
import os
from pathlib import Path
import platform
import shutil
import sys
import time
import traceback

import psutil

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from decisions import pairs, score, twin_check, verify
from measure import launch
from meter import Monitor, Stage, elapsed, tree_size
from protocol import ROOT, read, same, save, select
from run import java_path, now
from workloads import (LEGACY, MILLION, REUSE, build, copy, edit_private, issue,
                       legacy_review, legacy_run, local_work, query, require, template)


def inventory(folder):
    return {p.relative_to(folder).as_posix(): [p.stat().st_size, p.stat().st_mtime_ns]
            for p in sorted(folder.rglob("*")) if p.is_file()}


def freeze(work, key, kit, legacy, java, plan, create):
    fixed = work / "fixed"
    environment = dict(task=key, kit=str(kit), jdk=str(java), platform=platform.platform(), cpu=platform.processor(),
                       cores=os.cpu_count(), ram=psutil.virtual_memory().total, psutil=psutil.__version__,
                       python=sys.version, order=list(pairs(plan)), binaries={})
    files = {"local/" + p.name: p for p in HERE.glob("*.py")}
    files["local/plan.json"] = HERE / "plan.json"
    files["java-release"] = java.parent.parent / "release"
    for file in ("meter.py", "run.py", "protocol.py", "measure.py"):
        files[file] = HERE.parent / file
    kits = {"current": kit}
    if key == "legacy":
        kits["previous"] = legacy
        environment.update(legacy=str(legacy), engine=os.environ.get("RSL_ENGINE_HOME", "kit resolver"),
                           mods=os.environ.get("RSL_ENGINE_MODS", ""))
    elif key == "million":
        for f in ("verify.py", "input.json", "prepare.py"):
            files["million/" + f] = MILLION / f
    else:
        files["reuse/replay.py"] = REUSE / "replay.py"
    for variant, home in kits.items():
        for file in ("manifest.json", "sdk/python/rsl.py"):
            files[variant + "/" + file] = home / file
        environment["binaries"][variant] = {f: inventory(home / f) for f in ("mods", "tools/lib", "library")}
    if create:
        work.mkdir(parents=True)
        template(fixed / "project", key, plan["tasks"][key], kit, legacy)
        for name, path in files.items():
            copy(path, fixed / name)
        environment["source"] = inventory(fixed / "project")
        save(fixed / "environment.json", environment)
        save(work / "locked.json", dict(task=key, utc=now(), freeBytes=shutil.disk_usage(work).free))
    else:
        environment["source"] = inventory(fixed / "project")
        require(same(environment, read(fixed / "environment.json")), "environment or frozen source changed")
        for name, path in files.items():
            require((fixed / name).read_bytes() == path.read_bytes(), "locked file changed " + name)


def open_client(kit, java, folder, cfg, probe):
    # Both kits supply a module called rsl. Resolve the selected SDK afresh at each switch.
    sys.modules.pop("rsl", None)
    client, startup = launch(kit, java, folder, dict(cfg, toolVm=cfg["vm"]), probe=probe)
    require(Path(sys.modules["rsl"].__file__).resolve() == kit / "sdk/python/rsl.py", "unexpected SDK")
    return client, startup


def perform(client, project, key, task, cfg, row, receipts, prior=None, prepare=False):
    stages = row["stages"] = {}
    old = key == "legacy"
    start = time.perf_counter_ns()
    if not old and not prepare:
        with Stage(stages, client, "edit"):
            edit_private(project, task)
    b = build(client, project, task, cfg, stages, receipts, prior["blueprint"] if prior else None)
    row.update(candidateId=b["candidateId"], budget=b["budget"], compileMs=stages["compile"]["ms"])
    if old and not prepare:
        legacy_run(client, project, cfg, b, row, receipts, start)
    elif old:
        row["readyMs"] = elapsed(start)
        row.update(signature=select(b, "revision", "designId", "profileId", "specId", "cells"))
    else:
        row["fact"] = query(client, project, key, task, b, stages, receipts)
        row["readyMs"] = elapsed(start)
    row["totalMs"] = elapsed(start)
    require(b["semanticRevision"] == task["revision"], "different compiler revision")
    row["archiveBytes"] = Path(b["blueprint"]).stat().st_size


def measured(client, project, key, task, cfg, folder, row, prior=None, prepare=False):
    receipts = {}
    meter = Monitor(client.pid, folder, cfg["sampleSeconds"])
    meter.start()
    start = time.perf_counter_ns()
    try:
        perform(client, project, key, task, cfg, row, receipts, prior, prepare)
    finally:
        row["observedWallMs"] = elapsed(start)
        row.update(meter.finish())
        meter.report(start, row, receipts)
        receipts["requests"] = client.requests.copy()
        client.requests.clear()
        for k in ("requestBytes", "responseBytes"):
            row[k] = sum(q[k] for q in receipts["requests"])
        for name, data in receipts.items():
            save(folder / (name + ".json"), data)
    require(not row["samplingErrors"] and row["processTreePeakRss"], "missing process data")
    for k in ("requestBytes", "responseBytes"):
        require(row[k] and row[k] == sum(s[k] for s in row["stages"].values()), "incomplete byte counts")
    if key == "legacy":
        if not prepare:
            require(any(not p["tool"] and p["name"].lower().startswith("java") for p in row["processSamples"]),
                    "missing engine process")
            legacy_review(project, task, row, receipts)
    else:
        local_work(row, receipts, key, task, prior, not prepare)


def attempt(work, key, kit, java, plan, slot, parent=None, probe=False):
    task, cfg = plan["tasks"][key], plan["process"]
    folder = work / slot["id"]
    folder.mkdir()
    prepare = slot["id"] == "parent" or slot["arm"] == "fixture"
    row = dict(slot, state="STARTED", utc=now(), kit=str(kit), probe=probe)
    save(folder / "started.json", row)
    print(row["utc"], key, slot["id"], slot["arm"], flush=True)
    try:
        project = folder / "project"
        shutil.copytree(work / "fixed/project", project)
        client, startup = open_client(kit, java, folder / "session", cfg, probe)
        row.update(startup=startup, pid=client.pid)
        with client:
            if slot["temperature"] == "warm":
                warm = row["warmup"] = {}
                warm_folder = folder / "prepare"
                warm_folder.mkdir()
                baseline = project
                if key == "legacy":
                    baseline = warm_folder / "project"
                    shutil.copytree(work / "fixed/project", baseline)
                measured(client, baseline, key, task, cfg, warm_folder, warm, prepare=True)
                if parent:
                    require(same(parent["signature"], warm["signature"]), "different warm-up parent")
            prior = parent["work"] if key != "legacy" and slot["arm"] == "P" else None
            measured(client, project, key, task, cfg, folder, row, prior, prepare)
            row["sessionMs"] = startup["ms"] + row.get("warmup", {}).get("totalMs", 0) + row["totalMs"]
            row["state"] = "OK"
    except BaseException as exc:
        row.update(state="ERROR", error=str(exc), errorType=type(exc).__name__)
        (folder / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
        if not isinstance(exc, Exception):
            raise
    finally:
        row.update(finished=now(), retainedBytes=tree_size(folder))
        save(folder / "row.json", row)
        with (work / "rows.jsonl").open("a", encoding="utf-8") as out:
            out.write(json.dumps(row, ensure_ascii=False) + "\n")
        print(row["finished"], row["state"], row.get("error", ""), flush=True)
    return row


def run(work, key, kit, legacy, java, plan):
    parent = None
    if key != "legacy":
        if not (work / "parent").exists():
            attempt(work, key, kit, java, plan, dict(id="parent", arm="parent", temperature="cold"))
        parent = read(work / "parent/row.json")
        require(parent["state"] == "OK", "parent unavailable, see parent/row.json")
    for pair in pairs(plan):
        for slot in pair:
            if (work / slot["id"]).exists():
                continue
            home = legacy if key == "legacy" and slot["arm"] != "P" else kit
            attempt(work, key, home, java, plan, slot, parent)
            score(work, key, plan)


def check_archive(folder, kit, legacy, java, cfg, task):
    # A copy of the release's existing run. No job submission or simulation here.
    source = legacy / "preview/twin-fail.rsbp.files"
    project = folder / "project"
    archive = project / "out/runs" / read(source / "report.json")["runId"]
    shutil.copytree(source, archive)
    copy(source.parent / "twin-fail.rsbp", archive / "candidate.rsbp")
    client, _ = open_client(kit, java, folder / "reopen", cfg, True)
    with client:
        report = archive / "report.json"
        ex = client.design_diagnose(project, report, view="explain", limit=1)
        save(folder / "explanation.json", ex)
        problem = ex["problems"][0]
        require(ex["verified"] and same(issue(problem), task["fact"]), "different historical explanation")
        page = client.trace_read(report, project=project, view="evidence",
                                 evidence_ref=problem["evidenceRef"], start=8, end=10, limit=5)
        save(folder / "evidence.json", page)
        samples = [[r["gt"], r["phase"], r["values"]["outB"]] for r in page["records"]]
        require(same(samples, task["samples"]), "different historical samples")
        return dict(id=ex["runId"], fact=issue(problem), samples=samples)


def check(work, kit, legacy, java, plan):
    work.mkdir(parents=True)
    for key in ("program", "legacy"):
        template(work / key / "fixed/project", key, plan["tasks"][key], kit, legacy)

    def probe(key, label, arm, home, parent=None, warm=False):
        slot = dict(id=label, arm=arm, temperature="warm" if warm else "cold")
        r = attempt(work / key, key, home, java, plan, slot, parent, probe=True)
        require(r["state"] == "OK", f"inspect {key}/{label}/failure.txt")
        return r

    parent = probe("program", "parent", "parent", kit)
    a = probe("program", "full", "A", kit, parent)
    p = probe("program", "incremental", "P", kit, parent, True)
    require(same(a["signature"], p["signature"]), "fixture query mismatch")
    audit = twin_check(parent["work"], a["work"], p["work"], True)
    save(work / "program/audit.json", audit)
    require(all(audit["checks"].values()), "see program/audit.json")
    a = probe("legacy", "previous", "fixture", legacy)
    p = probe("legacy", "current", "fixture", kit)
    require(same(a["signature"], p["signature"]), "legacy compile mismatch")
    archive = [check_archive(work / "legacy" / name, home, legacy, java, plan["process"], plan["tasks"]["legacy"])
               for name, home in (("previous", legacy), ("current", kit))]
    require(same(*archive), "same historical member could not be read identically")
    save(work / "check.json", dict(measured=False, physicalRuns=0, millionCompiles=0,
                                   changedBlocks=audit["changedBlocks"], programChecks=len(audit["checks"]),
                                   sameLegacyCompile=a["signature"], historicalMember=archive[0]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--legacy", type=Path, default=LEGACY)
    parser.add_argument("--java", type=Path)
    parser.add_argument("--phase", choices=["check", "lock", "run", "verify", "score"], required=True)
    parser.add_argument("--task", choices=["million", "program", "legacy"])
    args = parser.parse_args()
    work, kit, legacy = args.work.resolve(), args.kit.resolve(), args.legacy.resolve()
    if args.phase == "score":
        key = read(work / "locked.json")["task"]
        for group in score(work, key, read(work / "fixed/local/plan.json")):
            print(key, group["temperature"], group["decision"], group.get("readyMs"))
        return
    java = java_path(args.java)
    plan = read(HERE / "plan.json")
    if args.phase == "check":
        check(work, kit, legacy, java, plan)
        return
    if args.phase == "lock":
        if not args.task:
            parser.error("--task required when locking")
        freeze(work, args.task, kit, legacy, java, plan, True)
        print(work / "locked.json")
        return
    key = read(work / "locked.json")["task"]
    require(args.task in (None, key), "wrong workload")
    freeze(work, key, kit, legacy, java, plan, False)
    if args.phase == "run":
        run(work, key, kit, legacy, java, plan)
    if args.phase == "verify":
        verify(work, key, plan)
    score(work, key, plan)


if __name__ == "__main__":
    main()
