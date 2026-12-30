"""W3. Recheck an independent bend in memory and recompile with the interfering blocks installed."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent))
from wires import TEST, load, materials, project, require, run_cli, save, xyz


def build(case, status, limit=None, extra=""):
    root = work / case
    args = ["compile", "--budget", "@" + str(work / "budget.json")]
    if case == "stalled":
        project(kit, root, case)
        args += ["--test", TEST]
    else:
        (root / "src").mkdir(parents=True)
        (root / "profiles").mkdir()
        shutil.copyfile(kit / "examples/twin/profiles/lab-fabric.json", root / "profiles/lab-fabric.json")
        shutil.copyfile(HERE / "rsl.lock", root / "rsl.lock")
        manifest = (HERE / "rsl.toml").read_text(encoding="utf-8")
        (root / "rsl.toml").write_text(manifest.replace("bench.routes.ClockTree", "proof.bend.Bend")
                                     .replace("bench.routes", "proof.bend"), encoding="utf-8")
        src = (HERE.parent / "blind/Bend.rsl").read_text(encoding="utf-8")
        if extra:
            src = src.replace("    if collide {", "    place Injector() as neighbor at (0,0,0) fixed\n    if collide {")
            src += "\ncomponent Injector {\n" + extra + "\n}\n"
        (root / "src/Bend.rsl").write_text(src, encoding="utf-8", newline="\n")
        if limit:
            save(root / "limit.json", dict(limit=limit))
            args += ["--parameters", "@" + str(root / "limit.json")]
    result = run_cli(kit, work, root, root, "compile", args)
    require(result["status"] == status, (case, result.get("message"), result["status"]))
    facts[case] = {k: result[k] for k in ("status", "candidateId", "cells", "message") if k in result}
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--native", action="store_true", help="Run the unmodified Crossing test on an isolated server")
    args = parser.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    if args.native:
        root = work / "base"
        b = load(root / "compile.json")
        spec = load(work / "result.json")["base"]
        require(b["candidateId"] == spec["candidateId"], spec)
        folder = work / ("crossing-%03d" % (1 + len(list(work.glob("crossing-*")))))
        folder.mkdir()
        cfg = run_cli(kit, work, root, folder, "compile",
                      ["compile", "--budget", "@" + str(work / "budget.json"), "--test", "proof.bend.Crossing"])
        require(cfg["status"] == "STATIC_OK" and cfg["cells"] == b["cells"], cfg.get("message"))
        require(cfg["designId"] == b["designId"], "different design")
        result = run_cli(kit, work, root, folder, "native",
                         ["test", "--blueprint", cfg["blueprint"], "--spec-id", cfg["specId"],
                          "--root-job-id", cfg["rootJobId"], "--results", str(work / "trials"), "--offline"])
        require(result.get("candidateId") == cfg["candidateId"] and result.get("specId") == cfg["specId"], folder)
        print(result["status"], result["runId"], result["assertions"], result["advancedGt"])
        require(result["status"] == "PASS" and result["assertions"] == 3, folder)
        trial, = load(Path(result["report"]).parent / "observations.json")["trials"]
        wave = {}
        for port in ("start", "finish"):
            changes = wave[port] = []
            previous = 0
            for sample in trial["samples"]:
                if sample["phase"] == "post" and sample["gt"] >= 0:
                    actual = sample["contacts"][port]
                    if actual != previous:
                        changes.append([sample["gt"], actual])
                        previous = actual
        require(wave == {"start": [[0, 15], [20, 0]], "finish": [[8, 15], [28, 0]]}, wave)
        save(folder / "wave.json", wave)
        raise SystemExit
    work.mkdir(parents=True, exist_ok=True)
    os.environ.setdefault("JAVA_TOOL_OPTIONS", "-Xmx256m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -XX:+UseSerialGC")
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"
    facts = {}
    save(work / "budget.json", dict(work=2000000))
    good = build("base", "STATIC_OK")
    check = subprocess.run([java, "-cp", kit / "tools/lib/*", HERE / "AuditBend.java", good["blueprint"]],
                           cwd=work, stdout=subprocess.PIPE)
    audit = facts["review"] = json.loads(check.stdout)
    save(work / "review.json", audit)
    check.check_returncode()
    short = build("short", "NO_SOLUTION", "2gt")
    require("at least 8gt in fixed repeaters" in short["message"], short["message"])
    build("boundary", "STATIC_OK", "8gt")
    build("stalled", "SEARCH_STALLED")

    near, far, back = [xyz(audit[k]) for k in ("near", "far", "back")]
    x, y, z = far
    direction = {(1, 0): "+X", (-1, 0): "-X", (0, 1): "+Z", (0, -1): "-Z"}[near[0]-x, near[2]-z]
    for case, extra in {
        "constant": f"    self{list(near)} = mc.redstone_block",
        "relay": f"""    self{list(near)} = mc.stone
    self[{x},{y-1},{z}] = mc.stone
    self{list(far)} = repeater(output = {direction}, delay = 1rt)
    self{list(back)} = mc.redstone_block""",
    }.items():
        b = build(case, "STATIC_OK", extra=extra)
        grid = materials(load(Path(b["blueprint"]).parent / "ir/physical.json"))
        dust = [p for p, (block, _, owner) in grid.items() if owner.startswith("connect[")
                and block == "minecraft:redstone_wire"]
        distance = min(sum(abs(a-b) for a, b in zip(near, p)) for p in dust)
        require(distance > 1 and grid[near][2] == "neighbor", case)
        facts[case]["nearestDust"] = distance
    save(work / "result.json", facts)
    print(work / "result.json")
