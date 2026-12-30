"""Offline compiler regression and serial vanilla trials. See README.md for the inputs."""
import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import zipfile

HERE = Path(__file__).resolve().parent
REV = "rsl-1.0-draft.4"
PARAMS = {"burst": (False, True), "inverse": (True, True), "low": (False, False), "high": (True, False)}


def read(path):
    return json.loads(path.read_text("utf-8-sig"))


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def project(kit, work, counter):
    sample = kit / "examples" / ("logic" if counter else "logic-lab")
    root = work / ("logic" if counter else "register")
    if root.is_dir():
        return root
    root.mkdir()
    shutil.copytree(sample / "profiles", root / "profiles")
    config = (sample / "rsl.toml").read_text("utf-8")
    lock = read(sample / "rsl.lock")
    if counter:
        shutil.copytree(sample / "src", root / "src")
        if "semanticRevision" not in config:
            config = config.replace("[project]", f'[project]\nsemanticRevision = "{REV}"')
        lock["semanticRevision"] = REV
    else:
        (root / "src").mkdir()
        shutil.copyfile(HERE / "Burst.rsl", root / "src/Burst.rsl")
        config = config.replace("bench.word", "bench.burst").replace("WordStep", "Register")
    assert REV in config and lock["semanticRevision"] == REV
    (root / "rsl.toml").write_text(config, encoding="utf-8")
    save(root / "rsl.lock", lock)
    return root


def command(kit, work, root, case, phase, *args):
    folder = work / case
    cli = kit / ("rsl.bat" if os.name == "nt" else "rsl")
    command = [str(cli), *args, "--project", str(root), "--json"]
    env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"),
               RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "jobs"))
    save(folder / (phase + ".argv.json"), command)
    print(case, phase, flush=True)
    with (folder / (phase + ".stderr")).open("wb") as log:
        start = time.perf_counter()
        proc = subprocess.run(command, env=env, stdout=subprocess.PIPE, stderr=log)
        elapsed = time.perf_counter() - start
    (folder / (phase + ".json")).write_bytes(proc.stdout)
    save(folder / (phase + ".process.json"), dict(exit=proc.returncode, seconds=elapsed))
    row = json.loads(proc.stdout)
    print(row.get("status"), str(row.get("message", ""))[:220], flush=True)
    return row


def execute(kit, work, case, static):
    root = project(kit, work, case == "counter")
    folder = work / case
    folder.mkdir()
    if case == "counter":
        save(folder / "budget.json", dict(work=5_000_000, expansions=1))
        args = ["--test", "demo.logic.CounterTiming", "--budget", "@" + str(folder / "budget.json")]
    else:
        last, burst = PARAMS[case]
        args = ["--test", "bench.burst.Sample", "--test-parameters",
                json.dumps(dict(last=last, burst=burst), separators=(",", ":"))]
        command(kit, work, root, case, "preview", "logic-preview", *args[1:])
    row = command(kit, work, root, case, "compile", "compile", *args)
    if row["status"] != "STATIC_OK":
        return
    with zipfile.ZipFile(row["blueprint"]) as archive:
        logic = json.loads(archive.read("manifest.json"))["metadata"]["logic"]
    save(folder / "logic.json", logic)
    print(logic.get("implementation"), logic.get("estimatedRequiredGt"), flush=True)
    if static or case == "counter":
        return
    native(kit, work, case, row)


def native(kit, work, case, row):
    command(kit, work, work / "register", case, "trial", "test", "--blueprint", row["blueprint"],
            "--spec-id", row["specId"], "--results", str(work / "trials"), "--offline")


def torch_intervals(trial, mount, blueprint):
    events = defaultdict(list)
    for e in trial["events"]:
        if e["kind"] == "state" and e.get("block") in ("minecraft:redstone_torch", "minecraft:redstone_wall_torch"):
            events[tuple(e["world"][axis] for axis in "xyz")].append(e)
    physical = read(Path(blueprint).parent / "ir/physical.json")
    origins = {tuple(cell["pos"][axis] + mount[axis] for axis in "xyz"): cell["sources"]["block"]
               for cell in physical["cells"] if "torch" in cell["block"]}
    gaps, maximum = [], 0
    for pos, states in sorted(events.items()):
        offs = []
        for i, event in enumerate(states):
            if event.get("after") != 0 or event["gt"] < 0:
                continue
            offs.append(event["gt"])
            maximum = max(maximum, sum(t >= event["gt"] - 60 for t in offs))
            if i + 1 == len(states):
                continue
            following = states[i+1]
            delay = following["gt"] - event["gt"]
            if len(offs) >= 8 and offs[-1] - offs[-8] <= 60 and delay >= 160 and following["after"]:
                site = origins[pos]
                gaps.append(dict(world=pos, offGt=offs[-8:], relitGt=following["gt"], gapGt=delay,
                                 path=site["path"], file=site["file"], line=site["line"]))
    return gaps, maximum


def inspect(work, case, static):
    folder = work / case
    row = read(folder / "compile.json")
    if row["status"] != "STATIC_OK":
        return dict(status=row["status"], message=row.get("message"))
    assert row["semanticRevision"] == REV
    logic = read(folder / "logic.json")
    result = dict(status=row["status"], designId=row["designId"], candidateId=row["candidateId"],
                  profileId=row["profileId"], cells=row["cells"], implementation=logic["implementation"])
    if case == "counter":
        budget = row["budget"]
        assert row["entry"] == "demo.logic.Counter" and budget["limits"]["expansions"] == 1
        assert logic["implementation"] == "parallelCopperToggle" and budget["counts"].get("EXPANSION", 0) <= 1
        result.update(expansions=budget["counts"].get("EXPANSION", 0), limit=1, rejected=logic.get("rejected"))
        return result
    last, toggles = PARAMS[case]
    preview = read(folder / "preview.json")
    assert preview["kind"] == "logic" and preview["verdict"] is None and preview["complete"]
    assert all(preview[key] == row[key] for key in ("designId", "profileId", "revision"))
    assert preview["testParameters"] == dict(last=last, burst=toggles)
    edge, = preview["edges"]
    assert edge["requestedGt"] == 160 and edge["inputs"]["d"] == edge["outputs"]["q"] == last
    assert preview["match"] == 3 and preview["mismatch"] == 0
    assert [(c["requestedGt"], c["ideal"]) for c in preview["checkpoints"]] == [(64, True), (192, last), (320, last)]
    result.update(specId=row["specId"], previewMatches=preview["match"], desired=last,
                  timing=logic.get("timingGt"), estimates=logic.get("estimatedRequiredGt"))
    if static:
        return result
    published = read(folder / "trial.json")
    report_path = Path(published["report"])
    report = read(report_path)
    obs = read(report_path.parent / "observations.json")
    assert report["complete"] and not report["measurementOnly"] and report["profileCheck"]["identical"]
    assert report["status"] == published["status"] and report["runId"] == published["runId"] == obs["runId"]
    assert all(report[key] == obs[key] == row[key] for key in ("designId", "profileId", "candidateId", "specId"))
    trial, = obs["trials"]
    assert trial["complete"] and all(x["status"] == "APPLIED" for x in trial["driveReadbacks"])
    samples = {s["gt"]: s for s in trial["samples"] if s["phase"] == "post"}
    assert set(samples) == set(range(-160, 321))
    for gt, sample in samples.items():
        d = not last if toggles and 0 <= gt < 64 and gt % 8 < 4 else last
        for port, value in [("d", d), ("clk", 160 <= gt < 200)]:
            assert all(sample[k][port] == 15 * value for k in ("drivers", "contacts", "values")), (case, gt, port)
    values = {gt: bool(samples[gt]["contacts"]["q"]) for gt in [64, 160, 192, 320]}
    assert not values[64] and not values[160]
    checks = [c for c in report["checks"] if "gt" in c]
    assert [c["gt"] for c in checks] == [64, 192, 320] and checks[0]["status"] == "PASS"
    assert all((c["status"] == "PASS") == (values[c["gt"]] == last) for c in checks[1:])
    gaps, maximum = torch_intervals(trial, obs["mounts"]["main"], row["blueprint"])
    result.update(status=report["status"], runId=report["runId"], inputSamples=len(samples),
                  maxTorchOffIn60Gt=maximum,
                  dataTransitions=[gt for gt in range(0, 321)
                                   if samples[gt]["contacts"]["d"] != samples[gt-1]["contacts"]["d"]],
                  clockRiseGt=160, clockFallGt=200, q=values, torchIntervals=gaps,
                  outputTransitions=[gt for gt in range(0, 321)
                                     if samples[gt]["contacts"]["q"] != samples[gt-1]["contacts"]["q"]],
                  diagnostics=[dict(code=x["code"], gt=x.get("firstViolationGt"), responsibility=x.get("responsibility"))
                               for x in report["diagnostics"]])
    return result


def compare(prior, current, case):
    rows = [read(folder / case / "compile.json") for folder in (prior, current)]
    assert all(rows[0][k] == rows[1][k] for k in ("revision", "designId", "profileId", "specId"))
    before, after = (read(Path(r["blueprint"]).parent / "ir/physical.json") for r in rows)
    assert before["ports"] == after["ports"]

    def cells(ir):
        return {(c["part"], *(c["pos"][axis] for axis in "xyz")): c for c in ir["cells"]}

    left, right = cells(before), cells(after)
    assert left.keys() == right.keys()
    changes = []
    for key in sorted(left):
        a, b = left[key], right[key]
        if a == b:
            continue
        assert a["block"] == "minecraft:repeater" and a["state"]["delay"] == "1"
        assert dict(a, state=dict(a["state"], delay="3")) == b
        changes.append(key)
    assert len(changes) == (0 if case == "counter" else 9)
    result = dict(cells=len(right), changedRepeaters=changes,
                  before=before["metadata"]["logic"].get("estimatedRequiredGt"),
                  after=after["metadata"]["logic"].get("estimatedRequiredGt"))
    if all((folder / case / "trial.json").is_file() for folder in (prior, current)):
        def inputs(folder):
            trial = read(folder / case / "trial.json")
            obs = read(Path(trial["report"]).parent / "observations.json")["trials"][0]
            return [(s["gt"], s["phase"], s["drivers"], s["contacts"]["d"], s["contacts"]["clk"])
                    for s in obs["samples"]]
        recorded = inputs(current)
        assert inputs(prior) == recorded
        result["sameInputSamples"] = len(recorded)
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("kit", type=Path)
    p.add_argument("work", type=Path)
    p.add_argument("--cases", choices=[*PARAMS, "counter"], nargs="+")
    phase = p.add_mutually_exclusive_group()
    phase.add_argument("--static", action="store_true")
    phase.add_argument("--run-built", action="store_true", help="Run the already compiled static candidates")
    phase.add_argument("--verify-only", action="store_true", help="Use recorded trials without starting a world")
    p.add_argument("--against", type=Path, help="Compare the 3rt build against the 1rt reference from the same source")
    p.add_argument("--reference", action="store_true", help="Check the two known incorrect output traces")
    args = p.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    if args.verify_only or args.run_built:
        config = read(work / "config.json")
        if args.run_built:
            assert Path(config["kit"]) == kit
            for case in config["cases"]:
                if case == "counter" or (work / case / "trial.json").exists():
                    continue
                row = read(work / case / "compile.json")
                if row["status"] == "STATIC_OK":
                    native(kit, work, case, row)
    else:
        work.mkdir(parents=True, exist_ok=False)
        config = dict(kit=str(kit), cases=args.cases or [*PARAMS, "counter"], static=args.static,
                      engine={k: os.environ.get(k) for k in
                              ("RSL_ENGINE_HOME", "RSL_DIRECT_ENGINE", "RSL_ENGINE_TIER1")})
        save(work / "config.json", config)
        for case in config["cases"]:
            execute(kit, work, case, args.static)
    static = config["static"] and not any((work / c / "trial.json").exists() for c in config["cases"])
    results = {case: inspect(work, case, static) for case in config["cases"]}
    save(work / ("static.json" if static else "summary.json"), results)
    if args.against:
        save(work / "comparison.json", {case: compare(args.against, work, case) for case in config["cases"]})
    assert len({r["designId"] for k, r in results.items() if k != "counter" and "designId" in r}) <= 1
    failed = []
    for case, result in results.items():
        print(case, result["status"], result.get("q", result.get("implementation")), flush=True)
        expected = "STATIC_OK" if case == "counter" or static else "PASS"
        if args.reference and not static and case in ("burst", "inverse"):
            expected = "FAIL"
            if result["status"] == "FAIL":
                assert result["q"][192] == result["q"][320] != result["desired"]
                assert any(g["offGt"][-1] < 160 < g["relitGt"] and g["gapGt"] == 160 for g in result["torchIntervals"])
                assert any(d == dict(code="OUTPUT_VALID", gt=192, responsibility="candidate") for d in result["diagnostics"])
        if result["status"] != expected:
            failed.append(case)
    if failed:
        raise AssertionError(failed)


if __name__ == "__main__":
    main()
