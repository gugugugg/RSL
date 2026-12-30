"""W2. Compare the same RSL projects with two unpacked kits.

    python -X utf8 verify.py REFERENCE IMPROVED WORK --phase compile
    python -X utf8 verify.py REFERENCE IMPROVED WORK --phase run
    python -X utf8 verify.py REFERENCE IMPROVED WORK --phase verify

Only run starts Minecraft. Pass --case clock or --case bus to select one pair.
"""
import argparse
from collections import Counter
import math
from pathlib import Path
import shutil
import sys
import time

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent))
from wires import actual_edges, load, materials, require, run_cli, save, xyz

CASES = {"clock": "bench.routes.Tick", "bus": "bench.routes.Transfer"}
SIDES = ("reference", "improved")
BUDGET = dict(work=500000, expansions=80000)
PREFERENCES = ["materials", "volume"]


def lanes(case):
    if case == "clock":
        for name, port, limit in (("near", "tapA", 8), ("middle", "tapB", 10), ("remote", "tapC", 12)):
            yield "beat", port, "source.trunk", name + ".clockIn", limit
    else:
        for i in range(4):
            yield f"send[{i}]", f"read[{i}]", f"upper.pins[{i}]", f"lower.lanes[{i}]", 4


def build(kit, folder, case):
    project = folder / "project"
    (project / "profiles").mkdir(parents=True)
    shutil.copytree(HERE / "src", project / "src")
    for file in ("rsl.toml", "rsl.lock"):
        shutil.copyfile(HERE / file, project / file)
    profile = "profiles/lab-fabric.json"
    shutil.copyfile(kit / "examples/twin" / profile, project / profile)
    save(folder / "budget.json", BUDGET)
    begin = time.perf_counter()
    b = run_cli(kit, folder, project, folder, "compile", [
        "compile", "--test", CASES[case], "--budget", "@" + str(folder / "budget.json")])
    save(folder / "build.json", dict(kit=str(kit), seconds=time.perf_counter() - begin))
    require(b["status"] == "STATIC_OK", b.get("message", b["status"]))
    print(case, folder.name, b["cells"], "cells", b["candidateId"], flush=True)


def run(kit, folder):
    b = load(folder / "compile.json")
    require(str(kit) == load(folder / "build.json")["kit"], "use the same kit for this trial")
    run_dir = folder / f"run-{len(list(folder.glob('run-*'))) + 1:03}"
    run_dir.mkdir()
    result = run_cli(kit, folder, folder / "project", run_dir, "native",
                     ["test", "--blueprint", b["blueprint"], "--spec-id", b["specId"],
                      "--root-job-id", b["rootJobId"], "--results", str(folder / "trials"), "--offline"])
    print(folder, result["status"], result.get("runId"), flush=True)
    require(result.get("report"), result.get("message", "missing native report"))
    save(folder / "latest.json", dict(folder=run_dir.name, runId=result["runId"]))


def box_volume(low, high):
    return math.prod(b - a + 1 for a, b in zip(low, high))


def physical(folder, case):
    b = load(folder / "compile.json")
    candidate = folder / "project/out/candidates" / b["candidateId"]
    ir, scenario = load(candidate / "ir/physical.json"), load(candidate / "scenario.json")
    require(scenario["name"] == CASES[case] and scenario["specId"] == b["specId"]
            and ir["candidateId"] == b["candidateId"], "candidate or test identity")
    meta = ir["metadata"]
    layout, grid = meta["layout"], materials(ir)
    require(layout["priority"] == "PRIORITY" and list(layout["objectives"]) == PREFERENCES, "preference order")
    require(meta["networkAudit"]["method"] == "assembled-blocks" and not layout["unknown"], "missing physical audit")
    budget = b["budget"]
    require(all(budget["limits"][key] == value for key, value in BUDGET.items()), budget["limits"])
    fixed = {p: c for p, c in grid.items() if not c[2].startswith("connect[")}
    bill = Counter(c[0] for c in grid.values())
    scores = layout["estimates"]
    require(len(grid) == len(ir["cells"]) == b["cells"] == scores["materials"] and bill == b["counts"], "bill")
    low, high = tuple(map(min, zip(*grid))), tuple(map(max, zip(*grid)))
    require(box_volume(low, high) == scores["volume"], "material bounds")
    part, = ir["parts"]
    headroom = set()
    for (x, y, z), (block, state, owner) in grid.items():
        if block in ("minecraft:redstone_wire", "minecraft:repeater"):
            require(grid[x, y - 1, z][0] == "minecraft:stone", ("support", x, y, z))
            if owner.startswith("connect["):
                headroom.add((x, y + 1, z))
    require(headroom.isdisjoint(grid), "blocked route headroom")
    paths = {}
    for source, dest, driver, receiver, limit in lanes(case):
        lane = layout["timing"][receiver]
        public = layout["timing"][f"{source}->{dest}"]
        require(lane["driver"] == driver and lane["power"] >= 1 and lane["fanout"] == (3 if case == "clock" else 1)
                and public["gt"] <= public["latestGt"] == limit, (source, dest))
        require(public["gt"] == lane["gt"] + (4 if case == "clock" else 2), "endpoint delay")
        paths[dest] = dict(source=source, driver=driver, receiver=receiver, power=lane["power"], skewGt=lane["skewGt"],
                           routeGt=lane["gt"], publicGt=public["gt"], limitGt=limit, slackGt=limit-public["gt"])
    worst = min(p["slackGt"] for p in paths.values())
    space = meta["spaceUsage"]["main"]
    facts = dict(candidateId=b["candidateId"], specId=b["specId"], revision=b["revision"], designId=b["designId"],
                 compilerBuild=b["compilerBuild"], profileId=b["profileId"], work=budget["used"],
                 workCounts=budget["counts"], search=layout["work"]["counts"], seconds=load(folder / "build.json")["seconds"],
                 bill=dict(bill), estimates=scores, fixedCells=len(fixed), routedCells=len(grid)-len(fixed),
                 bounds=[low, high], deploymentVolume=box_volume(xyz(part["runMin"]), xyz(part["runMax"])),
                 clearance=space["clearance"], routeHeadroom=len(headroom), paths=paths, worstSlackGt=worst,
                 worstReceivers=[k for k, v in paths.items() if v["slackGt"] == worst])
    return facts, fixed, layout, scenario, grid


def compare(work, case):
    before, after = (physical(work / case / side, case) for side in SIDES)
    a, b = before[0], after[0]
    for key in ("revision", "profileId", "designId", "specId"):
        require(a[key] == b[key], f"different {key}")
    require(before[1] == after[1], "changed fixed cells")
    require(before[3] == after[3], "changed scenario")
    for key in ("links", "latencies", "ports", "exposed", "bounds", "reserved", "transforms", "requirements",
                "occupied", "motion", "connectorChoices", "objectives"):
        require(before[2][key] == after[2][key], f"different layout constraints: {key}")
    for pin, old in a["paths"].items():
        new = b["paths"][pin]
        require(new["publicGt"] == old["publicGt"] and new["skewGt"] <= old["skewGt"]
                and new["power"] >= old["power"], (pin, old, new))
    left, right = ([f["estimates"][k] for k in PREFERENCES] for f in (a, b))
    require(right < left, (case, "no strict priority improvement", left, right))
    summary = dict(priority=PREFERENCES, limits=BUDGET, reference=a, improved=b, savedMaterials=left[0]-right[0])
    save(work / case / "comparison.json", summary)
    print(case, left, "->", right, "worst slack", b["worstSlackGt"], "gt", flush=True)
    return before, after


def trial_evidence(folder, case, data):
    facts, _, _, scenario, grid = data
    latest = load(folder / "latest.json")
    launch = load(folder / latest["folder"] / "native.json")
    directory = folder / "trials" / latest["runId"]
    report, raw = load(directory / "report.json"), load(directory / "observations.json")
    for doc in (launch, report, raw):
        require(doc["runId"] == latest["runId"] and doc["candidateId"] == facts["candidateId"]
                and doc["specId"] == facts["specId"] and doc["profileId"] == facts["profileId"], "trial identity")
    require(report["complete"] and report["status"] == launch["status"] == "PASS",
            (directory, report["status"], report["diagnostics"][:2]))
    plan, = scenario["trials"]
    trial, = raw["trials"]
    require(trial["complete"] and trial["duration"] == plan["duration"], "incomplete observations")
    require(len(report["checks"]) == len(plan["checks"]) == (25 if case == "clock" else 9)
            and all(r["status"] == "PASS" for r in report["checks"]), "missing tests")
    require(len(grid) == len(raw["cells"]), "installed block count")
    for cell in raw["cells"]:
        x, y, z = xyz(cell["local"])
        block, state, owner = grid[x, y, z]
        require(cell["canSurvive"] and (cell["block"], cell["owner"]) == (block, owner)
                and xyz(cell["world"]) == (x, y + 80, z) and block in cell["actualState"], cell)
        if block == "minecraft:repeater":
            require(all(f"{k}={state[k]}" in cell["actualState"] for k in ("facing", "delay")), cell)
    samples = {(s["gt"], s["phase"]): s for s in trial["samples"] if s["gt"] >= 0}
    require(len(samples) == 2 * (plan["duration"] + 1), "missing pre or post samples")
    proofs = [r for r in report["obligations"] if r.get("operation") == "latency"]
    observations = {}
    for dest, lane in facts["paths"].items():
        src, receiver = lane["source"], lane["receiver"]
        drives = {a["gt"]: a["data"]["value"] for a in plan["actions"] if a["port"] == src}
        changes = []
        high = False
        for t, value in sorted(drives.items()):
            if bool(value) != high:
                high = bool(value)
                changes.append((t, "action", high))
        sent = actual_edges(trial, raw["ports"][src]["world"])
        received = actual_edges(trial, raw["ports"][dest]["world"])
        require(sent == changes and received == [(t+lane["publicGt"], "tick", on) for t, _, on in sent],
                (dest, sent, received, changes))
        arrivals = [(t, u) for (t, _, on), (u, _, _) in zip(sent, received) if on]
        require(arrivals, ("no rising edges", dest))
        matching = [proof for proof in proofs if proof["sourcePath"] == src and proof["destinationPath"] == dest]
        require(matching, ("missing latency evidence", src, dest))
        for proof in matching:
            row, = proof["trials"]
            require(proof["status"] == "PASS" and proof["limitGt"] == lane["limitGt"]
                    and row["triggerCount"] == len(arrivals)
                    and [(r["triggerGt"], r["responseGt"]) for r in row["requests"]] == arrivals, proof)

        def level(t):
            return drives[max(g for g in drives if g <= t)]

        for (t, phase), sample in samples.items():
            # Inputs are driven after pre. The launch repeater contributes 2gt.
            pins, values = sample["contacts"], sample["values"]
            require(values[src] == level(t - (phase == "pre")) and pins[lane["driver"]] == level(t - 2),
                    (src, t, phase, values))
            require(pins[receiver] == (lane["power"] if level(t - 2 - lane["routeGt"]) else 0),
                    (receiver, t, phase, pins[receiver]))
            require(bool(values[dest]) == bool(level(t - lane["publicGt"])), (dest, t, phase, values))
        delay = max(u - t for t, u in arrivals)
        observations[dest] = dict(source=src, receiver=receiver, transitions=received, rising=arrivals,
                                  maxGt=delay, slackGt=lane["limitGt"] - delay,
                                  highPower=sorted({s["contacts"][receiver] for s in samples.values()} - {0}))
    worst = min(v["slackGt"] for v in observations.values())
    return dict(status=report["status"], candidateId=facts["candidateId"], specId=facts["specId"],
                runId=latest["runId"], installed=len(grid), checks=len(plan["checks"]), boundaries=len(samples),
                advancedGt=report["advancedGt"], paths=observations, worstSlackGt=worst,
                worstReceivers=[k for k, v in observations.items() if v["slackGt"] == worst])


def verify(work, case):
    pair = compare(work, case)
    checked = {side: trial_evidence(work / case / side, case, data) for side, data in zip(SIDES, pair)}
    require(checked["reference"]["runId"] != checked["improved"]["runId"], "reused run")
    for pin, before in checked["reference"]["paths"].items():
        after = checked["improved"]["paths"][pin]
        require(before["transitions"] == after["transitions"], ("changed public edges", pin))
    save(work / case / "measured.json", checked)
    print(case, "verified both trials", work / case / "measured.json", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("reference", type=Path)
    parser.add_argument("improved", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--phase", choices=("compile", "audit", "run", "verify"), default="compile")
    parser.add_argument("--case", choices=CASES, nargs="+", default=list(CASES))
    parser.add_argument("--side", choices=SIDES, nargs="+", default=SIDES)
    args = parser.parse_args()
    work = args.work.resolve()
    for case in args.case:
        if args.phase in ("compile", "run"):
            for side in args.side:
                kit = getattr(args, side).resolve()
                require(any((kit / "tools/lib").glob("rsl-tools-*.jar")), f"missing kit: {kit}")
                folder = work / case / side
                if args.phase == "compile":
                    build(kit, folder, case)
                else:
                    run(kit, folder)
        if args.phase == "audit" or args.phase == "compile" and len(args.side) == 2:
            compare(work, case)
        if args.phase == "verify":
            verify(work, case)


if __name__ == "__main__":
    main()
