"""P0 first-value comparison. Only the explicit --phase run path starts Minecraft.

    python -B -X utf8 run.py KIT CHECK_DIR --phase check --t02 PATH_TO_T02
    python -B -X utf8 run.py KIT NEW_SERIES --phase lock
    python -B -X utf8 run.py KIT SERIES --phase run [--workload word|stamp]
    python -B -X utf8 run.py KIT SERIES --phase score
"""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import platform
import shutil
import sys
import traceback

import psutil

from measure import launch, measure, preview
from meter import Monitor, Stage, tree_size
from protocol import (HERE, PROTO, ROOT, check_logic, check_native, fact,
                      project, read, same, save, schedule, score, source, texts)


def now():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def java_path(explicit):
    if explicit:
        candidates = [explicit.resolve().parent.parent]
    else:
        candidates = [Path(os.environ.get("JAVA_HOME", "."))]
        if os.name == "nt":
            candidates.extend(sorted((Path(os.environ["ProgramFiles"]) / "Eclipse Adoptium").glob("jdk-25*")))
        if shutil.which("java"):
            candidates.append(Path(shutil.which("java")).resolve().parent.parent)
    for home in candidates:
        java = home / "bin" / ("java.exe" if os.name == "nt" else "java")
        if java.is_file() and (home / "release").is_file() and 'JAVA_VERSION="25.' in (home / "release").read_text():
            return java.resolve()
    raise ValueError("Set JAVA_HOME to a JDK 25 installation or pass --java")


def freeze(work, kit, java, plan, create):
    env = dict(platform=platform.platform(), cpu=platform.processor(), cpus=os.cpu_count(),
               ram=psutil.virtual_memory().total, python=sys.version, psutil=psutil.__version__,
               java=str(java), kit=str(kit), engine=os.environ.get("RSL_ENGINE_HOME", "kit resolver"),
               engineMods=os.environ.get("RSL_ENGINE_MODS", ""), schedule=list(schedule(plan)))
    sources = {p.name: p for p in HERE.glob("*.py")}
    sources.update({task["file"]: source(task) for task in plan["workloads"]})
    sources.update({"plan.json": HERE / "plan.json", "rsl.lock": PROTO / "rsl.lock",
                    "manifest.json": kit / "manifest.json", "lab-fabric.json": kit / "examples/twin/profiles/lab-fabric.json",
                    "rsl.py": kit / "sdk/python/rsl.py", "java-release": java.parent.parent / "release"})
    files = [p for folder in ("tools/lib", "mods") for p in sorted((kit / folder).glob("*.jar"))]
    env["binaries"] = {p.relative_to(kit).as_posix(): [p.stat().st_size, p.stat().st_mtime_ns] for p in files}
    frozen = work / "fixed"
    if create:
        work.mkdir(parents=True)
        frozen.mkdir()
        for name, src in sources.items():
            shutil.copyfile(src, frozen / name)
        save(frozen / "environment.json", env)
        save(work / "locked.json", dict(utc=now(), arms=len(env["schedule"]), freeBytes=shutil.disk_usage(work).free))
    else:
        if not same(env, read(frozen / "environment.json")):
            raise ValueError("Locked workload, kit or environment changed")
        for name, src in sources.items():
            if (frozen / name).read_bytes() != src.read_bytes():
                raise ValueError(f"Locked input changed: {name}")


def check(work, kit, java, plan, t02):
    work.mkdir(parents=True)
    word, stamp = plan["workloads"]
    result = dict(measured=False, physicalRuns=0, armsPlanned=len(list(schedule(plan))))
    if t02:
        old = t02 / "bad/0001"
        logic, native = read(old / "preview.json"), read(old / "native.json")
        rows = read(ROOT / "evidence/wide-v14/comparison/readback.json")
        comparison, = [r for r in rows if r["runId"] == native["runId"]]
        if check_logic(logic, word) or check_native(comparison, word):
            raise ValueError("archived WordStep does not establish the preregistered first fact")
        if texts(word)[1] != (old / "src" / word["file"]).read_text(encoding="utf-8"):
            raise ValueError("different WordStep source")
        result["oldMember"] = dict(runId=native["runId"], logic=fact(logic["firstMismatch"], False),
                                   native=fact(comparison["firstDifference"], True))
    p, file, bad = project(work / "stamp", kit, stamp, plan)
    cfg = plan["process"]
    client, startup = launch(kit, java, work / "probe", cfg, probe=True)
    with client:
        for label in ("correct", "fault"):
            if label == "fault":
                file.write_bytes(bad)
            monitor = Monitor(client.pid, work, cfg["sampleSeconds"])
            monitor.start()
            stages, receipts = {}, {}
            try:
                with Stage(stages, client, "inspect"):
                    inspect = client.project_inspect(p)
                page = preview(client, str(p), stamp, cfg, inspect, stages, receipts)
            finally:
                memory = monitor.finish()
                receipts["requests"] = client.requests.copy()
                client.requests.clear()
                save(work / (label + ".json"), dict(startup=startup, stages=stages, memory=memory, receipts=receipts))
            if label == "correct" and (not page["complete"] or page["match"] != stamp["checkpoints"]):
                raise ValueError("control did not match")
            if label == "fault" and check_logic(page, stamp):
                raise ValueError(check_logic(page, stamp))
            if not all(s["requestBytes"] and s["responseBytes"] for s in stages.values()) or not memory["processTreePeakRss"]:
                raise ValueError("instrumentation unavailable")
            for key in ("requestBytes", "responseBytes"):
                if sum(s[key] for s in stages.values()) != sum(q[key] for q in receipts["requests"]):
                    raise ValueError("request accounting differs from stages")
            result[label] = dict(match=page["match"], mismatch=page["mismatch"], first=fact(page.get("firstMismatch"), False))
    save(work / "check.json", result)
    print(json.dumps(result, ensure_ascii=False), flush=True)


def summarize(work):
    plan = read(work / "fixed/plan.json")
    rows, interrupted = [], []
    for record in sorted((work / "arms").glob("*/started.json")):
        file = record.with_name("row.json")
        if file.exists():
            rows.append(read(file))
        else:
            interrupted.append(read(record))
    notes = work / "disturbances.json"
    disturbances = read(notes) if notes.exists() else {}
    summary = score(plan, rows, disturbances)
    initial = read(work / "locked.json")["freeBytes"]
    minimum = min([initial] + [r["volumeFreeMinimum"] for r in rows if "volumeFreeMinimum" in r])
    save(work / "summary.json", dict(armsRecorded=len(rows), interrupted=interrupted,
                                     retainedBytes=tree_size(work), sampledVolumeFreeDropBytes=initial - minimum,
                                     disturbances=disturbances, groups=summary))
    return summary


def run_workload(work, kit, java, plan, task):
    active = None
    client = None
    try:
        for scheduled in schedule(plan):
            if scheduled["workload"] != task["id"]:
                continue
            folder = work / "arms" / scheduled["id"]
            if folder.exists():
                continue
            folder.mkdir(parents=True)
            row = dict(scheduled, started=now(), state="STARTED", problems=[])
            receipts = {}
            save(folder / "started.json", row)
            print(row["started"], row["id"], row["arm"], flush=True)
            try:
                if row["temperature"] == "cold":
                    if client:
                        client.close()
                        client = None
                    client, startup = launch(kit, java, work / "sessions" / row["session"], plan["process"])
                    active = None
                else:
                    if active != row["session"] or client is None:
                        raise ValueError("WARM_SESSION_LOST")
                    startup = dict(ms=0, requestBytes=0, responseBytes=0)
                measure(client, startup, folder, kit, task, plan, row, receipts)
                if row["temperature"] == "cold" and row["state"] == "OK":
                    active = row["session"]
            except BaseException as ex:
                row.update(state="ERROR", error=str(ex), failureType=type(ex).__name__)
                row["problems"].append(type(ex).__name__ + ": " + str(ex))
                (folder / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
                if not isinstance(ex, Exception):
                    raise
            finally:
                for name, data in receipts.items():
                    save(folder / (name + ".json"), data)
                row.update(finished=now(), retainedBytes=tree_size(folder))
                save(folder / "row.json", row)
                with (work / "rows.jsonl").open("a", encoding="utf-8") as dest:
                    dest.write(json.dumps(row, ensure_ascii=False) + "\n")
                print(row["finished"], row["state"], row.get("firstMs"), row.get("totalMs"), row["problems"], flush=True)
                summarize(work)
    finally:
        if client:
            client.close()


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("kit", type=Path)
    ap.add_argument("work", type=Path)
    ap.add_argument("--phase", choices=["check", "lock", "run", "score"], required=True)
    ap.add_argument("--java", type=Path)
    ap.add_argument("--t02", type=Path)
    ap.add_argument("--workload", choices=["word", "stamp"])
    args = ap.parse_args()
    work, kit = args.work.resolve(), args.kit.resolve()
    if args.phase == "score":
        for row in summarize(work):
            print(row["workload"], row["temperature"], row["decision"], row.get("firstMs"))
        return
    java = java_path(args.java)
    plan = read(HERE / "plan.json")
    if args.phase == "check":
        check(work, kit, java, plan, args.t02)
        return
    freeze(work, kit, java, plan, args.phase == "lock")
    if args.phase == "lock":
        print(work / "locked.json")
        return
    for task in plan["workloads"]:
        if not args.workload or args.workload == task["id"]:
            run_workload(work, kit, java, plan, task)


if __name__ == "__main__":
    main()
