"""Run the assembly fixtures through a specific distribution with Java 25."""
from __future__ import annotations

import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

BASE = Path(__file__).resolve().parent


def read(path):
    return Path(path).read_text(encoding="utf-8-sig")


def write(path, value):
    Path(path).write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def find_jdk(given):
    roots = [given, os.environ.get("JAVA_HOME")]
    if os.name == "nt":
        roots.extend(Path(os.environ.get("ProgramFiles", "C:/Program Files")).glob("Eclipse Adoptium/jdk-25*"))
    if shutil.which("javac"):
        roots.append(Path(shutil.which("javac")).resolve().parents[1])
    for item in roots:
        if not item:
            continue
        home = Path(item)
        release = home / "release"
        if release.is_file() and 'JAVA_VERSION="25' in read(release):
            suffix = ".exe" if os.name == "nt" else ""
            return [str(home / "bin" / (name + suffix)) for name in ("java", "javac")]
    raise RuntimeError("需要 JDK 25，可通过 --jdk 指定根目录")


def coordinate(pos):
    return ",".join(str(pos[key]) for key in "xyz")


def bounds_table(report, destination):
    table = [
        "# A01 分区边界", "",
        "坐标为蓝图中的闭区间整数格。运行边界另计声明通行区、操作净空与已知机械行程。", "",
        "| 工程 | 分区 | 维度 | 锚点 | 初始最小格 | 初始最大格 | 运行最小格 | 运行最大格 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for row in report["cases"]:
        for part in row.get("parts", []):
            cells = [coordinate(part[key]) for key in ("anchor", "min", "max", "runMin", "runMax")]
            table.append("| " + " | ".join([row["case"], part["id"], part["dimension"], *cells]) + " |")
    table += ["", "## 负例定位", "", "| 工程 | 阶段 | 诊断 | 行 | 列 |", "|---|---|---|---:|---:|"]
    for row in report["cases"]:
        if "diagnostic" in row:
            table.append(f'| {row["case"]} | {row["stage"]} | {row["diagnostic"]} | {row["source"]["line"]} | {row["source"]["column"]} |')
    destination.write_text("\n".join(table) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kit", type=Path, required=True)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--profile", type=Path)
    parser.add_argument("--legacy", type=Path)
    parser.add_argument("--jdk", type=Path)
    args = parser.parse_args()
    kit = args.kit.resolve()
    out = args.results.resolve()
    if out.exists() and any(out.iterdir()):
        raise ValueError(f"请使用新的结果目录，避免改写已保存的候选。{out}")
    out.mkdir(parents=True, exist_ok=True)
    profile = (args.profile or kit / "examples/twin/profiles/lab-fabric.json").resolve(strict=True)
    java, javac = find_jdk(args.jdk)
    manifest = json.loads(read(kit / "manifest.json"))
    env = os.environ.copy()
    env.update(RSL_HOME=str(kit), RSL_JOBS=str(out / "jobs"), RSL_LIBRARY=str(kit / "library"))
    classes = out / "classes"
    classes.mkdir()
    libs = str(kit / "tools/lib/*")
    cp = os.pathsep.join([str(classes), libs])
    vm = [java, "-Xmx1500m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
    subprocess.run([javac, "-encoding", "UTF-8", "-cp", libs, "-d", classes, BASE / "CheckSpace.java"],
                   check=True, cwd=out, env=env)
    options = [BASE / "cases", profile, out / "assembly"]
    if args.legacy:
        options.append(args.legacy.resolve(strict=True))
    run = subprocess.run([*vm, "-cp", cp, "dev.rsl.tools.CheckSpace", *options], cwd=out, env=env,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / "compile.log").write_bytes(run.stdout)
    print(run.stdout.decode("utf-8", "replace"), end="", flush=True)
    run.check_returncode()
    report = json.loads(read(out / "assembly/results.json"))
    bounds_table(report, out / "boundaries.md")

    project = out / "project"
    shutil.copytree(BASE / "project", project)
    (project / "profiles").mkdir(exist_ok=True)
    shutil.copyfile(profile, project / "profiles/lab-fabric.json")
    command_log = []

    def cli(name, *command, rejected=False):
        arguments = [str(p) for p in command]
        proc = subprocess.run([*vm, "-cp", libs, "dev.rsl.tools.Main", *arguments, "--json"],
                              cwd=project, env=env, capture_output=True)
        (out / (name + ".json")).write_bytes(proc.stdout)
        if proc.stderr:
            (out / (name + ".stderr")).write_bytes(proc.stderr)
        command_log.append({"case": name, "command": arguments, "exit": proc.returncode})
        write(out / "commands.json", command_log)
        if not rejected:
            proc.check_returncode()
        elif not proc.returncode:
            raise AssertionError("unexpectedly accepted " + name)
        return json.loads(proc.stdout)

    six = cli("six", "compile", "verification.rig.PulseRack", "--project", project, "--out", out / "six")
    if six["cells"] != 16 or "verification.rig.Timing" not in six["tests"]:
        raise AssertionError("six-body project")
    three = cli("joined", "compile", "verification.link.Joinery", "--project", project, "--out", out / "joined")
    if {p["id"] for p in three["parts"]} != {"south", "north", "hub"}:
        raise AssertionError("named partitions")
    bearing = cli("bearing", "compile", "verification.turn.Bearing", "--project", project, "--out", out / "bearing")
    mount = {"at": [-500, 70, 21], "up": "+Y", "forward": "+X", "mirror": "Z", "anchor": "offset"}
    location = ("space", bearing["blueprint"], "--instance", "arm.leaf", "--part-id", "main", "--mount", json.dumps(mount))
    forward = cli("forward", *location, "--local", "[3,0,1]")
    reverse = cli("reverse", *location, "--world", json.dumps(forward["world"]))
    if coordinate(forward["world"]) != "-480,68,19" or reverse["local"] != forward["local"] or reverse["cell"]["block"] != "minecraft:glass":
        raise AssertionError("anchor round trip")
    point = cli("point", *location, "--local", "[-2.25,1.5,-4.5]", "--velocity", "[1,-2,3]")
    undo = cli("point-inverse", *location, "--world", json.dumps(point["world"]), "--velocity", json.dumps(point["worldVelocity"]))
    if point["world"] != [-485.25,69.5,13.5] or point["worldVelocity"] != [1,-2,3] or undo["local"] != point["local"] or undo["localVelocity"] != point["localVelocity"]:
        raise AssertionError("continuous point or velocity did not reverse")
    difference = cli("slot-diff", "diff", out / "assembly/hold.rsbp", out / "assembly/relocate.rsbp")
    transfers = [v for v in difference["changes"] if v["kind"] == "slot" and v["change"] == "moved"]
    if len(transfers) != 1:
        raise AssertionError("slot movement was lost in the blueprint comparison")
    changed = transfers[0]
    if any((changed[k]["id"], changed[k]["count"], changed[k]["slot"]) != ("minecraft:stone", 5, expected)
           for k, expected in (("before", 0), ("after", 1))):
        raise AssertionError("slot movement changed contents or quantity")

    batch = project / "src/batch.rsl"
    batch.write_text(read(BASE / "cases/boundclear.rsl").replace("module verification.rig", "module verification.batch"), encoding="utf-8")
    rejected = cli("batch", "compile", "verification.batch.PulseRack", "--project", project, "--out", out / "batch", rejected=True)
    if "ATTACHED_INVENTORY" not in str(rejected) or (out / "batch/candidate.rsbp").exists():
        raise AssertionError("partial write on failed batch")
    revision = {k: manifest.get(k) for k in ("build", "version", "semanticRevision", "minecraft")}
    summary = {"distribution": revision, "profile": report["summary"]["profile"],
               "performedUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "compiler": report["summary"],
               "cli": {"six": six["status"], "joined": three["status"], "bearing": bearing["status"],
                       "batch": "ATTACHED_INVENTORY", "slotMovement": [0, 1], "local": reverse["local"], "partition": reverse["partition"],
                       "world": reverse["world"], "material": reverse["cell"]["block"],
                       "worldPoint": point["world"], "velocity": point["worldVelocity"]}, "status": "PASS"}
    write(out / "summary.json", summary)
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
