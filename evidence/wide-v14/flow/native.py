"""Prepare the D3 projects. Only --phase run starts Minecraft.

python -B -X utf8 native.py KIT NEW_WORK --phase compile
python -B -X utf8 native.py KIT WORK --phase run
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess


HERE = Path(__file__).resolve().parent
CASES = {"Ring": "Revisit", "Buffer": "Deadline"}


def prepare(kit, project, name):
    (project / "src").mkdir(parents=True)
    (project / "profiles").mkdir()
    profile = Path("profiles/lab-fabric.json")
    shutil.copyfile(kit / "examples/twin" / profile, project / profile)
    shutil.copyfile(HERE / (name + ".rsl"), project / "src" / (name + ".rsl"))
    (project / "rsl.toml").write_text(f"""[project]
name = "bench.flow"
version = "0.1.0"
language = "1.0"
semanticRevision = "rsl-1.0-draft.4"
entry = "bench.flow.{name}"

[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/lab-fabric.json"
""", encoding="utf-8")
    lock = dict(format=2, language="1.0", semanticRevision="rsl-1.0-draft.4", minecraft="26.4.1",
                loader="fabric", roots={}, packages={})
    (project / "rsl.lock").write_text(json.dumps(lock) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("kit", type=Path)
    ap.add_argument("work", type=Path)
    ap.add_argument("--phase", choices=["compile", "run"], required=True)
    args = ap.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    command = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    env = dict(os.environ, RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "state/jobs"),
               RSL_LIBRARY=str(kit / "library"), TEMP=str(work), TMP=str(work))
    if args.phase == "compile":
        work.mkdir(parents=True)
        env.setdefault("JAVA_TOOL_OPTIONS", "-Xmx320m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1")
    for name, test in CASES.items():
        folder = work / name
        project = folder / "project"
        compiled = folder / "compile.json"
        if args.phase == "compile":
            prepare(kit, project, name)
            options = ["compile", "--test", "bench.flow." + test]
            output = compiled
        else:
            build = json.loads(compiled.read_bytes())
            options = ["test", "--blueprint", build["blueprint"], "--spec-id", build["specId"],
                       "--root-job-id", build["rootJobId"], "--results", work / "trials", "--offline"]
            output = folder / ("run-%03d.json" % (1 + len(list(folder.glob("run-*.json")))))
        with output.open("xb") as stdout, output.with_suffix(".stderr").open("xb") as stderr:
            subprocess.run([command, *options, "--project", project, "--json"], env=env, cwd=work,
                           stdout=stdout, stderr=stderr)
        result = json.loads(output.read_bytes())
        print(test, result.get("status"), result.get("report", result.get("message", "")), flush=True)
        if args.phase == "compile" and "blueprint" not in result:
            raise ValueError(result)
        if args.phase == "run" and (not result.get("report") or build["candidateId"] != result["candidateId"]
                                    or build["specId"] != result["specId"]):
            raise ValueError(output)


if __name__ == "__main__":
    main()
