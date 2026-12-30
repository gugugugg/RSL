"""One cold-JVM prototype comparison per load. Each invocation creates a new directory.

python evidence/prototype-v14/incremental/verify.py <v1.4-kit> <new-directory>
The default uses the supplied kit's jars and draft.4. Only Measure.java is compiled.
Add --classes <integrated-classes> to override the kit's classes for a development run.
Add --plain to run the same client without method timers. Timings are inclusive and not additive.
"""
import argparse
from collections import Counter
import copy
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import zipfile

import psutil

HERE = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("kit", type=Path)
parser.add_argument("work", type=Path)
parser.add_argument("--classes", type=Path, help="Integrated classes preceding the selected kit jars")
parser.add_argument("--revision", type=int, default=4, choices=(2, 3, 4))
parser.add_argument("--suite", choices=("all", "move", "scaled", "changes"), default="all")
parser.add_argument("--lanes", type=int, default=6)
parser.add_argument("--plain", action="store_true")
parser.add_argument("--native", action="store_true", help="After measurement run the three moved-driver candidates in separate worlds")
parser.add_argument("--cold-first", action="store_true")
args = parser.parse_args()
kit = args.kit.resolve()
work = args.work.resolve()
work.mkdir(parents=True, exist_ok=False)
classes = work / "classes"
classes.mkdir()


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


home = Path(os.environ.get("JAVA_HOME", "_"))
if not (home / "release").is_file() or 'JAVA_VERSION="25' not in (home / "release").read_text(encoding="utf-8"):
    home = next(Path("C:/Program Files/Eclipse Adoptium").glob("jdk-25*"))
exe = ".exe" if os.name == "nt" else ""
java = str(home / ("bin/java" + exe))
classpath = [str(classes)]
inputs = [HERE / "Measure.java"]
if args.classes:
    classpath.append(str(args.classes.resolve()))
classpath.append(str(kit / "tools/lib/*"))
cp = os.pathsep.join(classpath)
subprocess.run([home / ("bin/javac" + exe), "-J-XX:ActiveProcessorCount=2", "-proc:none", "-encoding", "UTF-8",
                "-implicit:none", "-sourcepath", classes, "-cp", cp, "-d", classes, *inputs], cwd=work, check=True)
vm = [java, "-Dfile.encoding=UTF-8", "-XX:ActiveProcessorCount=2", "-Xmx640m"]
if not args.plain:
    with zipfile.ZipFile(work / "timer.jar", "w") as jar:
        jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nPremain-Class: dev.rsl.tools.Measure\r\n\r\n")
        for file in (classes / "dev/rsl/tools").glob("Measure*.class"):
            jar.write(file, file.relative_to(classes).as_posix())
    vm.append("-javaagent:" + str(work / "timer.jar"))
vm.extend(["-cp", cp, "dev.rsl.tools.Measure"])
save(work / "config.json", dict(command=vm, jdk=(home / "release").read_text(encoding="utf-8").splitlines()[:8],
     kit=str(kit), sources=list(map(str, inputs)), revision=args.revision, lanes=args.lanes, suite=args.suite,
     kitJars=sorted(p.name for p in (kit / "tools/lib").glob("*.jar")),
     overlayClasses=str(args.classes.resolve()) if args.classes else None,
     coldFirst=args.cold_first, freshJvm=True, inclusiveTimers=not args.plain, peakUnit="bytes",
     peakScope="whole JVM including client reopen and verification",
     peakMethod="OS process peak working set" if os.name == "nt" else "sampled process resident set"))

revision = f"rsl-1.0-draft.{args.revision}"
source = (HERE / "channel.rsl").read_text(encoding="utf-8")
barrier = source.replace("            place sources[i]", "            self[27,0..=5,16+9*i] = mc.glass\n            place sources[i]")
# Removing the old edge to the relay leaves its output network in place. Drive
# that input externally in the revised bench; the trunk gains another receiver.
swap = (source.replace("    connect trunk.drive -> relay.capture auto",
                       "    place Monitor() as valley at (25,0,-3) fixed\n    connect trunk.drive -> valley.capture auto")
        .replace("    expose trunk.capture", "    expose relay.capture as upstream\n    expose trunk.capture")
        .replace("        drive dut.feed", "        drive dut.upstream = false\n        drive dut.feed", 1)
        .replace("        drive dut.feed = true", "        drive dut.upstream = true\n        drive dut.feed = true"))


def project(path, text):
    if not path.exists():
        (path / "src").mkdir(parents=True)
        shutil.copytree(kit / "examples/cascade/profiles", path / "profiles")
        (path / "rsl.toml").write_text(f'''[project]
name = "ridge.channel"
version = "0.1.0"
language = "1.0"
semanticRevision = "{revision}"
entry = "ridge.channel.Ridge"

[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/lab-fabric.json"
''', encoding="utf-8", newline="\n")
        save(path / "rsl.lock", dict(format=2, language="1.0", semanticRevision=revision, minecraft="26.4.1",
                                     loader="fabric", roots={}, packages={}))
    (path / "src/main.rsl").write_text(text, encoding="utf-8", newline="\n")


def section(cell):
    return cell["part"] + "/" + ",".join(str(cell["pos"][axis] // 16) for axis in "xyz")


def build(directory, root, text, offset, lanes, parent=None, site=None):
    directory.mkdir(parents=True)
    project(root, text)
    shutil.copyfile(root / "src/main.rsl", directory / "input.rsl")
    request = dict(project=str(root), parameters=dict(offset=offset, lanes=lanes), test="ridge.channel.Pulse")
    if parent:
        request["incrementalFrom"] = str(parent)
    if site:
        request["site"] = site
    save(directory / "request.json", request)
    env = dict(os.environ, JAVA_HOME=str(home), RSL_STATE_HOME=str(directory / "state"), RSL_JOBS=str(directory / "jobs"),
               RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"))
    peak = 0
    with (directory / "console.log").open("wb") as log:
        started = time.perf_counter_ns()
        p = subprocess.Popen([*vm, str(directory)], cwd=directory, env=env, stdout=log, stderr=subprocess.STDOUT)
        client = psutil.Process(p.pid)
        while p.poll() is None:
            try:
                info = client.memory_info()
                peak = max(peak, getattr(info, "peak_wset", info.rss))
            except psutil.NoSuchProcess:
                break
            try:
                p.wait(timeout=0.02)
            except subprocess.TimeoutExpired:
                pass
        code = p.wait()
        elapsed = time.perf_counter_ns() - started
    save(directory / "process.json", dict(exitCode=code, peakBytes=peak, processNs=elapsed))
    if code:
        raise RuntimeError(f"See {directory / 'console.log'}")
    response = read(directory / "response.json")
    if response["status"] != "STATIC_OK":
        raise RuntimeError(f"{response['status']}: see {directory / 'response.json'}")
    bp = Path(response["blueprint"])
    ir = read(bp.parent / "ir/physical.json")
    layout = ir["metadata"]["layout"]
    budget = response["budget"]["counts"]
    cache = layout["incrementalRoutes"]
    routing = cache["work"]
    reuse = response.get("incremental", {})
    # The cell palette is reused by whole spatial sections. It can include
    # support cells and an unchanged fragment of a freshly searched route.
    sections = set(reuse.get("reusedSections", []))
    by_owner = Counter(c["owner"] for c in ir["cells"] if section(c) in sections)
    materialization = dict(rebuiltCells=reuse.get("rebuiltCells", len(ir["cells"])),
                           reusedCells=reuse.get("reusedCells", 0), reusedByOwner=dict(by_owner))
    reused_cells = materialization["reusedCells"]
    accounting = dict(
        cellTotal=response["cells"] == len(ir["cells"]) == materialization["rebuiltCells"] + reused_cells,
        sectionReuse=sum(by_owner.values()) == reused_cells,
        rootExpansion=budget.get("EXPANSION", 0) == routing["expansions"],
        rootPhysical=budget.get("PHYSICAL", 0) == len(ir["cells"]) - reused_cells,
        rootMatchesIr=all(budget.get(k, 0) == ir["budget"]["counts"].get(k, 0) for k in ("EXPANSION", "PHYSICAL")),
        cachedSearches=sum(d["searches"] for d in cache["decisions"] if d["driver"] in cache["reused"])
            == routing["reusedSearches"],
        cachedExpansions=sum(d["expansions"] for d in cache["decisions"] if d["driver"] in cache["reused"])
            == routing["reusedExpansions"])
    stats = read(directory / "times.json")
    result = dict(candidateId=response["candidateId"], cells=response["cells"], counts=response["counts"],
                  apiMs=stats["apiNs"] / 1e6, processMs=elapsed / 1e6, peakBytes=peak, archiveBytes=bp.stat().st_size,
                  reopenMs=stats["lookupAndReopenNs"] / 1e6, checkMs=stats["clientChecksNs"] / 1e6,
                  stagesMs={k: sum(v) / 1e6 for k, v in stats["methodsNs"].items()},
                  work=budget, routing=routing, materialization=materialization, accounting=accounting,
                  rerouted=cache["rerouted"], reused=cache["reused"], parentCandidateId=reuse.get("parentCandidateId"),
                  checkedReceivers=list(layout["timing"]), fallback=reuse.get("fallback"))
    save(directory / "summary.json", result)
    print(directory.relative_to(work), result["cells"], "cells,", reused_cells, "cached cells,",
          routing["expansions"], "expansions,", routing["reusedExpansions"], "cached expansions,",
          round(result["apiMs"]), "ms", flush=True)
    return bp, ir, result


def normalize(candidate):
    """Keep origins, constraints, material order and even cached search decisions."""
    data = copy.deepcopy(candidate)
    for key in ("candidateId", "rootJobId", "irId", "budget", "incremental"):
        data.pop(key, None)
    if "previous" in data:
        data["previous"].pop("irId", None)
    for row in data.get("lineage", []):
        row.pop("irId", None)

    def solver(layout):
        layout.pop("work", None)
        layout.pop("atGeneration", None)
        cache = layout.get("incrementalRoutes", {})
        for key in ("causes", "fallback", "affected", "removed", "reused", "rerouted", "work"):
            cache.pop(key, None)

    meta = data.get("metadata", {})
    for key in ("incremental", "parentCandidateId"):
        meta.pop(key, None)
    if "layout" in meta:
        solver(meta["layout"])
    for row in data.get("placements", []) + meta.get("instancePlacements", []):
        if "solver" in row:
            row.pop("work", None)
            solver(row["solver"]["layout"])
    return data


def grids(ir):
    return {(c["part"], tuple(c["pos"][k] for k in "xyz")): (c["block"], c["state"]) for c in ir["cells"]}


def compare(before, inc, full):
    warm, actual, _ = inc
    cold, expected, _ = full
    checks = {k: actual[k] == expected[k] for k in ("parts", "ports", "cells", "entities", "blockEntities",
              "networks", "instances", "operations", "anchors", "dimensions", "links", "unchecked")}
    a, b = actual["metadata"], expected["metadata"]
    for key in ("traceData", "partBindings", "connections", "spaceUsage", "obligations", "pendingChecks", "networkAudit"):
        checks[key] = a[key] == b[key]
    for key in ("timing", "ports", "bounds", "transforms", "reserved", "estimates", "connectorChoices", "selectedConditions"):
        checks["layout." + key] = a["layout"][key] == b["layout"][key]
    for stage in ("structure", "logic", "layout", "physical"):
        name = f"ir/{stage}.json"
        left, right = (actual, expected) if stage == "physical" else (read(warm.parent / name), read(cold.parent / name))
        checks[name] = left["stage"] == right["stage"] == stage and normalize(left) == normalize(right)
    for name in ("compile.json", "scenario.json", "acceptance.json"):
        left, right = read(warm.parent / name), read(cold.parent / name)
        checks[name] = normalize(left) == normalize(right) if name == "compile.json" else left == right
    old, new = grids(before), grids(actual)
    diff = sorted((part, xyz, old.get((part, xyz)), new.get((part, xyz)))
                  for part, xyz in old.keys() | new.keys() if old.get((part, xyz)) != new.get((part, xyz)))
    return checks, diff


def run(case, prior, next_text, lanes, x=11, site=None):
    root = work / case
    common, fresh = root / "project", root / "fresh"
    parent, old, prep = build(root / "parent", common, prior, -3, lanes)
    original = parent.read_bytes()
    results = {}
    for mode in (["cold", "incremental"] if args.cold_first else ["incremental", "cold"]):
        warm = mode == "incremental"
        results[mode] = build(root / mode, common if warm else fresh, next_text, x, lanes, parent if warm else None, site)
    inc, cold = results["incremental"], results["cold"]
    checks, changed = compare(old, inc, cold)
    checks["parentUnchanged"] = original == parent.read_bytes()
    parent_id = old["candidateId"]
    meta = inc[1]["metadata"]
    checks["parentId"] = parent_id == prep["candidateId"] == meta["parentCandidateId"]
    checks["incrementalParentId"] = parent_id == meta["incremental"]["parentCandidateId"] == inc[2]["parentCandidateId"]
    for arm, report in (("parent", prep), ("incremental", inc[2]), ("cold", cold[2])):
        checks[arm + ".accounting"] = all(report["accounting"].values())
    checks["samePlacementOutsideSearch"] = (inc[2]["work"]["PLACEMENT"] - inc[2]["routing"]["searches"]
                                            == cold[2]["work"]["PLACEMENT"] - cold[2]["routing"]["searches"])
    affected = inc[1]["metadata"]["incremental"]["routes"]
    row = dict(parent=prep, incremental=inc[2], cold=cold[2], checked=checks, changedBlocks=len(changed),
               affected=affected.get("affected", {}), causes=affected["causes"])
    save(root / "physical-changes.json", changed)
    save(root / "comparison.json", row)
    assert all(checks.values()), [k for k, ok in checks.items() if not ok]
    counts = inc[2]["routing"]
    assert counts["expansions"] + counts["reusedExpansions"] == cold[2]["routing"]["expansions"]
    assert counts["searches"] + counts["reusedSearches"] == cold[2]["routing"]["searches"]
    assert counts["checkedCells"] == inc[2]["cells"]
    assert counts["checkedReceivers"] == len(inc[2]["checkedReceivers"])
    if case in ("move", "scaled", "swap"):
        assert changed and set(affected["reused"]) == {f"sources[{i}].drive" for i in range(lanes)}
        assert set(affected["rerouted"]) == {"trunk.drive", "relay.drive"}
        assert "downstream" in affected["causes"]["relay.drive"]
        assert counts["reusedSearches"] >= lanes and counts["reusedExpansions"] > 0
        trunk = row["affected"]["trunk.drive"]
        before, after = trunk["before"], trunk["after"]
        assert before["at"]["x"] == -1 and after["at"]["x"] == x + 2
        assert before["fanout"] == after["fanout"] == 2
        if case == "swap":
            assert set(before["receivers"]) - set(after["receivers"]) == {"relay.capture"}
            assert set(after["receivers"]) - set(before["receivers"]) == {"valley.capture"}
        else:
            assert all(port["at"]["x"] // 16 != after["at"]["x"] // 16 for port in after["receivers"].values())
            assert before["receivers"]["upper.capture"]["gt"] == 2 and after["receivers"]["upper.capture"]["gt"] == 0
            assert before["receivers"]["relay.capture"]["power"] == 1 and after["receivers"]["relay.capture"]["power"] == 15
    if case == "site":
        assert "site" in inc[2]["fallback"] and not affected["reused"]
        assert inc[1]["metadata"]["incremental"]["reusedCells"] == 0
    if case == "freed":
        assert changed and affected["rerouted"] == ["sources[0].drive"]
        assert "occupancy" in affected["causes"]["sources[0].drive"]
        assert set(affected["reused"]) == {"trunk.drive", "relay.drive"}
    return row


summary = {}
cases = {"move": (source, source, 1), "scaled": (barrier, barrier, args.lanes),
         "swap": (source, swap, 1, 6), "freed": (barrier, source, 1, -3),
         "site": (source, source, 1, 11, dict(id="Hillside", facts={"dry": True}, occupied=[[50, 1, 0]]))}
for name, setup in cases.items():
    if args.suite in ("all", name) or args.suite == "changes" and name in ("swap", "freed", "site"):
        summary[name] = run(name, *setup)
        save(work / "summary.json", summary)

if args.native:
    if args.suite != "move":
        parser.error("--native uses --suite move")
    folder = work / "move"
    launcher = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    reports = {}
    for arm in ("parent", "incremental", "cold"):
        case = folder / arm
        project_path = folder / ("fresh" if arm == "cold" else "project")
        candidate = read(case / "response.json")
        command = [str(launcher), "test", "--project", str(project_path), "--blueprint", candidate["blueprint"],
                   "--spec-id", candidate["specId"], "--results", str(work / "trials"), "--json"]
        env = dict(os.environ, JAVA_HOME=str(home), RSL_STATE_HOME=str(case / "state"), RSL_JOBS=str(case / "jobs"),
                   RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"))
        result = subprocess.run(command, stdout=subprocess.PIPE, env=env)
        report = json.loads(result.stdout)
        save(case / "native.json", report)
        print(arm, report.get("status"), report.get("message", report.get("runId")), flush=True)
        if report.get("candidateId") != candidate["candidateId"] or report.get("specId") != candidate["specId"]:
            raise RuntimeError("Missing or unrelated candidate in " + arm)
        reports[arm] = {k: report[k] for k in ("runId","candidateId","specId","status","advancedGt","checks")}
    save(work / "native.json", reports)
    assert reports["incremental"]["specId"] == reports["cold"]["specId"]
    assert reports["incremental"]["checks"] == reports["cold"]["checks"]
    assert all(r["status"] == "PASS" for r in reports.values())
    samples, edges = {}, {}
    for arm, report in reports.items():
        trial = read(work / "trials" / report["runId"] / "observations.json")["trials"][0]
        samples[arm] = trial["samples"]
        edges[arm] = [{key: e[key] for key in ("port", "gt", "phase", "after")} for e in trial["events"]
                      if e.get("port") in ("primary", "secondary", "witness")
                      and e.get("after") and not e.get("before")]
    assert samples["incremental"] == samples["cold"] and edges["incremental"] == edges["cold"]
    save(work / "observed.json", dict(equalSamples=len(samples["cold"]), arrivals=edges))
