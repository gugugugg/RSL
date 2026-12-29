"""Run routing acceptance projects through a development kit. Write only into a new work directory."""
import argparse
import csv
import json
import os
import shutil
import statistics
import subprocess
import time
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("kit", type=Path)
parser.add_argument("work", type=Path)
parser.add_argument("--suite", choices=["controls", "native", "cost", "all", "incremental", "rank", "static", "policies", "waves", "nested", "sites", "history"], default="controls")
parser.add_argument("--native-records", type=Path, help="Optional existing directory of native west01 / east01 runs")
parser.add_argument("--history-records", type=Path, help="Optional directory containing archived trial results.json and records.zip")
parser.add_argument("--only", nargs="+", help="Restrict native runs to gap, channels, instrument, fixture, branch, guard, late, river16 or river10")
parser.add_argument("--classes", type=Path, help="Optional unpacked development classes ahead of kit jars")
args = parser.parse_args()
kit = args.kit.resolve()
work = args.work.resolve()
work.mkdir(parents=True, exist_ok=False)
home = Path(os.environ.get("JAVA_HOME", "_"))
java = home / "bin/java.exe"
if not java.is_file() or 'JAVA_VERSION="25.' not in (home / "release").read_text(encoding="utf-8"):
    java = next(Path("C:/Program Files/Eclipse Adoptium").glob("jdk-25*/bin/java.exe"), "java")
classpath = str(kit / "tools/lib/*")
if args.classes:
    classpath = str(args.classes.resolve()) + os.pathsep + classpath
env = dict(os.environ, RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "jobs"),
           RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"))
if isinstance(java, Path):
    env["JAVA_HOME"] = str(java.parent.parent)
ledger = []


def write(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def read(path):
    return Path(path).read_text(encoding="utf-8-sig")


def load(path):
    return json.loads(read(path))


def java_run(*argv):
    return subprocess.run([str(java), "-Dfile.encoding=UTF-8", "-cp", classpath, *map(str, argv)],
                          cwd=work, env=env, capture_output=True, encoding="utf-8", errors="replace")


def call(name, *argv, expected="STATIC_OK"):
    t = time.monotonic()
    p = java_run("dev.rsl.tools.Main", *argv, "--json")
    if p.stderr:
        (work / (name + ".log")).write_text(p.stderr, encoding="utf-8")
    if not p.stdout.strip():
        raise RuntimeError(p.stderr or str(p.returncode))
    result = json.loads(p.stdout)
    write(work / (name + ".json"), result)
    diagnostics = result.get("diagnostics", [])
    code = diagnostics[0].get("code") if diagnostics else None
    row = dict(name=name, status=result.get("status"), code=code, stop=result.get("stopReason"),
               work=result.get("budget", {}).get("used"), elapsedMs=round((time.monotonic() - t) * 1000),
               root=result.get("rootJobId"), candidateId=result.get("candidateId"), runId=result.get("runId"))
    ledger.append({k: v for k, v in row.items() if v is not None})
    write(work / "ledger.json", ledger)
    print(name, row["status"], code or "", flush=True)
    if expected is not None and expected not in (row["status"], code):
        raise RuntimeError(f"{name} expected {expected}, see {name}.json")
    return result


def api(name, operation, project, expected="STATIC_OK", **params):
    params["project"] = str(project)
    file = work / (name + "-request.json")
    write(file, params)
    result = call(name, "api", operation, "@" + str(file), expected=expected)
    if operation == "design_route_repair":
        assert result["operation"] == operation
    return result


def project(key, entry, *, name=None, change=None, edit="", extra=""):
    p = work / (name or key)
    if p.is_dir():
        return p
    (p / "src").mkdir(parents=True)
    source = read(HERE / f"examples/{key}.rsl")
    (p / "src/main.rsl").write_text(change(source) if change else source, encoding="utf-8", newline="\n")
    shutil.copytree(kit / "examples/cascade/profiles", p / "profiles")
    config = f'''[project]
name = "{entry.rsplit(".", 1)[0]}"
version = "0.1.0"
language = "1.0"
entry = "{entry}"

[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/lab-fabric.json"
'''
    if edit:
        config += f'\n[edit]\nnetworks = "{edit}"\n'
    (p / "rsl.toml").write_text(config + extra, encoding="utf-8")
    return p


def build(tag, p, entry=None, expected="STATIC_OK"):
    return call(tag, "compile", *([entry] if entry else []), "--project", p, expected=expected)


def metadata(result):
    with zipfile.ZipFile(result["blueprint"]) as z:
        return json.loads(z.read("manifest.json"))["metadata"]


def river(n):
    return project("river" + str(n), "maps.river.Cross" + str(n), edit="ridge.X0,ridge.X1,ridge.Z2")


def policies():
    compiler = java.with_name("javac.exe") if isinstance(java, Path) else "javac"
    subprocess.run([str(compiler), "-encoding", "UTF-8", "-cp", classpath, "-d", str(work),
                    str(HERE / "RouteWitness.java")], env=env, cwd=work, check=True)
    run = subprocess.run([str(java), "-cp", str(work) + os.pathsep + classpath, "dev.rsl.route.RouteWitness"],
                         env=env, cwd=work, check=True, capture_output=True, encoding="utf-8")
    write(work / "route-witness.json", json.loads(run.stdout))
    p = project("policies", "test.berth.Anchor")
    src = p / "src/main.rsl"
    base = read(src)
    rows = {}

    def compile_as(name, entry, text, expected="STATIC_OK", **options):
        src.write_text(text, encoding="utf-8", newline="\n")
        q = api(name, "design_compile", p, expected, entry="test.berth." + entry, budget={"work": 50000}, **options)
        row = {k: q[k] for k in ("status", "code", "candidateId", "ports", "diagnostics") if k in q}
        if "blueprint" in q:
            m = metadata(q)
            layout = m.get("layout", {})
            row["placements"] = layout.get("placements")
            row["links"] = layout.get("links", [])
            row["counts"] = q["budget"]["counts"]
            row["cells"] = [{k: c[k] for k in ("pos", "block", "owner")} for c in
                            load(Path(q["blueprint"]).parent / "ir/physical.json")["cells"]]
        rows[name] = row
        write(work / "policies.json", rows)
        return row

    before = compile_as("anchor", "Anchor", base)["ports"]
    moved = base.replace("3,0,7) up +Y forward +Z", "8,0,-6) up +Y forward +X")
    after = compile_as("moved", "Anchor", moved)["ports"]
    assert [p["pos"] for p in before] == [dict(x=3, y=1, z=7), dict(x=7, y=1, z=7)]
    assert [p["pos"] for p in after] == [dict(x=8, y=1, z=-6), dict(x=8, y=1, z=-10)]
    assert before[-1]["face"] == after[-1]["face"] == "-X"
    bad = base.replace("3,0,7) up +Y forward +Z", "3,0,7) auto")
    q = compile_as("at-auto", "Anchor", bad, "ERROR")
    assert "auto" in q["diagnostics"][0]["message"] and q["diagnostics"][0]["source"]["line"] == 14
    dock = "    place Dial() as boat dock b to dockside.a"
    edge = "\n    connect dockside.a -> boat.b auto"
    plain = compile_as("dock", "Pair", base)
    wired = compile_as("connected", "Pair", base.replace(dock, dock + edge))
    assert not plain["links"] and len(wired["links"]) == 1 and plain["placements"] == wired["placements"]
    bad = base.replace(dock, dock + edge + edge.replace(" auto", " using Redstone"))
    q = compile_as("two-connectors", "Pair", bad, "MULTI_DRIVER")
    locations = [n for n, line in enumerate(bad.splitlines(), start=1) if "connect dockside" in line]
    assert all(f"main.rsl:{n}:" in q["diagnostics"][0]["message"] for n in locations)
    for name, mode in [("fixed-cap", "fixed"), ("flexible-cap", "flexible within box((0,0,0),(0,0,0)) allow rotations [0]")]:
        text = base.replace("crate at (0,0,0) fixed", "crate at (0,0,0) " + mode)
        q = compile_as(name, "Limits", text, "NO_SOLUTION")
        msg = q["diagnostics"][0]["message"]
        assert "[i=1]" in msg and '"value":"2"' in msg and '"measuredValue":3' in msg
    compile_as("valid-weights", "Tally", base)
    compile_as("negative-weight", "Tally", base.replace("weight 2", "weight -2"), "OBJECTIVE_WEIGHT")
    compile_as("zero-weights", "Tally", base.replace("weight 2", "weight 0").replace("weight 1", "weight 0"), "OBJECTIVE_WEIGHT")
    compile_as("different-unit", "Tally", base.replace("scale 10", "scale 10gt"), "OBJECTIVE_SCALE")
    canal = compile_as("canal", "Canal", base)
    middle = [c for c in canal["cells"] if c["pos"]["x"] == 3]
    assert len([c for c in middle if c["block"] == "rsl:reserve" and c["pos"]["z"] == 0]) == 3
    assert any(c["block"] == "minecraft:redstone_wire" and abs(c["pos"]["z"]) == 1 for c in middle)
    compile_as("narrow", "Canal", base.replace("8,3,3", "8,3,1").replace("0,0,1)", "0,0,0)"), "SEARCH_STALLED")
    site = dict(id="Shoal", occupied=[[x, y, z] for x in range(-3, 4) for y in range(-3, 4) for z in range(-3, 4) if x or y or z])
    ring = compile_as("ring", "Ring", base, site=site)
    assert ring["counts"]["WIDEN"] > 1
    assert all(max(abs(n) for n in c["pos"].values()) >= 4 if c["owner"] == "crate"
               else c["pos"] == dict(x=0, y=0, z=0) for c in ring["cells"])
    compiled = api("frontier-build", "design_compile", p, entry="test.berth.Tradeoffs")
    optimized = api("frontier", "design_optimize", p, entry="test.berth.Tradeoffs")
    for name, products in [("frontier-build", [compiled] + compiled["layoutAlternatives"]), ("frontier", optimized["frontier"])]:
        assert len({row["candidateId"] for row in products}) == 5
        rows[name] = []
        for row in products:
            layout = metadata(row)["layout"]
            ir = load(Path(row["blueprint"]).parent / "ir/physical.json")
            assert ir["candidateId"] == row["candidateId"]
            rows[name].append(dict(candidateId=row["candidateId"], cells=len(ir["cells"]), placement=layout["placements"]["buoy"]))
        assert sorted(row["cells"] for row in rows[name]) == [12, 14, 16, 18, 20]
    assert optimized["budget"]["counts"]["CANDIDATE"] == 5
    cut = api("frontier-limit", "design_optimize", p, "BUDGET_EXHAUSTED", entry="test.berth.Tradeoffs", budget={"candidates": 1})
    assert len(cut["frontier"]) == 1 and cut["frontier"][0]["candidateId"] == cut["lastFeasible"] and "selected" not in cut
    rows["frontier-limit"] = {k: cut[k] for k in ("status", "stopReason", "lastFeasible", "budget", "unfinished")}
    rows["path"] = load(work / "route-witness.json")
    write(work / "policies.json", rows)


def nested():
    p = project("drawer", "trial.anchor.Clamp")
    receipts = {}
    for name, entry in [("bounded", "Clamp"), ("cabinet", "Cabinet"), ("compact", "Compact")]:
        row = api("nested-" + name, "design_compile", p, entry="trial.anchor." + entry,
                  **({} if entry == "Compact" else {"budget": {"candidates": 1}}))
        cells = load(Path(row["blueprint"]).parent / "ir/physical.json")["cells"]
        foot = next(cell for cell in cells if cell["owner"] == "tray.foot")
        assert foot["pos"]["x"] == {"Clamp": 3, "Cabinet": 4, "Compact": 2}[entry]
        if entry != "Compact":
            assert row["budget"]["counts"]["CANDIDATE"] == 1
        receipts[name] = dict(candidateId=row["candidateId"], status=row["status"], foot=foot["pos"],
                              counts=row["budget"]["counts"], backtrack=row.get("implementationBacktracks", []))
    logic = api("nested-logic", "design_ir", p, "IR_OK", entry="trial.anchor.Compact",
                stage="logic", out=str(work / "drawer.logic.json"))
    layout = api("nested-layout", "design_ir", p, "IR_OK", stage="layout", **{"from": logic["ir"]},
                 out=str(work / "drawer.layout.json"))
    physical = api("nested-physical", "design_ir", p, "IR_OK", stage="physical", **{"from": layout["ir"]})
    assert physical["archive"]["parts"][0]["max"]["x"] == layout["parts"][0]["max"]["x"] == 2
    receipts["resumed"] = dict(candidateId=physical["candidateId"], status=physical["status"], parts=physical["parts"])
    limited = api("nested-limit", "design_optimize", p, "BUDGET_EXHAUSTED",
                  entry="trial.anchor.Compact", budget={"candidates": 1})
    assert len(limited["frontier"]) == 1 and "selected" not in limited
    assert limited["lastFeasible"] == limited["frontier"][0]["candidateId"] and limited["unfinished"]
    assert Path(limited["frontier"][0]["blueprint"]).exists()
    receipts["limited"] = {k: limited[k] for k in ("lastFeasible", "status", "stopReason", "budget", "unfinished")}
    free = project("drawer", "trial.anchor.Clamp", name="free-drawer",
                   change=lambda s: s.replace("prefer maximize volume()", ""))
    row = build("nested-free", free)
    cells = load(Path(row["blueprint"]).parent / "ir/physical.json")["cells"]
    foot = next(cell for cell in cells if cell["owner"] == "tray.foot")
    assert foot["pos"]["x"] in (2, 3)
    receipts["free"] = dict(candidateId=row["candidateId"], status=row["status"], foot=foot["pos"],
                            counts=row["budget"]["counts"], backtrack=row["implementationBacktracks"])
    write(work / "nested.json", receipts)


def controls():
    p = project("brackets", "test.layout.Socket")
    for name, outcome in (("Chimney", "STATIC_OK"), ("BadChimney", "NO_SOLUTION"), ("Hinged", "STATIC_OK"),
                          ("Locked", "CONFLICT"), ("Socket", "STATIC_OK")):
        q = build("place-" + name, p, name, outcome)
    backtracked = metadata(q)["implementationBacktracks"]
    assert any("Sparse" in row["previous"] and "Compact" in row["retry"] for row in backtracked)
    write(work / "implementation-retry.json", backtracked)
    p = project("risers", "tests.post.Riser")
    for entry in ("Riser", "StaticRiser"):
        q = build("implement-" + entry, p, entry)
        point = q["ports"][0]
        assert point["pos"]["x"] == point["pos"]["z"] == 0 and point["pos"]["y"] in (0, 3)
        assert point["face"] in ("+Y", "-Y")
    p = project("motion", "verification.rig.Corridor")
    q = build("motion", p)
    assert metadata(q)["layout"]["placements"]["train"]["at"]["z"] == 1
    build("motion-blocked", p, "DeadEnd", "NO_SOLUTION")
    p = project("wires", "review.wires.Adjacent")
    for name in ("Adjacent", "InlineAdjacent", "Separate"):
        build("h5-" + name, p, name, "STATIC_OK" if name == "Separate" else "WIRE_SHORT")
    q = build("h5-Mixed", p, "Mixed", "WIRE_SHORT")
    message = q["diagnostics"][0]["message"]
    assert "north.connect[feeder.dst]" in message and "loose.line" in message and "3,1,1" in message
    q = api("h5-Mixed-Gap", "design_compile", p, entry="review.wires.Mixed", parameters={"spacing": 2})
    assert metadata(q)["networkAudit"]["automaticSignals"] == [
        dict(part="main", name="north.connect[feeder.dst]", signalCells=5)]
    p = project("fan", "test.branch.Fan")
    q = build("fan", p)
    java_run(HERE / "AuditFan.java", q["blueprint"], work / "fan-results.json").check_returncode()
    def synchronise(text, reverse):
        text = text.replace("minimumPower=8", "minimumPower=8, maxSkew=0gt")
        if reverse:
            near = "    connect sender.send -> near.read auto"
            far = "    connect sender.send -> far.read auto"
            text = text.replace(near + "\n" + far, far + "\n" + near)
        return text
    for reverse in (False, True):
        tag = "skew-reverse" if reverse else "skew-normal"
        p = project("fan", "test.branch.Fan", name=tag, change=lambda text: synchronise(text, reverse))
        q = api(tag, "design_compile", p, budget={"work": 8000})
        timing = metadata(q)["layout"]["timing"]
        assert timing["near.read"]["gt"] == timing["far.read"]["gt"] and timing["far.read"]["skewGt"] == 0
        write(work / f"{tag}-timing.json", timing)
    p = project("protocol", "test.ports.Conversion")
    for name, code in (("Conversion", "STATIC_OK"), ("NoConverter", "TYPE_MISMATCH"),
                       ("Weak", "NO_SOLUTION"), ("Levels", "STATIC_OK")):
        build("protocol-" + name, p, name, code)
    for power in (5, 15):
        p = project("amplify", "lab.transport.Chain", name=f"minimum-{power}",
                    change=lambda s: s.replace("minimumPower=5", f"minimumPower={power}"),
                    extra='\n[connectors]\nAmplify = "lab.transport.Buffer(inp,out)"\n')
        q = build(f"transfer-{power}", p)
        timing = metadata(q)["layout"]["timing"]
        for endpoint in timing.values():
            assert endpoint["power"] >= power
            assert endpoint["protocol"]["minimumPower"] == power and endpoint["protocol"]["maxSkewGt"] == 0
        write(work / f"transfer-{power}-timing.json", timing)
    for label, change in (
        ("aligned", None),
        ("blocked", lambda s: s.replace("    expose pump.trigger", "    self[5,1,8] = mc.glass\n    expose pump.trigger")),
        ("unrelated", lambda s: s.replace("connect pump.forward -> rod.incoming auto", "place Head() as obstacle at (1,0,8) fixed")),
        ("offset", lambda s: s.replace("as rod at (4,0,8)", "as rod at (4,0,9)")),
        ("axis", lambda s: s.replace('facing="east"', 'facing="north"')),
        ("direct", lambda s: s.replace("as rod at (4,0,8)", "as rod at (1,0,8)")),
    ):
        key = "push-" + label
        p = project("harbour", "lab.channels.Harbour", name=key, change=change)
        ok = label in ("aligned", "direct")
        q = call(key, "compile", "--test", "Delivery", "--project", p, expected="STATIC_OK" if ok else "NO_SOLUTION")
        if ok:
            media = metadata(q)["layout"]["media"]
            assert {r["implementation"] for r in media.values()} == {
                "piston-push", "aligned-space", "rail", "water-channel", "hopper"}


def budgets():
    p = project("valley", "valley.forms.Bank")
    variants = [{"n": 1, "reach": 8}, {"n": 3, "reach": 4}]
    q = api("initial-limit", "design_optimize", p, "BUDGET_EXHAUSTED", variants=variants, budget={"work": 1})
    assert not q["ranking"] and q["unfinished"]
    again = api("resume-limit", "design_compile", p, "BUDGET_EXHAUSTED", rootJobId=q["rootJobId"])
    assert q["rootJobId"] == again["rootJobId"] and q["budget"]["used"] == again["budget"]["used"] == 1
    switched = api("switch-strategy", "design_optimize", p, "BUDGET_EXHAUSTED", rootJobId=q["rootJobId"],
                   ranking="pareto", objectives=["volume", "materials"], variants=variants)
    independent = api("independent-budget", "design_optimize", p, "BUDGET_EXHAUSTED", variants=variants, budget={"work": 1})
    for task in (q, again, switched, independent):
        meter = task["budget"]
        assert meter["used"] + meter["allocated"] + meter["remaining"] == meter["limits"]["work"] == 1
    assert switched["rootJobId"] == q["rootJobId"] != independent["rootJobId"]
    fill = api("fill-limit", "design_compile", p, "BUDGET_EXHAUSTED", parameters=dict(n=4000, reach=4500, cap=6000),
               budget={"work": 40})
    assert "candidateId" not in fill and fill["budget"]["counts"].get("CANDIDATE", 0) == 0
    partial = api("partial", "design_optimize", p, "BUDGET_EXHAUSTED", variants=variants, budget={"candidates": 1})
    assert len(partial["ranking"]) == len(partial["unfinished"]) == 1
    mixed = api("stop-known-unknown", "design_optimize", p, "BUDGET_EXHAUSTED",
                sites=[dict(id="first"), dict(id="fog", facts={"dry": None}), dict(id="next")],
                budget={"candidates": 2})
    assert len(mixed["frontier"]) == len(mixed["unassessed"]) == len(mixed["unfinished"]) == 1
    assert mixed["frontier"][0]["candidateId"] == mixed["lastFeasible"] and "site.dry" in mixed["unknown"]
    assert "selected" not in mixed and Path(mixed["frontier"][0]["blueprint"]).is_file()
    java_run(HERE / "CancelRoute.java", p, work / "cancel.json").check_returncode()
    p = river(16)
    candidate = build("h11-candidate", p)
    denied = api("h11-disabled", "design_route_repair", p, "ERROR", blueprint=candidate["blueprint"])
    assert denied["stopReason"] == "NOT_AUTHORIZED" and not denied["attempts"] and "candidateId" not in denied
    previous = p / "legacy-16.json"
    shutil.copy2(HERE.parents[1] / "04/results/fixtures/array16/spec.json", previous)
    old = api("h11-historical", "design_route_repair", p, "ERROR", blueprint=candidate["blueprint"],
              authorizedNetworks=["ridge.X0"], spec=str(previous), budget={"simulationTicks": 1})
    assert old["stopReason"] == "CHANGED_SPEC" and not old["attempts"] and "candidateId" not in old
    assert old["historicalSpecification"] == dict(specId=load(previous)["specId"], scope="history-only")
    for scene, lane in [("array16", "X0"), ("array16", "X1"), ("Tide", "X0"), ("Tide", "Z2"), ("Tide", "Z5")]:
        permitted = lane != "Z5"
        q = api(f"h11-{scene}-{lane}", "design_route_repair", p, "BUDGET_EXHAUSTED" if permitted else "ERROR",
                candidateId=candidate["candidateId"], authorizedNetworks=["ridge." + lane], scene=scene,
                budget={"simulationTicks": 1})
        if permitted:
            assert q["work"]["used"] > 0 and not q["attempts"] and "SIMULATION" in q["stopReason"]
        else:
            assert q["stopReason"] == "NOT_AUTHORIZED"
    p = project("branch", "buoys.branch.ReceiverRack", name="boundary", edit="sender.send")
    candidate = build("restricted", p)
    for key, value, code in (("site", dict(id="Other"), "CHANGED_SITE"), ("profileId", "other", "PROFILE_MISMATCH"),
                             ("role", "other", "ROLE_MISMATCH"), ("scene", "Other", "CHANGED_ENVIRONMENT")):
        q = api("boundary-" + key, "design_route_repair", p, "ERROR", blueprint=candidate["blueprint"],
                authorizedNetworks=["sender.send"], test="Delivery", budget={"simulationTicks": 1}, **{key: value})
        assert q["stopReason"] == code and not q["attempts"] and "candidateId" not in q


def rank():
    p = project("scope", "lab.scopes.Scales")
    choices = [dict(a=1, b=5), dict(a=3, b=4)]
    for key, target in (("Scales", choices), ("SumCost", choices[:1]), ("MaxCost", choices[1:])):
        for suffix, options in (("", choices), ("-reversed", choices[::-1])):
            q = api("scope-" + key + suffix, "design_optimize", p, entry="lab.scopes." + key, variants=options)
            assert [row["requestedParameters"] for row in q["frontier"]] == target
    parent = api("scope-parent", "design_optimize", p, entry="lab.scopes.Parent",
                 variants=[dict(a=2, b=2), dict(a=3, b=3), dict(a=5, b=5)])
    assert len(parent["rejected"]) == 1 and parent["frontier"][0]["requestedParameters"] == dict(a=3, b=3)
    first = "    place Tray(a) as first at (0,0,0)"
    second = "    place Tray(b) as second at (0,0,4)"
    swapped = project("scope", "lab.scopes.Scales", name="swapped",
                      change=lambda s: s.replace(first + "\n" + second, second + "\n" + first))
    reversed_order = api("scope-swapped", "design_optimize", swapped, variants=choices)
    assert [row["requestedParameters"] for row in reversed_order["frontier"]] == choices
    q = build("scope-first", p, "FixedPriority")
    assert metadata(q)["layout"]["placements"]["second"]["at"]["z"] == 1
    p = project("valley", "valley.forms.Bank")
    variants = [dict(n=1, reach=8), dict(n=3, reach=4), dict(n=1, reach=10, cap=9)]
    for name, opts, winners in [
        ("priority", {}, [2]),
        ("weighted", dict(ranking="weighted", objectives=["volume", "materials"], weights={"volume": 3, "materials": 1},
                          scales={"volume": 10, "materials": 4}), [4]),
        ("pareto", dict(ranking="pareto", objectives=["volume", "materials"]), [2, 4]),
    ]:
        q = api("order-" + name, "design_optimize", p, variants=variants, **opts)
        assert sorted(row["metrics"]["materials"] for row in q["frontier"]) == winners and len(q["rejected"]) == 1
        if name == "weighted":
            for row in q["ranking"]:
                m = row["metrics"]
                manual = 3 * m["volume"] / 10 + m["materials"] / 4
                score = row["preferenceGroups"][0]["score"]
                assert score["low"] == score["high"] and abs(manual - score["low"]) < 1e-12
        if name == "pareto":
            for row in q["frontier"]:
                assert metadata(row)["entry"] == "valley.forms.Bank"
    api("infeasible", "design_optimize", p, "NO_SOLUTION", variants=variants[-1:])
    sites = [dict(id="lowland", facts=dict(dry=False), requirements=dict(dry=True)),
             dict(id="highland", facts=dict(dry=None)),
             dict(id="west", diggable=[[0, 0, 0]], transportPath=[[0, 0, 0], [5, 0, 0]]),
             dict(id="east", diggable=[[0, 0, 0], [1, 0, 0]], transportPath=[[0, 0, 0], [2, 0, 0]])]
    q = api("sites", "design_optimize", p, sites=sites, objectives=["excavation", "transport"], ranking="pareto")
    assert len(q["frontier"]) == 2 and "site.dry" in q["unknown"] and len(q["rejected"]) == 1
    bank = build("sites-parent", p)
    zone = dict(id="bank", anchorBounds=dict(min=[80, 88, 20], max=[82, 88, 20]),
                occupied=[[80, 88, 20]], diggable=[[81, 88, 20]])
    anchors = api("sites-zone", "design_optimize", p, blueprint=bank["blueprint"],
                  site=zone, objectives=["excavation"])
    assert anchors["selected"] == bank["candidateId"] and anchors["selectedAnchor"] == dict(x=82, y=88, z=20)
    assert anchors["totalChoices"] == 3 and len(anchors["rejected"]) == 1
    assert anchors["rejected"][0]["conflicts"] == ["SITE_OCCUPIED 80,88,20"]
    assert [i["metrics"]["excavation"] for i in anchors["ranking"]] == [0, 1]
    assert anchors["budget"]["counts"].get("CANDIDATE", 0) == 0
    for field, cause in [("revision", "STALE_REVISION"), ("profileId", "PROFILE_MISMATCH")]:
        stale = api("sites-" + field, "design_optimize", p, "ERROR", blueprint=bank["blueprint"],
                    site=zone, objectives=["excavation"], **{field: bank[field] + "-old"})
        assert cause in str(stale) and "selected" not in stale
    # The four numerical inputs are the interval counterexample. They are not Minecraft runs.
    plan = dict(metric="count", windowGt=1200, minimum=2, pairs=[
        dict(id="ab", left="a", right="b"), dict(id="cd", left="c", right="d")])
    samples = [dict(id=key, runId="example-" + key, value=value, windowGt=1200)
               for key, value in zip("abcd", [12, 8, [0, 20], 12])]
    q = api("yield-interval", "design_optimize", p, sites=sites[-2:], objectives=["yield"],
            pairedSites=["west", "east"], plan=plan, samples=samples)
    assert q["yieldComparison"]["distribution"]["mean"] == {"minimum": -4, "maximum": 6}
    assert len(q["frontier"]) == 2 and "selected" not in q
    assert all(item["yieldBasis"] == "declared values" and item["basis"] == "trial scheduling" for item in q["frontier"])
    samples[2]["value"] = 17
    proposed = dict(blueprint=bank["blueprint"], sites=[dict(id="west", anchor=[81, 88, 20]),
                    dict(id="east", anchor=[82, 88, 20])], objectives=["yield"],
                    pairedSites=["west", "east"], plan=plan, samples=samples)
    q = api("yield-proposed", "design_optimize", p, **proposed)
    assert q["nextTrial"] == bank["candidateId"] and q["nextTrialSite"] == "west" and "selected" not in q
    assert q["nextTrialAnchor"] == [81, 88, 20]
    q = api("yield-required", "design_optimize", p, "INCONCLUSIVE", constraints={"yield": {"min": 2}}, **proposed)
    assert not q["frontier"] and "require.yield" in q["unknown"]
    p = project("crates", "trips.harbour.Depot")
    base = dict(binIndex=0, speed=1, apron=4)
    variants = [base, base, dict(base, binIndex=2), dict(base, speed=-1), dict(base, apron=6)]
    q = api("cargo-identity", "design_optimize", p, variants=variants)
    assert len(q["duplicates"]) == 1 and q["duplicates"][0]["reason"] == "SAME_PARAMETERS"
    assert len(q["ranking"]) == 4 and q["budget"]["counts"]["CANDIDATE"] == 4


def unrelated_yield(p, bank):
    records = args.history_records.resolve() if args.history_records else HERE.parent / "history" / "release-01"
    reports = []
    runs = load(records / "results.json")["runs"]
    with zipfile.ZipFile(records / "records.zip") as archive:
        for label, name in [("watch", "NightWatch"), ("loaded", "Loaded")]:
            item = next(r for r in runs if r.get("test", "").split(".")[-1] == name and
                        any(trial.get("trialSeed") == 851 for trial in r.get("trials", [])))
            folder = work / "foreign" / label
            folder.mkdir(parents=True)
            for f in ("report.json", "history.rsev", "scenario.json"):
                (folder / f).write_bytes(archive.read(item["folder"] + "/" + f))
            assert item["runId"] == load(folder / "report.json")["runId"]
            reports.append(dict(id=label, report=str(folder / "report.json")))
    actual = dict(pairs=[dict(id="marsh", left="watch", right="loaded")],
                  metric="naturalSpawns", entity="minecraft:slime", windowGt=260)
    q = api("yield-reports", "design_optimize", p, "INCONCLUSIVE", blueprint=bank["blueprint"],
            sites=[dict(id="watch"), dict(id="loaded")],
            objectives=["yield"], pairedSites=["watch", "loaded"], plan=actual, samples=reports)
    assert q["yieldComparison"]["valid"] == 1 and "yield.candidateId" in q["unknown"]
    assert not q["frontier"] and len(q["unassessed"]) == 2 and "selected" not in q


def site_comparison():
    evidence = HERE.parent / "native"
    p = work / "stations"
    shutil.copytree(evidence / "projects/places", p)
    (p / "profiles").mkdir(exist_ok=True)
    profile = p / "profiles/lab-fabric.json"
    if args.native_records:
        records = args.native_records.resolve()
        shutil.copy2(records / "west01/profile.json", profile)
    else:
        records = work / "runs"
        with zipfile.ZipFile(evidence / "terminal.zip") as archive:
            for field in archive.namelist():
                if field.startswith(("runs/west01/", "runs/east01/")):
                    archive.extract(field, work)
            profile.write_bytes(archive.read("profiles/" + load(evidence / "profiles.json")["places"] + ".json"))
    case = records / "west01/candidate.rsbp"
    assert case.read_bytes() == (records / "east01/candidate.rsbp").read_bytes()
    plan = dict(metric="count", sourceMetric="firstDelivery", item="minecraft:copper_ingot",
                pairs=[dict(id="station", left="west", right="east")], compareBy=["siteRevision", "mounts"], windowGt=48)
    samples = [dict(id=k, report=str(records / (k + "01") / "report.json")) for k in ("west", "east")]
    zone = dict(id="dock", anchors=[
        dict(id=k, anchor=[x, 88, 20], transportPath=[[x + 1, 88, 20], [x + 1, 88, 19], [89, 88, 19]])
        for k, x in [("west", 86), ("east", 94)]
    ], occupied=[[86, 88, 21]], diggable=[[94, 88, 19], [95, 88, 19]])
    zone["anchors"].extend([dict(id="blocked", anchor=[86, 88, 21]),
                            dict(id="unmeasured", anchor=[99, 88, 20], requirements=dict(dry=True))])
    request = dict(blueprint=str(case), objectives=["excavation", "transport", "yield"],
                   pairedSites=["west", "east"], plan=plan, samples=samples, site=zone)
    result = {}
    for label, weight, best in [("both", None, None), ("freight", 4, "east"), ("distance", 1, "west")]:
        order = dict(ranking="pareto") if weight is None else dict(ranking="weighted",
            weights={"excavation": 1, "transport": 1, "yield": weight}, scales={"excavation": 1, "transport": 2, "yield": 1})
        response = api("station-" + label, "design_optimize", p, **request, **order)
        assert response["yieldComparison"]["valid"] == 1 and response.get("selectedSite") == best
        assert len(response["rejected"]) == len(response["unassessed"]) == 1 and "site.dry" in response["unknown"]
        assert len(response["frontier"]) == (2 if weight is None else 1)
        candidates = []
        for row in response["ranking"]:
            assert row["yieldBasis"] == "native reports"
            name, metrics = row["site"]["id"], row["metrics"]
            cut, length, quantity = {"west": (0, 3, 0), "east": (2, 7, 2)}[name]
            assert (metrics["excavation"], metrics["transport"]) == (cut, length)
            assert metrics["yield"] == dict(minimum=quantity, maximum=quantity)
            if weight:
                score = cut + length / 2 - weight * quantity
                assert row["preferenceGroups"][0]["score"] == {"low": score, "high": score}
            candidates.append(dict(candidateId=row["candidateId"], site=row["site"], metrics=metrics,
                                   yieldBasis=row["yieldBasis"], groups=row["preferenceGroups"], dominatedBy=row["dominatedBy"]))
        result[label] = dict(candidates=candidates, selectedSite=best, status=response["status"],
                             unknown=response["unknown"], conflicts=response["rejected"][0]["conflicts"],
                             comparison=response["yieldComparison"]["distribution"], plan=plan,
                             runIds=[s["raw"]["runId"] for s in response["yieldComparison"]["samples"]])
        write(work / "stations.json", result)
    revisions = {s["id"]: s["raw"]["siteRevision"] for s in response["yieldComparison"]["samples"]}
    for point in zone["anchors"][:2]:
        point["siteRevision"] = revisions[point["id"]] + "-changed"
    revised = api("station-revised", "design_optimize", p, "INCONCLUSIVE", **request)
    assert not revised["ranking"] and "yield.siteRevision" in revised["unknown"]
    result["revised"] = dict(status=revised["status"], unknown=revised["unknown"])
    for point in zone["anchors"][:2]:
        point["siteRevision"] = revisions[point["id"]]
        point["anchor"][0] += 1
    changed = api("station-moved", "design_optimize", p, "INCONCLUSIVE", **request)
    assert not changed["ranking"] and "yield.anchor" in changed["unknown"]
    result["moved"] = dict(status=changed["status"], unknown=changed["unknown"])
    write(work / "stations.json", result)


def cost():
    command = [str(java), "-Xmx1g", "-XX:ActiveProcessorCount=2", "-cp", classpath,
               "dev.rsl.route.RouteBenchmark", "--bench-only", "--out", str(work / "bench"),
               "--sizes", "4,8,16,24,32,64", "--runs", "3"]
    subprocess.run(command, cwd=work, env=env, check=True)
    with (work / "bench/checks.csv").open(encoding="utf-8", newline="") as rows:
        for row in csv.DictReader(rows):
            assert row["observed"] == row["expected"], row
    groups = {}
    with (work / "bench/routes.csv").open(encoding="utf-8", newline="") as rows:
        for row in csv.DictReader(rows):
            groups.setdefault((int(row["nets"]), row["case"]), []).append(row)
    with (work / "bench/medians.csv").open("w", encoding="utf-8", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(["nets", "case", "samples", "work", "ripups", "crossings", "blocks", "routing_ms",
                         "audit_ms", "total_ms", "nets_per_second", "candidates_per_second",
                         "max_heap_sample_bytes", "allocated_bytes"])
        for (size, key), samples in sorted(groups.items()):
            assert len(samples) == 3 and all(s["outcome"] == "STATIC_OK" for s in samples)
            def median(name):
                return statistics.median(int(s[name]) for s in samples)
            writer.writerow([size, key, len(samples), median("used"), median("ripups"), median("crossings"),
                             median("blocks"), *[round(median(k) / 1e6, 4) for k in
                             ("route_ns", "physical_check_ns", "total_ns")], round(size * 1e9 / median("total_ns"), 2),
                             round(median("candidates") * 1e9 / median("total_ns"), 2),
                             max(int(s["heap_high_sample_bytes"]) for s in samples), median("thread_allocated_bytes")])
    budgets()


def calibrate():
    # Check the two independent sources of cost, from the routing benchmark and the native repair jobs.
    directory = HERE / "results/cost"
    with (directory / "routes.csv").open(encoding="utf-8", newline="") as file:
        runs = list(csv.DictReader(file))
    with (directory / "native.csv").open(encoding="utf-8", newline="") as file:
        worlds = {row["runId"]: row for row in csv.DictReader(file)}
    reports = load(HERE / "results/native.json")
    assert len(runs) == 60 and all(row["outcome"] == "STATIC_OK" for row in runs)
    peak = max(runs, key=lambda row: int(row["used"]))
    default = reports["river16"]["work"]["limits"]["work"]
    assert all(int(row["work_limit"]) == default for row in runs)
    totals = dict(defaultWork=default, meteringVersion=reports["river16"]["work"]["meteringVersion"],
                  routing=dict(runs=len(runs), candidates=sum(int(row["candidates"]) for row in runs),
                               peakCase=peak["case"], peakNets=int(peak["nets"]), peakWork=int(peak["used"]),
                               peakBlocks=int(peak["blocks"]), peakCrossings=int(peak["crossings"]),
                               peakRipups=int(peak["ripups"]),
                               highestHeapSampleBytes=max(int(row["heap_high_sample_bytes"]) for row in runs)),
                  native={})
    for name in ("river10", "river16"):
        job = reports[name]
        ledger = job["work"]
        assert ledger["limits"]["work"] == default and ledger["meteringVersion"] == totals["meteringVersion"]
        assert ledger["used"] + ledger["remaining"] == default and ledger["allocated"] == 0
        charged = {k: n for k, n in ledger["counts"].items() if k not in ("ITERATION", "CANDIDATE")}
        assert sum(charged.values()) == ledger["used"]
        measurements = [worlds[row["runId"]] for row in job["attempts"]]
        ticks = sum(int(row["simulationTicks"]) for row in measurements)
        assert ticks == charged["SIMULATION"] == sum(row["simulationTicks"] for row in job["attempts"])
        duration = sum(float(row["measuredRunMs"]) for row in measurements)
        totals["native"][name] = dict(used=ledger["used"], remaining=ledger["remaining"],
                                      candidates=ledger["counts"]["CANDIDATE"], charges=charged,
                                      runIds=[row["runId"] for row in measurements],
                                      measuredRunMs=round(duration, 4), measuredTicksPerSecond=round(ticks * 1000 / duration, 2))
    write(work / "calibration.json", totals)


def instrument_events(p, result, run):
    issue = next(d for d in run["diagnostics"] if d["code"] == "TIMING_LATE")
    assert (issue["expectedGt"], issue["observedGt"]) == (6, 8)
    trace = api("instrument-events", "trace_read", p, None, report=run["report"],
                blueprint=result["blueprint"], port="finish")
    assert trace["runId"] == run["runId"] and trace["candidateId"] == result["candidateId"]
    events = [row for row in trace["events"] if row.get("after", 0) > 0]
    cells = load(Path(result["blueprint"]).parent / "ir/physical.json")["cells"]
    relay = next(row for row in cells if row["owner"] == "connect[rack.send]" and row["block"] == "minecraft:repeater")
    stages = [
        ("drive", None, 0, 43), ("input", 0, 0, 6), ("first", 1, 2, 8),
        ("patch", 2, 6, 10), ("send", 3, 6, 13), ("relay", relay["pos"]["x"], 8, 27), ("output", 23, 8, 20)
    ]
    evidence = []
    for label, x, gt, line in stages:
        marker = None if x is None else dict(x=x, y=1, z=3)
        event = next(row for row in events if row.get("machinePos") == marker)
        source = event["location"]["source"]
        assert event["gt"] == gt and source["line"] == line
        if label in ("input", "first", "patch", "send"):
            assert any("[row=1]" in frame for frame in source["chain"])
        if label in ("first", "patch", "relay"):
            opts = dict(state="delay") if label != "relay" else {}
            result_name = "instrument-origin" if label == "patch" else "instrument-" + label
            lookup = api(result_name, "source_locate", p, None, blueprint=result["blueprint"], report=run["report"],
                         event=event["seq"], trial=event["trial"], **opts)
            assert lookup["event"]["seq"] == event["seq"] and lookup["source"] == source
            if label == "relay":
                assert "restore strength" in source["reason"] and "connect rack.send -> lens.read" in source["chain"]
            else:
                number = 0 if label == "first" else 1
                assert any(f"[stage={number}]" in frame for frame in source["chain"])
                assert source["reason"] == ("delay" if label == "first" else "patch")
        evidence.append(dict(label=label, seq=event["seq"], gt=gt, pos=marker, source=source,
                             before=event["before"], after=event["after"]))
    write(work / "instrument-chain.json", evidence)


def fixture_outcome(project_dir, parent, result, direct, original):
    assert parent["candidateId"] == result["parentId"] and result["status"] == "ERROR"
    assert "candidateId" not in result and not result.get("physicalChanges")
    assert Path(parent["blueprint"]).read_bytes() == original
    assert result["work"]["counts"].get("REPAIR", 0) == 0 and result["work"]["allocated"] == 0
    assert result["diagnostic"]["candidateId"] == parent["candidateId"] == direct["candidateId"]
    for response in (result, direct):
        assert (response["code"], response["stopReason"]) == ("FIXTURE_OVERLAP", "INVALID_STIMULUS")
        assert (response["stage"], response["responsibility"]) == ("installation", "input")
        assert response["site"]["port"] == "src" and response["site"]["world"] == dict(x=14, y=121, z=30)
        assert response["budget"]["counts"].get("SIMULATION") == 0 and response["budget"]["allocated"] == 0
        assert not Path(response["basis"]).with_name("observations.json").exists()
    assert not any((project_dir / "out").rglob("launch.log"))
    return dict(parentId=result["parentId"], status=result["status"], specId=result["specId"],
                code=result["code"], stopReason=result["stopReason"], stage=result["stage"],
                responsibility=result["responsibility"], site=result["site"],
                unchanged=True, attempts=result["attempts"], work=result["work"],
                directRun=direct["runId"], repairRun=result["runId"])


def native():
    chosen = args.only or ["gap", "channels", "instrument", "fixture", "branch", "guard", "late", "river16", "river10"]
    for sample in chosen:
        if sample == "fixture":
            p = project("branch", "buoys.branch.ReceiverRack", edit="sender.send", name="fixture",
                        change=lambda s: s.replace("    expose sender.feed", "    self[-1,1,0] = mc.stone\n    expose sender.feed"))
            parent = build("fixture-parent", p)
            original = Path(parent["blueprint"]).read_bytes()
            rejected = api("fixture-attempt", "design_route_repair", p, "ERROR", blueprint=parent["blueprint"],
                           authorizedNetworks=["sender.send"], test="Delivery")
            direct = api("fixture-direct", "sim_run", p, "ERROR", blueprint=parent["blueprint"], test="Delivery")
            write(work / "fixture.json", fixture_outcome(p, parent, rejected, direct, original))
            continue
        if sample == "instrument":
            p = project(sample, "racks.trip.Scanner")
            result = build("instrument-build", p)
            run = api("instrument-sim", "sim_run", p, "FAIL", blueprint=result["blueprint"], test="Lag")
            instrument_events(p, result, run)
            continue
        if sample == "gap":
            p = project("wires", "review.wires.Separate", name="gap")
            candidate = build("gap-build", p)
            checks = [row for row in metadata(candidate)["pendingChecks"] if row["operation"] == "support"]
            assert {row["owner"] for row in checks} == {"north.line", "south.line"}
            assert all(row["status"] == "UNKNOWN" for row in checks)
            run = api("gap-sim", "sim_run", p, "PASS", blueprint=candidate["blueprint"], test="Gap")
            observed = {row["id"]: row["status"] for row in load(run["report"])["obligations"] if row.get("operation") == "support"}
            for row in checks:
                row["measuredStatus"] = observed[row["id"]]
                assert row["measuredStatus"] == "PASS"
            write(work / "gap-checks.json", checks)
            samples = load(Path(run["report"]).with_name("observations.json"))["trials"][0]["samples"]
            assert any(r["values"]["upper"] and r["values"]["source"] for r in samples)
            assert all(not r["values"]["lower"] for r in samples)
            continue
        if sample == "channels":
            p = project(sample, "test.water.Channels")
            result = build("levels-build", p)
            run = api("levels-sim", "sim_run", p, "PASS", blueprint=result["blueprint"], test="Calibration")
            trial = load(Path(run["report"]).with_name("observations.json"))["trials"][0]
            levels = {row["gt"]: row["values"] for row in trial["samples"] if row["phase"] == "pre"}
            for gt, level in [(16, 1), (32, 7), (48, 15), (64, 0)]:
                assert levels[gt]["level"] == level and bool(levels[gt]["active"]) == bool(level)
            write(work / "level-readback.json", [{"gt": gt, **levels[gt]} for gt in (2, 12, 16, 32, 48, 64)])
            continue
        if sample == "late":
            p = project(sample, "buoys.early.Sender", edit="reed.send")
            opts = dict(authorizedNetworks=["reed.send"], test="Delivery")
        elif sample in ("branch", "guard"):
            p = project(sample, "buoys." + ("guarded" if sample == "guard" else "branch") + ".ReceiverRack", edit="sender.send")
            second = "Overhead" if sample == "guard" else "Delivery"
            opts = dict(authorizedNetworks=["sender.send"], group={"all": [{"test": "Pulses"}, {"test": second}]})
        elif sample in ("river16", "river10"):
            n = int(sample[5:])
            p = river(n)
            opts = dict(authorizedNetworks=["ridge.X0" if n == 16 else "ridge.Z2"],
                        scene="Estuary" if n == 16 else "Marsh", compareFull=True)
        else:
            raise ValueError(sample)
        parent = build(sample + "-parent", p, "buoys.early.ReceiverRack" if sample == "late" else None)
        verdict = "FAIL" if sample == "guard" else "PASS"
        q = api(sample + "-repair", "design_route_repair", p, verdict, blueprint=parent["blueprint"], **opts)
        if q.get("jobsDir"):
            events = Path(q["jobsDir"]) / q["rootJobId"] / "events.jsonl"
            balances = []
            for line in read(events).splitlines():
                event = json.loads(line)
                info = event["data"]
                if "progress" not in info:
                    continue
                meter = info["progress"]
                assert meter["used"] + meter["allocated"] + meter["remaining"] == meter["limits"]["work"]
                if info.get("event") in ("allocated", "settled"):
                    balances.append(dict(event=info["event"], seq=event["seq"], epoch=event["timeEpochMs"],
                                         used=meter["used"], allocated=meter["allocated"], remaining=meter["remaining"],
                                         advanced=meter["counts"].get("SIMULATION", 0)))
            assert balances and max(x["allocated"] for x in balances) > 0 and balances[-1]["allocated"] == 0
            write(work / (sample + "-charges.json"), balances)
        fail, success = q["attempts"]
        assert fail["result"] == "FAIL" and success["result"] == verdict
        assert q["candidateId"] == success["candidateId"] != q["parentId"] == fail["candidateId"] == parent["candidateId"]
        assert q["specId"] == fail["specId"] == success["specId"] and q["physicalChanges"]
        if sample == "late":
            assert q["entry"] == metadata(parent)["entry"] == "buoys.early.ReceiverRack"
            assert q["feedback"]["feedback"]["failure"] == "LATE"
            assert q["feedback"]["rerouted"] == ["reed.send"]
            baseline = metadata(parent)["layout"]["timing"]
            retested = metadata(q)["layout"]["timing"]
            assert baseline["receiver.read"]["gt"] > retested["receiver.read"]["gt"]
            assert q["diagnostic"]["receiver"] == "receiver.read" and retested["far.read"]["power"] > 0
        elif sample in ("branch", "guard"):
            for row in q["attempts"]:
                assert row["members"] == 2
            assert q["feedback"]["rerouted"] == ["sender.send"]
            assert q["feedback"]["changedCells"]
            if sample == "guard":
                assert q["stopReason"] == "RETEST_FAILED"
                profiles = [[m["status"] for m in load(a["report"])["members"]] for a in q["attempts"]]
                assert profiles == [["FAIL", "PASS"], ["PASS", "FAIL"]], profiles
            else:
                prior = api("branch-prior", "design_route_repair", p, "BUDGET_EXHAUSTED",
                            blueprint=parent["blueprint"], authorizedNetworks=["sender.send"],
                            report=fail["report"], budget={"simulationTicks": 1})
                assert prior["reportedRun"] == fail["runId"] and prior["attempts"][0]["stage"] == "verify_failure"
                assert "candidateId" not in prior and len(prior["attempts"]) == 1 and "SIMULATION" in prior["stopReason"]
                fresh = api("branch-repeat", "design_route_repair", p, "PASS", candidateId=parent["candidateId"],
                            authorizedNetworks=["sender.send"], report=fail["report"])
                assert fresh["reportedFailure"] == fresh["reproducedFailure"]
                first, second, third = fresh["attempts"]
                assert len({first["runId"], second["runId"], third["runId"]}) == 3
                assert first["result"] == second["result"] == "FAIL" and third["result"] == "PASS"
                assert fresh["triggerRunId"] == load(second["report"])["members"][0]["runId"]
        else:
            assert q["feedback"]["frozenNets"] == n - 1 and q["feedback"]["runId"] == fail["runId"]
            assert fail["failedAssertions"] > 0 and success["failedAssertions"] == 0
            assert fail["assertions"] == success["assertions"]
            assert q["fullRebuild"]["samePorts"] and q["fullRebuild"]["changedCells"] > 0


def compare_physical(before, after):
    def physical(result):
        ir = load(Path(result["blueprint"]).parent / "ir/physical.json")
        data = {k: ir.get(k) for k in ("parts", "ports", "entities", "blockEntities", "cells")}
        data.update({k: ir["metadata"].get(k) for k in ("obligations", "pendingChecks", "spaceUsage")})
        data["cells"].sort(key=lambda c: (c["part"], c["pos"]["x"], c["pos"]["y"], c["pos"]["z"]))
        return data
    left, right = physical(before), physical(after)
    return {k: v == right[k] for k, v in left.items()}


def incremental():
    p = project("estuary", "site.estuary.Buoy")
    src = p / "src/main.rsl"
    base = read(src)
    parent = api("inc-parent", "design_compile", p, parameters={"width": 12})
    parent_file = Path(parent["blueprint"])
    original = parent_file.read_bytes()
    comparisons = {}
    for tag in ("same", "component", "implementation", "connector", "site", "profile"):
        source = base
        opts = {"parameters": {"width": 17 if tag == "component" else 12}}
        if tag == "implementation":
            source = source.replace("crane using Standard", "crane using Enclosed")
        if tag == "connector":
            source = source.replace("display.read auto", "display.read using Redstone")
        if tag == "site":
            opts["site"] = dict(id="River", facts={"dry": True}, occupied=[[6, 1, 0]])
        if tag == "profile":
            java_run(HERE / "ChangeHeight.java", p / "profiles/lab-fabric.json").check_returncode()
        src.write_text(source, encoding="utf-8", newline="\n")
        if tag == "component":
            old_candidates = set(parent_file.parent.parent.iterdir())
            preview = api("preview-dependencies", "design_ir", p, "IR_OK", stage="layout",
                          compare=str(parent_file.parent / "ir/layout.json"), **opts)["comparison"]
            assert preview["scope"] == "dependency-preview" and preview["requiresWholeMachineCheck"]
            assert set(preview["affectedDrivers"]) == {"crane.send", "relay.forward"}
            assert set(parent_file.parent.parent.iterdir()) == old_candidates and parent_file.read_bytes() == original
        inc = api("inc-" + tag, "design_compile", p, incrementalFrom=parent["blueprint"], **opts)
        fresh = api("full-" + tag, "design_compile", p, **opts)
        equal = compare_physical(inc, fresh)
        for kind, result in (("inc", inc), ("full", fresh)):
            diff = api(f"delta-{kind}-{tag}", "design_diff", p, None,
                       parent=parent["blueprint"], child=result["blueprint"])
            if kind == "inc":
                saved = diff["physicalChanges"]
            else:
                equal["physicalDiff"] = saved == diff["physicalChanges"]
        audit = inc["incremental"]
        comparisons[tag] = dict(incremental=audit, same=equal, incStatus=inc["status"], fullStatus=fresh["status"],
                                parent=parent["candidateId"], incId=inc["candidateId"], fullId=fresh["candidateId"])
        assert audit["scope"] == "whole-machine" and parent_file.read_bytes() == original
        if tag == "component":
            comparisons[tag]["preview"] = {k: preview[k] for k in ("scope", "requiresWholeMachineCheck", "affectedInstances", "affectedDrivers")}
        write(work / "incremental-summary.json", comparisons)
        assert all(equal.values()), (tag, equal)
        if tag in ("same", "component", "connector", "implementation"):
            assert audit["reusedCells"] > 0 and "signal.send" in audit["routes"]["reused"]
        if tag in ("component", "implementation", "connector"):
            assert {"crane.send", "relay.forward"} <= set(audit["routes"]["rerouted"])
            assert "downstream" in audit["routes"]["causes"]["relay.forward"]
        if tag == "profile":
            assert audit["reusedCells"] == 0 and "profile" in audit["fallback"]


def archive_comparisons(directory):
    """Keep the actual alternatives and both physical outputs for every incremental comparison."""
    labels = ["frontier-build", "frontier", "order-weighted", "order-pareto", "cargo-identity",
              "inc-parent", "preview-dependencies"]
    for tag in load(directory / "incremental-summary.json"):
        labels.extend(prefix + tag for prefix in ("inc-", "full-", "delta-inc-", "delta-full-"))
    with zipfile.ZipFile(directory / "comparisons.zip", "w", compression=zipfile.ZIP_DEFLATED) as bundle:
        for name in labels:
            result = directory / (name + ".json")
            bundle.write(result, name + "/result.json")
            bundle.write(directory / (name + "-request.json"), name + "/request.json")
            row = load(result)
            products = [row, *row.get("layoutAlternatives", []), *row.get("ranking", [])]
            for candidate in products:
                if "blueprint" not in candidate:
                    continue
                parent = Path(candidate["blueprint"]).parent
                folder = name + "/" + candidate["candidateId"] + "/"
                bundle.write(parent / "candidate.rsbp", folder + "candidate.rsbp")
                bundle.write(parent / "ir/physical.json", folder + "ir/physical.json")


if __name__ == "__main__":
    if args.suite in ("history", "all"):
        p = project("valley", "valley.forms.Bank", name="foreign-bank")
        unrelated_yield(p, build("foreign-parent", p))
    if args.suite == "waves":
        with zipfile.ZipFile(HERE / "results/native.zip") as evidence:
            evidence.extractall(work)
        review = java_run(HERE / "ReviewWaves.java", work, HERE / "results/native.json", HERE.parents[1] / "04/results")
        if review.returncode:
            raise RuntimeError(review.stderr)
        print(review.stdout)
        records = [json.loads(line) for line in review.stdout.splitlines()]
        write(work / "waves.json", [row for row in records if "scope" not in row])
        write(work / "geometry.json", [row for row in records if row.get("scope") == "physical"])
        write(work / "legacy-waves.json", [row for row in records if row.get("scope") == "history-only"])
        calibrate()
    if args.suite in ("policies", "controls", "all"):
        policies()
    if args.suite in ("static", "controls", "all"):
        controls()
    if args.suite in ("nested", "controls", "all"):
        nested()
    if args.suite in ("rank", "controls", "all"):
        rank()
    if args.suite in ("sites", "all"):
        site_comparison()
    if args.suite in ("incremental", "controls", "all"):
        incremental()
    if args.suite in ("controls", "all"):
        archive_comparisons(work)
    if args.suite in ("cost", "all"):
        cost()
    if args.suite in ("native", "all"):
        native()
