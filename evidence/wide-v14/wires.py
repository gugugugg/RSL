"""W1. Two routed words, one mirrored pin map and an independently driven neighbor.

    python -B -X utf8 wires.py KIT WORK --phase compile
    python -B -X utf8 wires.py KIT WORK --phase run
    python -B -X utf8 wires.py KIT WORK --phase verify

Compile creates fresh copies below WORK. Only run starts Minecraft. A later
run keeps all earlier trials. Verify reads the frozen plan, cells and contacts.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess


HERE = Path(__file__).resolve().with_name("wires")
TEST = "bench.wires.Transfer"
CASES = {"edge": "PASS", "strict": "FAIL", "quiet": "INCONCLUSIVE"}
NEGATIVE = {"collision": "NO_SOLUTION", "stalled": "SEARCH_STALLED", "budget": "BUDGET_EXHAUSTED"}
LEFT = [0, 1, 2, 4, 5, 2, 7, 0, 0]
RIGHT = [0, 4, 1, 2, 3, 6, 0, 7, 0]
SLOW = "left[2]"


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def xyz(p):
    return tuple(p[a] for a in "xyz")


def run_cli(kit, work, root, folder, label, args):
    launcher = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    command = [str(launcher), *args, "--project", str(root), "--json"]
    env = dict(RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "state/jobs"),
               RSL_LIBRARY=str(kit / "library"))
    if label == "compile" and not os.environ.get("JAVA_TOOL_OPTIONS"):
        env["JAVA_TOOL_OPTIONS"] = "-Xmx320m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -XX:+UseSerialGC"
    dest = folder / (label + ".json")
    with dest.open("wb") as stdout, dest.with_suffix(".stderr").open("wb") as stderr:
        process = subprocess.run(command, stdout=stdout, stderr=stderr, env={**os.environ, **env}, cwd=work)
    save(dest.with_suffix(".command.json"), dict(argv=command, env=env, cwd=str(work), exitCode=process.returncode))
    return load(dest)


def project(kit, root, name):
    shutil.copytree(HERE / "src", root / "src")
    for file in ("rsl.toml", "rsl.lock"):
        shutil.copyfile(HERE / file, root / file)
    profile = Path("profiles/lab-fabric.json")
    (root / "profiles").mkdir(exist_ok=True)
    shutil.copyfile(kit / "examples/twin" / profile, root / profile)
    change = {
        "collision": ("eastEnd at (15,0,25)", "eastEnd at (11,0,25)"),
        "stalled": ("<= 6gt", "<= 5gt"),
        "strict": ("<= 6gt", "< 6gt"),
        "quiet": (str(LEFT), str([word & 3 for word in LEFT])),
    }
    if name in change:
        src = root / "src/Crossing.rsl"
        text = src.read_text(encoding="utf-8")
        before, after = change[name]
        require(text.count(before) == 1, before)
        src.write_text(text.replace(before, after), encoding="utf-8", newline="\n")


def materials(ir):
    return {xyz(c["pos"]): (c["block"], c["state"], c["owner"]) for c in ir["cells"]}


def physical(name, b):
    base = Path(b["blueprint"]).parent
    ir, plan = load(base / "ir/physical.json"), load(base / "scenario.json")
    require(ir["candidateId"] == b["candidateId"] and plan["specId"] == b["specId"], base)
    require(ir["semanticRevision"] == "rsl-1.0-draft.4" and plan["name"] == TEST, plan["name"])
    meta = ir["metadata"]
    layout, grid = meta["layout"], materials(ir)
    require(len(grid) == b["cells"] == len(ir["cells"]), "overlapping grid")
    require(meta["networkAudit"]["method"] == "assembled-blocks", "assembled audit missing")
    require(len(meta["networkAudit"]["automaticSignals"]) == 6, "missing routes")
    for x in range(27):
        for y in range(2):
            require(grid[x, y, 13][0] == "minecraft:glass", ("wall", x, y))
    for (x, y, z), (block, state, owner) in grid.items():
        if block in ("minecraft:repeater", "minecraft:redstone_wire"):
            require(grid[x, y-1, z][0] == "minecraft:stone", ("support", x, y, z))
        if block == "minecraft:repeater":
            require(state["facing"] == "north", ("wrong direction", x, y, z))
    for part, anchor, sign in (("west", (3, 0, 1), 1), ("westEnd", (3, 0, 25), 1),
                               ("east", (23, 0, 1), -1), ("eastEnd", (15, 0, 25), 1),
                               ("neighbor", (12, 0, 7), -1)):
        transform = layout["transforms"][part]
        require(xyz(transform["offset"]) == anchor and xyz(transform["xAxis"]) == (0, 0, 1)
                and xyz(transform["zAxis"]) == (sign, 0, 0), (part, transform))
    limits = {r["sourcePath"]: r for r in meta["pendingChecks"] if r.get("operation") == "latency"}
    require(len(limits) == 6, list(limits))
    lanes = {}
    for side, bus in (("west", "left"), ("east", "right")):
        for bit in range(3):
            lane = 2 - bit
            dst = bit if bus == "left" else lane
            x = 3 + 4 * bit if bus == "left" else 23 - 4 * bit
            send, receive = f"{bus}[{bit}]", f"{bus}Out[{dst}]"
            source, sink = f"{side}.pins[{lane}]", f"{side}End.pins[{dst}]"
            owner = f"connect[{source}]"
            path = layout["timing"][sink]
            require(path["driver"] == source and path["protocol"]["sourceLane"] == lane
                    and path["protocol"]["destinationLane"] == dst, (source, sink))
            for pin, z, face in ((layout["exposed"][send], 1, "-Z"), (source, 3, "+Z"),
                                 (sink, 25, "-Z"), (layout["exposed"][receive], 25, "+Z")):
                p = layout["ports"][pin]
                require(xyz(p["pos"]) == (x, 1, z) and p["face"] == face, p)
            # Rebuild this lane from blocks, independently of the recorded tap power.
            rows = sorted((z, y, block, state) for (u, y, z), (block, state, who) in grid.items()
                          if u == x and who == owner and block != "minecraft:stone")
            require([r[0] for r in rows] == list(range(4, 25)), ("route", owner))
            heights = {3: 1, 25: 1, **{z: y for z, y, _, _ in rows}}
            require(heights[13] >= 3 and all(abs(heights[z] - heights[z-1]) <= 1
                                            for z in range(4, 26)), ("crossing", heights))
            if send == SLOW:
                require(all(heights[z] >= 3 and grid[12, 1, z][2] == "neighbor" for z in (7, 8, 9)),
                        "adjacent wire not isolated")
            strength, delay = 15, 0
            for z, y, block, state in rows:
                if block == "minecraft:repeater":
                    require(heights[z-1] == heights[z+1] == y, ("sloping diode", z))
                    delay += 2 * int(state["delay"])
                    strength = 16  # The first dust after a repeater receives 15.
                else:
                    require(block == "minecraft:redstone_wire", block)
                    strength -= 1
                require(strength > 0, ("unpowered", send, z))
            strength -= 1  # Last step into the receiver itself.
            require((delay, strength) == (path["gt"], path["power"]) and strength > 0, (send, delay, strength))
            delay += 2 * int(grid[x, 1, 2][1]["delay"])
            rule = limits[send]
            op = "<" if name == "strict" and send == SLOW else "<="
            require(rule["comparison"] == op and rule["destinationPath"] == receive and
                    delay == rule["limitGt"] == (6 if send == SLOW else 4), (send, delay, rule))
            lanes[send] = dict(destination=receive, driver=source, receiver=sink, x=x, crossingY=heights[13],
                               routeGt=path["gt"], totalGt=delay, power=strength, comparison=op)
    return dict(lanes=lanes, worst=SLOW, wallBlocks=54, checks=len(plan["trials"][0]["checks"])), grid


def compile_case(kit, work, name):
    folder = work / name
    root = folder / "project"
    project(kit, root, name)
    command = ["compile", "--test", TEST]
    if name == "budget":
        save(folder / "budget.json", dict(work=5_000_000, expansions=12))
        command += ["--budget", "@" + str(folder / "budget.json")]
    b = run_cli(kit, work, root, folder, "compile", command)
    print(name, b["status"], b.get("message", b.get("cells")), flush=True)
    require(b["status"] == NEGATIVE.get(name, "STATIC_OK"), b.get("message", name))
    counts = b["budget"]["counts"]
    summary = {k: b[k] for k in ("candidateId", "specId", "status", "compilerBuild", "revision", "cells",
                                 "rootJobId", "message") if k in b}
    summary["expansions"] = counts.get("EXPANSION", 0)
    if name in CASES:
        audit, grid = physical(name, b)
        summary.update(audit)
        if name != "edge":
            _, baseline = physical("edge", load(work / "edge/compile.json"))
            require(grid == baseline, ("physical change", name))
            summary["matchesEdgeGrid"] = True
    else:
        require(not b.get("blueprint") and not b.get("candidateId") and not counts.get("CANDIDATE"), name)
        message = b["message"]
        if name == "collision":
            require(all(k in message for k in ("Collision", "westEnd", "eastEnd", "11,0,25")), message)
        if name == "stalled":
            require(all(k in message for k in ("left[2]", "leftOut[2]", "6gt", "5gt")), message)
        if name == "budget":
            require(summary["expansions"] == 12 and "EXPANSION" in message, message)
    return summary


def native(kit, work, name):
    root = work / name
    b = load(root / "compile.json")
    folder = root / ("run-%03d" % (1 + len(list(root.glob("run-*")))))
    folder.mkdir()
    result = run_cli(kit, work, root / "project", folder, "native",
                     ["test", "--blueprint", b["blueprint"], "--spec-id", b["specId"],
                      "--root-job-id", b["rootJobId"], "--results", str(work / "trials"), "--offline"])
    print(name, result.get("status"), result.get("message", result.get("runId")), flush=True)
    require(result.get("report") and result["candidateId"] == b["candidateId"] and
            result["specId"] == b["specId"], folder / "native.json")
    save(root / "latest.json", dict(run=folder.name, status=result["status"], runId=result["runId"]))


def stimulus(plan, name):
    changes = {}
    for action in plan["actions"]:
        require(action["kind"] == "drive", action)
        values = changes.setdefault(action["gt"], {})
        require(action["port"] not in values, action)
        values[action["port"]] = action["data"]["value"]
    times = sorted(t for t in changes if t >= 0)
    require(len(times) == len(LEFT) and times[0] == 0, times)
    for j, time in enumerate(times):
        expected = {"noise": 15 if j in (0, 3, 5, 7) else 0}
        for bus, value in (("left", LEFT[j] & (3 if name == "quiet" else 7)), ("right", RIGHT[j])):
            for bit in range(3):
                expected[f"{bus}[{bit}]"] = 15 * ((value >> bit) & 1)
        require(changes[time] == expected, (time, changes[time], expected))
    return changes, times


def actual_edges(trial, world):
    return [(e["gt"], e["phase"], e["after"] > 0) for e in trial["events"]
            if e["kind"] == "power" and e.get("world") == world and bool(e["before"]) != bool(e["after"])]


def verify(work, name):
    root = work / name
    b = load(root / "compile.json")
    candidate = root / "project/out/candidates" / b["candidateId"]
    b["blueprint"] = str(candidate / "candidate.rsbp")
    audit, grid = physical(name, b)
    latest = load(root / "latest.json")
    result = load(root / latest["run"] / "native.json")
    folder = work / "trials" / latest["runId"]
    report, obs = load(folder / "report.json"), load(folder / "observations.json")
    for doc in (result, report, obs):
        require(doc["runId"] == latest["runId"] and doc["specId"] == b["specId"]
                and doc["candidateId"] == b["candidateId"], (name, doc.get("runId")))
    require(result["status"] == report["status"] == CASES[name], (name, report["status"], report["diagnostics"][:2]))
    require(report["complete"] and len(report["checks"]) == audit["checks"] == 28 and
            all(check["status"] == "PASS" for check in report["checks"]), (name, "value assertions"))
    require(len(obs["cells"]) == len(grid), "installed block count")
    for cell in obs["cells"]:
        x, y, z = xyz(cell["local"])
        material, state, owner = grid[x, y, z]
        require(cell["canSurvive"] and (material, owner) == (cell["block"], cell["owner"]) and
                xyz(cell["world"]) == (x, y+80, z) and material in cell["actualState"], cell)
        if material == "minecraft:repeater":
            require(all(f"{key}={state[key]}" in cell["actualState"] for key in ("delay", "facing")), cell)
    plan, = load(candidate / "scenario.json")["trials"]
    trial, = obs["trials"]
    require(trial["complete"] and trial["duration"] == plan["duration"], name)
    changes, times = stimulus(plan, name)
    samples = {(s["gt"], s["phase"]): s for s in trial["samples"] if s["gt"] >= 0}
    require(len(samples) == 2 * (plan["duration"] + 1), "missing pre or post samples")
    lanes = audit["lanes"]
    for (t, phase), sample in samples.items():
        # Drives occur after pre. Repeater events occur before pre at the destination tick.
        prior = t - (phase == "pre")
        drive = changes[max(g for g in changes if g <= prior)]
        values, contacts = sample["values"], sample["contacts"]
        require(values["noise"] == drive["noise"] and values["monitor"] == (13 if drive["noise"] else 0),
                ("neighbor", t, phase, values))
        for source, lane in lanes.items():
            actual = values[lane["destination"]]
            before = changes[max(g for g in changes if g <= t - lane["totalGt"])]
            feeding = changes[max(g for g in changes if g <= t - lane["totalGt"] + lane["routeGt"])]
            require(values[source] == drive[source] and contacts[lane["driver"]] == feeding[source] and
                    actual == contacts[lane["receiver"]] == (lane["power"] if before[source] else 0),
                    (name, t, phase, source, values, contacts))
    proofs = [r for r in report["obligations"] if r["operation"] == "latency"]
    require({r["sourcePath"] for r in proofs} == set(lanes), "latency proof coverage")
    records = {}
    for source, lane in lanes.items():
        dest = lane["destination"]
        start, end = (obs["ports"][k] for k in (source, dest))
        require(xyz(start["local"]) == (lane["x"], 1, 1) and xyz(end["local"]) == (lane["x"], 1, 25),
                ("contact position", source, dest))
        sent = actual_edges(trial, start["world"])
        received = actual_edges(trial, end["world"])
        expected = []
        high = False
        for t in times:
            on = bool(changes[t][source])
            if high != on:
                expected.append((t, "action", on))
                high = on
        require(sent == expected and received == [(t+lane["totalGt"], "tick", on) for t, _, on in expected],
                ("unexpected transitions", source, sent, received, expected))
        arrivals = [(t, u) for (t, _, on), (u, _, _) in zip(sent, received) if on]
        status = CASES[name] if source == SLOW else "PASS"
        for proof in (r for r in proofs if r["sourcePath"] == source):
            require(proof["destinationPath"] == dest and proof["status"] == status and
                    proof["comparison"] == lane["comparison"] and proof["limitGt"] == lane["totalGt"], proof)
            row, = proof["trials"]
            require(row["triggerCount"] == len(arrivals), row)
            if status == "INCONCLUSIVE":
                require(not arrivals and row["code"] == "NO_TRIGGER", row)
            else:
                require(arrivals and [(p["triggerGt"], p["responseGt"]) for p in row["requests"]] == arrivals, row)
                if status == "FAIL":
                    require(row["code"] == "LATENCY_VIOLATION" and row["firstViolationGt"] == arrivals[0][1], row)
        records[source] = dict(receiver=dest, status=status, rising=arrivals, transitions=len(received),
                               maxLatencyGt=max((u - t for t, u in arrivals), default=None),
                               highPower=sorted({s["values"][dest] for s in samples.values() if s["values"][dest]}))
    summary = dict(runId=latest["runId"], candidateId=b["candidateId"], specId=b["specId"], status=report["status"],
                   installed=len(grid), boundaries=len(samples), valueChecks=len(report["checks"]), lanes=records,
                   advancedGt=report["advancedGt"], worstObservedGt=max(r["maxLatencyGt"] or 0 for r in records.values()))
    print(name, summary["status"], summary["boundaries"], "boundaries", summary["worstObservedGt"], "gt", flush=True)
    return summary


def compare_trials(work):
    # Changing a threshold cannot explain changes in the physical paths or inputs.
    base, waves = None, None
    for name in CASES:
        root = work / name
        b = load(root / "compile.json")
        candidate = root / "project/out/candidates" / b["candidateId"]
        grid = materials(load(candidate / "ir/physical.json"))
        if base is None:
            base = grid
        require(grid == base, ("physical change", name))
        if name in ("edge", "strict"):
            run = load(root / "latest.json")["runId"]
            samples = load(work / "trials" / run / "observations.json")["trials"][0]["samples"]
            if waves is None:
                waves = samples
            require(waves == samples, "inclusive and exclusive trials have different waveforms")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("kit", type=Path)
    p.add_argument("work", type=Path)
    p.add_argument("--phase", choices=("compile", "run", "verify"), required=True)
    p.add_argument("--case", choices=list(CASES), nargs="+")
    p.add_argument("--read-only", action="store_true", help="Check saved trials without writing a summary")
    args = p.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    if args.read_only and args.phase != "verify":
        p.error("--read-only requires --phase verify")
    if args.phase == "compile":
        require(not args.case, "compile prepares all cases")
        work.mkdir(parents=True, exist_ok=False)
        save(work / "tool.json", dict(kit=str(kit)))
        results = {}
        for name in (*CASES, *NEGATIVE):
            results[name] = compile_case(kit, work, name)
            save(work / "static.json", results)
    elif args.phase == "run":
        require(load(work / "tool.json")["kit"] == str(kit), "use the original kit")
        for name in args.case or CASES:
            native(kit, work, name)
    else:
        results = {name: verify(work, name) for name in args.case or CASES}
        if set(results) == set(CASES):
            compare_trials(work)
            print("Three matching grids and identical edge/strict waveforms")
        if not args.read_only:
            for name, info in results.items():
                root = work / name
                save(root / load(root / "latest.json")["run"] / "checked.json", info)
        if not args.read_only and set(results) == set(CASES):
            save(work / "verified.json", results)


if __name__ == "__main__":
    main()
