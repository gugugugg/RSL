"""Build a processor and optionally run it on an installed Minecraft server.

    python -X utf8 native.py KIT WORK sample
    python -X utf8 native.py KIT WORK sample --phase run
    python -X utf8 native.py KIT WORK fib --parent WORK/sample --phase all

Only 'run' and 'all' start a world. 'read' never launches a JVM or a new trial.
Use a new WORK for a repeat or for a different kit.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

sys.dont_write_bytecode = True
from verify import HERE, CASES, TEST, assertions, load, require, save


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("case", choices=(*CASES, "blind"))
    parser.add_argument("--phase", choices=("compile", "run", "all", "read"), default="compile")
    parser.add_argument("--parent", type=Path, help="another case directory containing compile.json")
    challenge = HERE / "challenges/Blind.rsl"
    parser.add_argument("--blind-file", type=Path,
                        default=challenge if challenge.is_file() else HERE.parent / "blind/Blind.rsl")
    parser.add_argument("--unit-time", default="1000gt")
    parser.add_argument("--heap", default="6g")
    parser.add_argument("--work-budget", default=1000000000, type=int)
    args = parser.parse_args()
    base = args.work.resolve() / args.case
    kit = args.kit.resolve()
    exe = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    project = base / "project"
    target = "bench.r16.DoublePress" if args.case == "blind" else TEST
    preview = base / "preview.json"
    build = base / "compile.json"
    trial = base / "native.json"

    def cli(name, command):
        argv = [str(exe), *command, "--project", str(project), "--json"]
        opts = f"-Xmx{args.heap} -XX:ActiveProcessorCount=4 -Drsl.progressGt=3000"
        env = dict(os.environ, RSL_LOGIC_TRACE="split", RSL_ENGINE_TIER1="0",
                   JAVA_TOOL_OPTIONS=opts, RSL_STATE_HOME=str(base / "state"),
                   RSL_JOBS=str(base / "state/jobs"), RSL_LIBRARY=str(kit / "library"))
        raw = base / (name + ".json")
        receipt = base / (name + "-command.json")
        command = dict(argv=argv, vm=opts, cwd=str(base))
        save(receipt, command)
        print(name, base, flush=True)
        start = time.perf_counter()
        with raw.open("xb") as out, raw.with_suffix(".stderr").open("xb") as err:
            result = subprocess.run(argv, stdout=out, stderr=err, env=env, cwd=base)
        command.update(exitCode=result.returncode, seconds=round(time.perf_counter() - start, 3))
        save(receipt, command)
        require(raw.stat().st_size > 0, f"no result, see {raw.with_suffix('.stderr')}")
        data = load(raw)
        print(name, data.get("status", data.get("kind")), command["seconds"], "s", flush=True)
        if result.returncode:
            raise SystemExit(f"{raw}: {data.get('message', data.get('status', result.returncode))}")
        return data

    if args.phase in ("compile", "all"):
        require(exe.is_file(), str(exe))
        require(not base.exists(), f"choose a fresh case directory: {base}")
        parameters = {"unitTime": args.unit_time}
        if args.case == "blind":
            require(args.blind_file.is_file(), f"provide --blind-file: {args.blind_file}")
        else:
            parameters["choice"] = list(CASES).index(args.case)
        (project / "profiles").mkdir(parents=True)
        shutil.copytree(HERE / "src", project / "src")
        if args.case == "blind":
            shutil.copyfile(args.blind_file, project / "src/Blind.rsl")
        for name in ("rsl.toml", "rsl.lock"):
            shutil.copyfile(HERE / name, project / name)
        profile = "profiles/lab-fabric.json"
        shutil.copyfile(kit / "examples/twin" / profile, project / profile)
        save(base / "budget.json", dict(work=args.work_budget))
        save(base / "params.json", parameters)
        params = ["--test-parameters", "@" + str(base / "params.json")]
        p = cli("preview", ["logic-preview", target, *params, "--budget", "@" + str(base / "budget.json")])
        if args.case in CASES:
            assertions(args.case, p)
        else:
            require(p.get("complete") and p["match"] == 229 and not p["mismatch"] and len(p["edges"]) == 18, preview)
        parent = (["--incremental-from", load(args.parent.resolve() / "compile.json")["blueprint"]]
                  if args.parent else [])
        result = cli("compile", ["compile", "--test", target, *params, "--root-job-id", p["rootJobId"],
                                 "--profile-id", p["profileId"], "--revision", p["revision"], *parent])
        require(result["status"] == "STATIC_OK", build)
        for field in ("designId", "revision", "parameters", "profileId", "rootJobId", "semanticRevision"):
            require(result[field] == p[field], field)
        print(result["cells"], "cells", result["blueprint"], flush=True)
    if args.phase in ("run", "all"):
        b = load(build)
        require(not trial.exists(), f"record already exists, use --phase read: {trial}")
        cli("native", ["test", "--blueprint", b["blueprint"], "--spec-id", b["specId"], "--root-job-id",
                       b["rootJobId"], "--results", str(base / "trials"), "--offline"])
    if args.phase != "compile":
        b, report = load(build), load(trial)
        for field in ("designId", "candidateId", "specId", "profileId"):
            require(report[field] == b[field], field)
        print(report["status"], report["advancedGt"], "gt", report["runId"], flush=True)
        observed = Path(report["report"]).parent
        local = base / "trials" / report["runId"]
        if local.is_dir():
            observed = local
        subprocess.run([sys.executable, "-B", "-X", "utf8", str(HERE / "observe.py"), str(build), str(preview),
                        str(observed), "--out", str(base / "readings.json")], check=True)
        require(report["status"] == "PASS" and not report.get("measurementOnly") and
                report["assertions"] > 0 and report.get("assertionStatus", "PASS") == "PASS", trial)
        require(load(base / "readings.json")["comparison"] == "MATCH", base / "readings.json")


if __name__ == "__main__":
    main()
