"""Offline I2/I3 pairs. python -X utf8 replay.py KIT NEW_WORK [--cases program swap ...]

Reuse the prototype's real API client. Each arm starts a separate JVM, reopens
the published candidate from the index and reconstructs timing from its cells.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import zipfile

import psutil

HERE = Path(__file__).resolve().parent
EVIDENCE = HERE.parents[1]
PROTO = EVIDENCE / "prototype-v14/incremental"
REV = "rsl-1.0-draft.4"
CASES = ("program", "swap", "move", "share", "profile", "support", "wrong")


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def change(text, before, after):
    assert text.count(before) == 1, before
    return text.replace(before, after)


def inputs(case):
    if case == "program":
        old = (HERE / "Twin.rsl").read_text("utf-8")
        return old, change(old, "[0, 1, 3, 2]", "[0, 2, 3, 2]")
    old = new = (PROTO / "channel.rsl").read_text("utf-8")
    if case == "swap":
        new = change(old, "    connect trunk.drive -> relay.capture auto",
                     "    place Monitor() as valley at (25,0,-3) fixed\n    connect trunk.drive -> valley.capture auto")
        new = change(new, "    expose trunk.capture", "    expose relay.capture as upstream\n    expose trunk.capture")
        for level in ("false", "true"):
            drive = "        drive dut.feed = " + level
            new = change(new, drive, drive.replace("feed", "upstream") + "\n" + drive)
    if case == "share":
        tongue = (HERE.parent / "slices/Boundary.rsl").read_text("utf-8").split("\n\n")[1]
        source = change(old, "machine Ridge", tongue + "\n\nmachine Ridge")
        a = "    place Tongue() as capA at (32,0,8) fixed\n"
        b = "    place Tongue() as capB at (32,0,8) mirror X fixed\n"
        rule = "    require sharedCell(capA[0,0,0], capB[0,0,0])\n"
        marker = "    expose trunk.capture"
        old = change(source, marker, a + b + rule + marker)
        new = change(source, marker, b + marker)
    if case == "support":
        marker = "            place sources[i]"
        old = change(old, marker, "            self[27,0..=5,16+9*i] = mc.glass\n" + marker)
    if case == "wrong":
        new = old.replace("Ridge", "Plateau")
    return old, new


def prepare(kit, work, timers):
    home = Path(os.environ.get("JAVA_HOME", "_"))
    if not (home / "release").exists() or 'JAVA_VERSION="25' not in (home / "release").read_text("utf-8"):
        home = next(Path("C:/Program Files/Eclipse Adoptium").glob("jdk-25*"))
    ext = ".exe" if os.name == "nt" else ""
    classes = work / "classes"
    classes.mkdir()
    cp = os.pathsep.join([str(classes), str(kit / "tools/lib/*")])
    # Streaming builds call lowerPhysical directly. Keep the prototype's timers
    # and client checks, and also record the exact submission-to-open interval.
    client = (PROTO / "Measure.java").read_text("utf-8")
    client = change(client, '"run","layout","physical"', '"run","layout","lowerPhysical"')
    client = change(client, '"route","check","physical","publish"', '"route","check","lowerPhysical","publish"')
    # Count actual logic preparation, template generation and installation calls.
    # The four-argument alternatives overload delegates to the five-argument one.
    watch = '"dev/rsl/core/BlueprintIO",List.of("write","read")'
    # Derived builds use the typed parent entry points. Keep the three-argument
    # timer for older packages and avoid counting the nested four-argument writer.
    timed = '"dev/rsl/core/BlueprintIO",List.of("write","read","writeDerived","readParent")'
    label = 'if("read".equals(name))'
    client = change(client, label, 'if("writeDerived".equals(name))name="write";\n'
                    '        if("readParent".equals(name))name="priorRead";\n        ' + label)
    client = change(client, watch, timed + ',\n            "dev/rsl/logic/Synthesizer",List.of("prepare","alternatives"),'
                    + '\n            "dev/rsl/compiler/Expansion$Frame",List.of("installCircuit")')
    selector = '(!method.equals("write") || m.methodTypeSymbol().parameterCount()==3)'
    client = change(client, selector, selector + ' && (!method.equals("alternatives") || m.methodTypeSymbol().parameterCount()==5)')
    marker = 'stats.addProperty("lookupAndReopenNs",opened-reopen);'
    client = change(client, marker, marker + '\n                stats.addProperty("readyNs",opened-submitted);')
    (work / "Measure.java").write_text(client, encoding="utf-8")
    subprocess.run([home / ("bin/javac" + ext), "-J-Xmx256m", "-J-XX:ActiveProcessorCount=2", "-proc:none",
                    "-encoding", "UTF-8", "-cp", cp, "-d", classes, work / "Measure.java"], check=True)
    vm = [str(home / ("bin/java" + ext)), "-Xmx256m", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
          "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
    if timers:
        with zipfile.ZipFile(work / "timer.jar", "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nPremain-Class: dev.rsl.tools.Measure\r\n\r\n")
            for item in (classes / "dev/rsl/tools").glob("Measure*.class"):
                jar.write(item, item.relative_to(classes).as_posix())
        vm.append("-javaagent:" + str(work / "timer.jar"))
    return [*vm, "-cp", cp, "dev.rsl.tools.Measure"]


def build(kit, vm, case, root, mode, source, prior=None):
    folder = root / mode
    folder.mkdir(parents=True)
    project = root / ("fresh" if mode == "cold" else "project")
    sample = kit / "examples/logic-lab"
    if not project.exists():
        (project / "src").mkdir(parents=True)
        shutil.copytree(sample / "profiles", project / "profiles")
        shutil.copyfile(sample / "rsl.lock", project / "rsl.lock")
    program = case == "program"
    module, entry, test = ("bench.program", "Twin", "Fetch") if program else ("ridge.channel", "Ridge", "Pulse")
    if case == "wrong" and prior:
        entry = "Plateau"
    config = (sample / "rsl.toml").read_text("utf-8").replace("bench.word", module).replace("WordStep", entry)
    assert REV in config
    (project / "rsl.toml").write_text(config, encoding="utf-8", newline="\n")
    if case == "profile" and mode != "parent":
        shutil.copyfile(EVIDENCE / "04/results/cascade/profile.json", project / "profiles/lab-fabric.json")
    for path in [project / "src/main.rsl", folder / "input.rsl"]:
        path.write_text(source, encoding="utf-8", newline="\n")
    req = dict(project=str(project), test=f"{module}.{test}")
    if not program:
        offset = -3 if mode == "parent" else {"swap": 6, "move": 11}.get(case, -3)
        req["parameters"] = dict(offset=offset, lanes=1)
    if prior:
        req["incrementalFrom"] = prior
    save(folder / "request.json", req)
    env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"),
               RSL_STATE_HOME=str(folder / "state"), RSL_JOBS=str(folder / "jobs"))
    peak = 0
    with (folder / "console.log").open("wb") as log:
        start = time.perf_counter_ns()
        proc = subprocess.Popen([*vm, folder], cwd=folder, env=env, stdout=log, stderr=subprocess.STDOUT)
        client = psutil.Process(proc.pid)
        while proc.poll() is None:
            try:
                info = client.memory_info()
                peak = max(peak, getattr(info, "peak_wset", info.rss))
                proc.wait(timeout=.025)
            except (psutil.NoSuchProcess, subprocess.TimeoutExpired):
                pass
        elapsed = time.perf_counter_ns() - start
    save(folder / "process.json", dict(code=proc.returncode, processNs=elapsed, peakBytes=peak))
    assert proc.returncode == 0, folder / "console.log"
    response = read(folder / "response.json")
    times = read(folder / "times.json")
    metrics = dict(status=response["status"], apiMs=times["apiNs"]/1e6, processMs=elapsed/1e6, peakBytes=peak,
                   stageCalls={k: len(v) for k, v in times["methodsNs"].items()},
                   stagesMs={k: sum(v)/1e6 for k, v in times["methodsNs"].items()})
    if case == "wrong" and prior:
        assert response["status"] == "ERROR" and "CANDIDATE_MISMATCH" in response.get("message", ""), response
        assert not response.get("candidateId") and not response.get("blueprint")
        return dict(**metrics, message=response["message"]), None
    assert response["status"] == "STATIC_OK", response.get("message", folder)
    assert times["specReopened"] and times["readbackEqualsPhysicalIr"] and times["reconstructedTiming"]
    path = Path(response["blueprint"])
    ir = read(path.parent / "ir/physical.json")
    layout = ir["metadata"]["layout"]
    cache = layout["incrementalRoutes"]
    routing = cache["work"]
    budget = response["budget"]["counts"]
    material = ir["materialization"]
    assert material["newCells"] + material["reusedCells"] == material["assembledCells"] == len(ir["cells"])
    assert response["cells"] == routing["checkedCells"] == len(ir["cells"])
    assert budget.get("PHYSICAL", 0) == material["newCells"]
    assert budget.get("EXPANSION", 0) == routing["expansions"]
    assert routing["checkedReceivers"] == len(layout["timing"])
    reused = set(cache["reused"])
    for key in ["expansions", "searches"]:
        assert routing["reused" + key.title()] == sum(
            d[key] for d in cache["decisions"] if d["driver"] in reused)
    inc = response.get("incremental", {})
    row = dict(**metrics, blueprint=str(path), candidateId=response["candidateId"], designId=response["designId"],
               profileId=response["profileId"], specId=response["specId"], revision=response["revision"],
               archiveBytes=times["archiveBytes"], reopenMs=times["lookupAndReopenNs"]/1e6, readyMs=times["readyNs"]/1e6,
               auditMs=times["clientChecksNs"]/1e6, cells=response["cells"], budget=budget,
               materialization=material, routing=routing, reused=sorted(reused), rerouted=cache["rerouted"],
               checkedReceivers=list(layout["timing"]), parentCandidateId=inc.get("parentCandidateId"),
               fallback=inc.get("fallback"))
    print(case, mode, row["cells"], "cells", routing["expansions"], "expanded", routing["reusedExpansions"],
          "cached", round(row["apiMs"]), "ms", flush=True)
    save(folder / "summary.json", row)
    return row, ir


def normalized(data):
    """Omit identities and measured work. Keep origins, decisions and all physical facts."""
    for name in ("candidateId", "rootJobId", "irId", "budget", "incremental", "reusedArchiveSections"):
        data.pop(name, None)
    data.get("previous", {}).pop("irId", None)
    for stage in data.get("lineage", []):
        stage.pop("irId", None)
    for key in ("reusedCells", "newCells"):
        data.get("materialization", {}).pop(key, None)

    def solver(layout):
        layout.pop("work", None)
        layout.pop("atGeneration", None)
        cache = layout.get("incrementalRoutes", {})
        for field in ("causes", "fallback", "affected", "removed", "reused", "rerouted", "work"):
            cache.pop(field, None)

    meta = data.get("metadata", {})
    meta.pop("parentCandidateId", None)
    meta.pop("incremental", None)
    solver(meta.get("layout", {}))
    for item in data.get("placements", []) + meta.get("instancePlacements", []):
        if "solver" in item:
            item.pop("work", None)
            solver(item["solver"]["layout"])
    return data


def grid(ir):
    result = {(c["part"], *(c["pos"][axis] for axis in "xyz")): (c["block"], c["state"]) for c in ir["cells"]}
    assert len(result) == len(ir["cells"])
    return result


def check_sections(parent, actual, before, after, reported):
    """Reconstruct section eligibility independently from the ordered physical IR."""
    def groups(ir):
        cells = {}
        for cell in ir["cells"]:
            section = tuple(cell["pos"][k] // 16 for k in "xyz")
            cells.setdefault((cell["part"], *section), []).append(cell)
        return cells

    def index(z):
        rows = json.loads(z.read("manifest.json"))["sections"]
        return {(s["partId"], *(s["section"][k] for k in "xyz")): s for s in rows if s.get("blocks")}

    left, right = groups(before), groups(after)
    retained = 0
    with zipfile.ZipFile(parent["blueprint"]) as a, zipfile.ZipFile(actual["blueprint"]) as b:
        old, new = index(a), index(b)
        if old.keys() != left.keys() or new.keys() != right.keys():
            return False
        for k in left.keys() & right.keys():
            if left[k] != right[k] or old[k]["origins"] != new[k]["origins"]:
                continue
            for field in ("blocks", "origins"):
                x, y = old[k][field], new[k][field]
                if x != y or a.read(x) != b.read(y):
                    return False
            retained += 1
    return reported == retained


def same_route(before, after):
    # A distant instance can move the implicit outer bounds. The route and its
    # visited positions must agree, and no changed face may cross those probes.
    old, new = dict(before), dict(after)
    a, b = old.pop("scope"), new.pop("scope")
    if old != new or not old["probes"]:
        return False
    for axis in "xyz":
        low = a["min"][axis], b["min"][axis]
        high = a["max"][axis], b["max"][axis]
        if low[0] != low[1] and old["probes"]["min"][axis] < max(low):
            return False
        if high[0] != high[1] and old["probes"]["max"][axis] > min(high):
            return False
    return True


def compare(case, root, data, emit):
    parent = data["parent"]
    actual = data["incremental"]
    if case == "wrong":
        assert actual["status"] == "ERROR" and "CANDIDATE_MISMATCH" in actual["message"]
        checks = dict(wrongEntryRejected=True)
        if "parentUnchanged" in data:
            checks["parentUnchanged"] = data["parentUnchanged"]
        return dict(**data, checks=checks)
    cold = data["cold"]
    a, b = (Path(row["blueprint"]).parent for row in (actual, cold))
    before = read(Path(parent["blueprint"]).parent / "ir/physical.json")
    after = read(a / "ir/physical.json")
    inc = after["metadata"]["incremental"]
    checks = dict(parentId=parent["candidateId"] == inc["parentCandidateId"] == actual["parentCandidateId"],
                  sameRevision=actual["revision"] == cold["revision"],
                  sameDesign=actual["designId"] == cold["designId"],
                  sameProfile=actual["profileId"] == cold["profileId"],
                  sameSpec=actual["specId"] == cold["specId"])
    for name in ("ir/structure.json", "ir/logic.json", "ir/layout.json", "ir/physical.json", "compile.json"):
        checks[name] = normalized(read(a / name)) == normalized(read(b / name))
    report = read(a / "compile.json")
    if "reusedArchiveSections" in report:
        checks["archiveSections"] = (not read(b / "compile.json").get("reusedArchiveSections")
                                     and check_sections(parent, actual, before, after, report["reusedArchiveSections"]))
    for name in ("scenario.json", "acceptance.json"):
        checks[name] = read(a / name) == read(b / name)
    for key in ("searches", "expansions"):
        route = actual["routing"]
        checks[key] = route[key] + route["reused" + key.title()] == cold["routing"][key]
    checks["newCells"] = actual["materialization"]["newCells"] == inc["rebuiltCells"]
    checks["reusedCells"] = actual["materialization"]["reusedCells"] == inc["reusedCells"]
    checks["cold"] = cold["materialization"]["reusedCells"] == 0 and not cold["reused"]
    if "parentUnchanged" in data:
        checks["parentUnchanged"] = data["parentUnchanged"]
    old, new = grid(before), grid(after)
    diff = [(key, old.get(key), new.get(key)) for key in sorted(old.keys() | new.keys()) if old.get(key) != new.get(key)]
    if emit:
        save(root / "physical-changes.json", diff)
    cache = after["metadata"]["layout"]["incrementalRoutes"]
    reused, rebuilt = set(actual["reused"]), set(actual["rerouted"])
    prior = before["metadata"]["layout"]["incrementalRoutes"]
    old_decisions = {d["driver"]: d for d in prior["decisions"]}
    new_decisions = {d["driver"]: d for d in cache["decisions"]}
    checks["sameRoutes"] = all(same_route(old_decisions[d], new_decisions[d]) for d in reused)
    checks["allDrivers"] = reused.isdisjoint(rebuilt) and reused | rebuilt == set(new_decisions)
    checks["allRechecked"] = set(cache["rechecked"]) == set(new_decisions)
    checks["placementWork"] = (actual["budget"]["PLACEMENT"] - actual["routing"]["searches"]
                               == cold["budget"]["PLACEMENT"] - cold["routing"]["searches"])
    details = {}
    if case == "program":
        def programs(ir):
            return {row["path"]: [item["value"] for item in row["parameters"]["image"]]
                    for row in ir["instances"] if "image" in row["parameters"]}
        old_rom, new_rom = programs(before), programs(after)
        details.update(before=old_rom, after=new_rom)
        for name in ("logicContracts", "logicTemplates"):
            old_logic, new_logic = ({row["instance"]: row for row in frame["metadata"][name]}
                                    for frame in (before, after))
            checks[name] = old_logic["west"] != new_logic["west"] and old_logic["east"] == new_logic["east"]
        checks["eastCells"] = ([c for c in before["cells"] if c["owner"] == "east"]
                               == [c for c in after["cells"] if c["owner"] == "east"])
        checks.update(oneWord=old_rom == dict(west=[0, 1, 3, 2], east=[3, 2, 1, 0])
                      and new_rom == dict(west=[0, 2, 3, 2], east=old_rom["east"]),
                      nonemptyLocalDelta=bool(diff) and all(key[1] < 0 for key, *_ in diff),
                      unaffectedLines=reused == {"eastFeed.lines[0]", "eastFeed.lines[1]"},
                      changedLines=rebuilt == {"westFeed.lines[0]", "westFeed.lines[1]"})
    elif case in ("move", "swap"):
        trunk = cache["affected"]["trunk.drive"]
        first, last = trunk["before"], trunk["after"]
        details.update(trunk=trunk)
        checks.update(nonemptyDelta=bool(diff), isolated=reused == {"sources[0].drive"},
                      bothBranches=rebuilt == {"trunk.drive", "relay.drive"},
                      downstream="downstream" in cache["causes"]["relay.drive"],
                      oldDriver=first["at"]["x"] == -1, newDriver=last["at"]["x"] == (8 if case == "swap" else 13),
                      fanout=first["fanout"] == last["fanout"] == 2)
        if case == "swap":
            checks.update(removed=set(first["receivers"]) - set(last["receivers"]) == {"relay.capture"},
                          added=set(last["receivers"]) - set(first["receivers"]) == {"valley.capture"})
        else:
            checks.update(delay=first["receivers"]["upper.capture"]["gt"] == 2
                          and last["receivers"]["upper.capture"]["gt"] == 0,
                          strength=first["receivers"]["relay.capture"]["power"] == 1
                          and last["receivers"]["relay.capture"]["power"] == 15)
    elif case == "share":
        shared, = before["metadata"]["shared"]
        key = ("main", 32, 0, 8)
        cell, = [c for c in after["cells"] if c["part"] == key[0] and c["pos"] == dict(x=32, y=0, z=8)]
        details.update(formerOwners=shared["owners"], now=cell)
        checks.update(formerOwners=shared["owners"] == [s["block"]["path"] for s in shared["sources"]] == ["capA", "capB"],
                      sameBlock=old[key] == new[key] and new[key][0] == "minecraft:stone",
                      remainingOwner=cell["owner"] == cell["sources"]["block"]["path"] == "capB",
                      noStaleSharedRecord=not after["metadata"].get("shared"),
                      oneEndRemoved=len(diff) == 1 and diff[0][0] == ("main", 33, 0, 8) and diff[0][2] is None)
    elif case == "support":
        checks.update(changed=bool(diff), affected=rebuilt == {"sources[0].drive"},
                      freed="occupancy" in cache["causes"]["sources[0].drive"],
                      otherDrivers=reused == {"trunk.drive", "relay.drive"})
    elif case == "profile":
        checks.update(newProfile=parent["profileId"] != actual["profileId"],
                      reported="profile" in (actual["fallback"] or ""),
                      fullRebuild=not reused and not inc["reusedCells"] and actual["routing"]["reusedExpansions"] == 0)
    if case in ("program", "move", "swap", "support"):
        checks["stageReuse"] = actual["routing"]["reusedSearches"] > 0 and actual["routing"]["reusedExpansions"] > 0
    return dict(**data, checks=checks, changedBlocks=len(diff), causes=cache["causes"], **details)


def run(kit, vm, case, root, order):
    old, new = inputs(case)
    parent, _ = build(kit, vm, case, root, "parent", old)
    original = Path(parent["blueprint"]).read_bytes()
    rows = dict(parent=parent)
    for mode in order:
        if case == "wrong" and mode == "cold":
            continue
        prior = parent["blueprint"] if mode == "incremental" else None
        rows[mode], _ = build(kit, vm, case, root, mode, new, prior)
    rows["parentUnchanged"] = original == Path(parent["blueprint"]).read_bytes()
    save(root / "raw.json", rows)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--cases", nargs="+", choices=CASES)
    parser.add_argument("--cold-first", action="store_true")
    parser.add_argument("--timers", action="store_true", help="Enable inclusive method timers from Measure.java")
    parser.add_argument("--verify-only", action="store_true", help="Recheck existing results without any compilation")
    args = parser.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    order = ["cold", "incremental"] if args.cold_first else ["incremental", "cold"]
    if args.verify_only:
        cases = args.cases or read(work / "config.json")["cases"]
    else:
        cases = args.cases or CASES
        work.mkdir(parents=True, exist_ok=False)
        vm = prepare(kit, work, args.timers)
        save(work / "config.json", dict(vm=vm, kit=str(kit), cases=cases, order=["parent", *order],
                                        inclusiveTimers=args.timers,
                                        freshJvm=True, profileFallback=str(EVIDENCE / "04/results/cascade/profile.json")))
    failures = {}
    results = {}
    for case in cases:
        root = work / case
        rows = read(root / "raw.json") if args.verify_only else run(kit, vm, case, root, order)
        result = results[case] = compare(case, root, rows, not args.verify_only)
        failed = [name for name, success in result["checks"].items() if not success]
        if failed:
            failures[case] = failed
        print(case, "changed", result.get("changedBlocks"), "failed", failed, flush=True)
        if not args.verify_only:
            save(root / "comparison.json", result)
            save(work / "summary.json", results)
    if failures:
        raise AssertionError(failures)


if __name__ == "__main__":
    main()
