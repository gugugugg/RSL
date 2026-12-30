"""Run the H1 cold start and vanilla save/reopen on a separate project.

    python -X utf8 startup.py KIT WORK --work-budget 1000000000
    python -X utf8 startup.py KIT WORK --phase verify

Use a new WORK per kit. The stages compile, save, reopen and verify can also
be selected individually. Only save and reopen launch Minecraft. Both replay
their recorded reports before the next stage can use the result.
"""
import argparse
from pathlib import Path, PureWindowsPath
import shutil
import sys

sys.dont_write_bytecode = True
from word import Experiment, PROTOTYPE, require, save
from compare import at, blueprint, flag, load, location, observations, one, words

HERE = Path(__file__).resolve().parent
TARGET = "bench.word.Startup"
MARKER = "rsl/logic-save.json"
VALUE = 42330


def state(pc=0, acc=0, seen=False, row=0):
    return {"pc": pc, "acc": acc, "seen": seen,
            **{f"words[{i}]": row if i == 2 else 0 for i in range(4)}}


ZERO = state()
WRITTEN = state(2, VALUE, True, VALUE)
WINDOWS = {
    "save": [(0, ZERO), (2100, state(1, VALUE, True)), (4500, state(1, VALUE)),
             (6900, WRITTEN), (8500, WRITTEN)],
    "reopen": [(0, WRITTEN), (2100, state(2, VALUE, False, VALUE)), (4500, ZERO), (6100, ZERO)],
}


def read_bank(phase, installation, manifest, raw, trial, report):
    """Map the recorded bulb positions back to the declared bits, then follow every change."""
    logic = manifest["metadata"]["logic"]
    model = one(manifest["metadata"]["logicContracts"], instance="")
    kind = "installed" if phase == "save" else "reopened"
    names, keys, snapshots = {}, {}, {stage: {} for stage in (kind, "timelineStart", "timelineEnd")}
    storage = raw["logicTrace"]["storage"]
    require(len(model["registers"]) == 83 and len(storage) == 3 * 83, "incomplete snapshots")
    for register in model["registers"]:
        index = register["read"]
        name = model["gates"][index]["name"]
        physical = one(logic["registers"], old=index)
        require(register["initial"] is physical["initial"] is False, name)
        local = dict(zip("xyz", physical["storage"], strict=True))
        for stage, image in snapshots.items():
            bulb = one(storage, phase=stage, local=local)
            part = installation["parts"][bulb["part"]]
            world = {k: local[k] + part["offset"][k] for k in "xyz"}
            point = part["dimension"], *world.values()
            key = bulb["part"] + "/" + ",".join(str(i) for i in world.values())
            require(bulb["world"] == world and bulb["source"]["path"] == logic["instance"] + "." + name
                    and bulb["installedLit"] == "false" and type(bulb["observedLit"]) is bool
                    and "minecraft:waxed_copper_bulb" in bulb["block"]
                    and "lit=" + str(bulb["observedLit"]).lower() in bulb["block"], (name, stage, bulb))
            require(names.setdefault(point, name) == name and keys.setdefault(key, name) == name, key)
            image[name] = bulb["observedLit"]
    require(len(names) == len(keys) == len(set(names.values())) == 83, "register aliases")
    initial = snapshots[kind]
    require(initial == snapshots["timelineStart"], "storage changed before stimulation")
    proof = report["logicWorld"]
    require(proof["registerCount"] == 83 and proof["mode"] == phase
            and proof["installation"] == ("installed" if phase == "save" else "reused"), proof)
    for field, stage in (("initial", kind), ("final", "timelineEnd")):
        require(proof[field] == {k: snapshots[stage][v] for k, v in keys.items()}, stage)
    bits = initial.copy()
    changes = []
    for row in trial.bulbs:
        name = names[location(row)]
        require(flag(row["before"]) is bits[name] and flag(row["after"]) is not None, row)
        bits[name] = flag(row["after"])
        if flag(row["before"]) != flag(row["after"]):
            require(row["stage"] == "timeline", ("unexpected setup change", name))
            changes.append((at(row), name, bits[name]))
    require(bits == snapshots["timelineEnd"], "storage changes and final readback disagree")
    bits = initial.copy()
    cursor, checks = 0, []
    for gt, expected in WINDOWS[phase]:
        t = 2 * gt + 1
        while cursor < len(changes) and changes[cursor][0] <= t:
            _, name, value = changes[cursor]
            bits[name] = value
            cursor += 1
        outputs = words(trial.bits(model["outputs"], t))
        require(words(bits) == expected, (phase, gt, words(bits), expected))
        require(outputs == dict(cursor=expected["pc"], result=expected["acc"], ack=expected["seen"]),
                (phase, gt, outputs))
        checks.append(dict(gt=gt, state=words(bits), outputs=outputs))
    require(cursor == len(changes), "unaccounted storage changes")
    return dict(registers=83, snapshots={k: words(v) for k, v in snapshots.items()},
                checkpoints=checks, changedBits=len({row[1] for row in changes}), transitions=len(changes))


def verified(directory, invocation, phase, built):
    report = load(directory / "report.json")
    replay = load(invocation / "rejudge.json")
    result = load(invocation / "native.json")
    scenario = load(directory / "scenario.json")
    installation = load(directory / "installation.json")
    manifest = blueprint(directory / "candidate.rsbp")
    _, raw, trials = observations(directory, installation, "clk")
    for key in ("runId", "candidateId", "specId", "profileId", "designId", "planId", "semanticRevision"):
        require(report[key] == replay[key] == raw[key], key)
    for key in ("candidateId", "designId", "profileId", "rootJobId"):
        require(built[key] == result[key] == report[key], key)
    require(report["complete"] and result["status"] == report["status"] == replay["status"] == "PASS"
            and report["logicWorld"] == replay["logicWorld"] and len(trials) == 1, "native or replay failed")
    require(scenario["conditions"]["logicWorld"] == phase and scenario["specId"] == report["specId"]
            == result["specId"], "frozen trial mismatch")
    trial = trials[0]
    duration = WINDOWS[phase][-1][0]
    require(trial.info["complete"] and trial.info["duration"] == duration and trial.info["warmup"] == 1200
            and not trial.gaps, trial.info)
    saved = phase == "save"
    for scope in ("PUBLIC", "ACCEPTANCE"):
        check = one(report["obligations"], operation="timing", scope=scope, path="")
        require(check["status"] == check["initialState"]["status"] == "PASS" and
                check["initialState"]["coldStart"] == ("PASS" if saved else "NOT_RUN"), scope)
        require(check["coverage"]["triggerCount"] == (3 if saved else 2), "clock count")
    require(all(d["stage"] == "timeline" and d["gt"] >= (100 if saved else 1300)
                for d in trial.drives.values()), "stimulated before first observation")
    for t in range(-2400, 2 * duration + 2):
        actual = flag(trial.level("reset", t))
        require(actual is (not saved and t >= 4401), ("reset", t, actual))
        if t < 2601:
            require(flag(trial.level("clk", t)) is False, ("early clock", t))
    detail = read_bank(phase, installation, manifest, raw, trial, report)
    return dict(**detail, runId=report["runId"], candidateId=report["candidateId"], specId=report["specId"],
                native=report["status"], rejudge=replay["status"], sourceRunId=report["logicWorld"]["sourceRunId"],
                warmupGt=trial.info["warmup"], durationGt=duration, assertions=report["assertions"],
                startNativeTime=trial.info["nativeT0"] - trial.info["warmup"],
                endNativeTime=trial.info["nativeT0"] + duration)


class Startup(Experiment):
    name = "startup"

    def __init__(self, args):
        super().__init__(args)
        test = self.project / "src/startup.rsl"
        if self.phase != "verify" and not test.exists():
            shutil.copyfile(HERE / "startup.rsl", test)
        require(test.read_bytes() == (HERE / "startup.rsl").read_bytes(), "different startup test")
        require((self.project / "src/WordStep.rsl").read_bytes() ==
                (PROTOTYPE / "logic/src/WordStep.rsl").read_bytes(), "different WordStep source")

    def stage(self, phase):
        base = self.work / phase
        number = max((int(p.name) for p in base.glob("[0-9]*") if p.name.isdigit()), default=0) + 1
        self.folder = base / f"{number:04}"
        self.folder.mkdir(parents=True)

    def compile(self):
        self.stage("compile")
        options = ["compile", "--test", TARGET + "Write"]
        if self.budget is not None:
            save(self.folder / "budget.json", {"work": self.budget})
            options.extend(["--budget", "@" + str(self.folder / "budget.json")])
        built = self.cli("compile", options)
        require(built["status"] == "STATIC_OK", built["status"])
        self.records[self.name] = {}
        self.remember("compile", candidateId=built["candidateId"], specId=built["specId"])

    def world(self, recorded):
        # Absolute source paths in a historical sidecar belong to the producing machine.
        path = PureWindowsPath(recorded)
        require(path.name == "world" and path.parent.parent.name == ".engine"
                and path.parent.name.startswith("process-"), "unexpected world path")
        folder = (self.work / "trials/.engine" / path.parent.name / "world").resolve()
        require(folder.parent.parent == self.work / "trials/.engine" and (folder / "level.dat").is_file(),
                "expected this experiment's dedicated world")
        return folder

    def source(self):
        saved = self.records[self.name]["save"]
        handoff = load(self.work / saved["directory"] / "logic-world.json")
        folder = self.world(handoff["directory"])
        marker = load(folder / MARKER)
        require(marker == handoff["saved"] and marker["runId"] == saved["runId"]
                and marker["candidateId"] == saved["candidateId"], "invalid handoff")
        return folder

    def run_stage(self, phase):
        self.stage(phase)
        built = load(self.selected(self.name, "compile") / "compile.json")
        spec = built["specId"]
        if phase == "reopen":
            source = self.source()
            save(self.folder / "path.json", {"folder": str(source)})
            frozen = self.cli("freeze", ["freeze", TARGET + "Read", "--blueprint", built["blueprint"],
                              "--revision", built["revision"], "--test-parameters", "@" + str(self.folder / "path.json")])
            require(frozen["retestAvailable"] and not frozen["missing"] and frozen["specId"] != spec
                    and frozen["bindings"][0]["candidateId"] == built["candidateId"], "bad reopen binding")
            baseline = frozen["members"][0]["scenario"]["dependencies"]["worldBaseline"]
            require(MARKER in baseline["files"] and "level.dat" in baseline["files"], "incomplete baseline")
            spec = frozen["specId"]
        result = self.cli("native", ["test", "--blueprint", built["blueprint"], "--spec-id", spec,
                          "--root-job-id", built["rootJobId"], "--results", str(self.work / "trials"),
                          "--offline"], split=True)
        require(result["status"] == "PASS" and result["specId"] == spec, result.get("report", result["status"]))
        directory = Path(result["report"]).resolve().parent
        self.cli("rejudge", ["test", "--blueprint", str(directory / "candidate.rsbp"),
                             "--report", str(directory / "report.json")])
        detail = verified(directory, self.folder, phase, built)
        save(self.folder / "observed.json", detail)
        if phase == "save":
            self.records[self.name].pop("reopen", None)
        self.remember(phase, directory=directory.relative_to(self.work).as_posix(), runId=result["runId"],
                      candidateId=built["candidateId"], specId=spec)
        print(phase, detail["runId"], detail["snapshots"], flush=True)

    def check_pair(self):
        built = load(self.selected(self.name, "compile") / "compile.json")
        results = {}
        for phase in ("save", "reopen"):
            invocation = self.selected(self.name, phase)
            directory = self.work / self.records[self.name][phase]["directory"]
            if self.phase == "verify" or "startNativeTime" not in load(invocation / "observed.json"):
                results[phase] = verified(directory, invocation, phase, built)
            else:
                results[phase] = load(invocation / "observed.json")
        first, second = results["save"], results["reopen"]
        require(first["runId"] == second["sourceRunId"] != second["runId"]
                and first["specId"] != second["specId"] and first["candidateId"] == second["candidateId"]
                and first["snapshots"]["timelineEnd"] == second["snapshots"]["reopened"] == WRITTEN,
                "unrelated runs")
        copied = load(directory / "world.json")
        source = self.source()
        duplicate = self.world(copied["directory"])
        marker = load(source / MARKER)
        baseline = load(directory / "scenario.json")["dependencies"]["worldBaseline"]
        require(copied["kind"] == "copy" and self.world(copied["source"]) == source and duplicate != source
                and copied["worldRevision"] == baseline["revision"] and load(duplicate / MARKER) == marker
                and marker["nativeTime"] == first["endNativeTime"] <= second["startNativeTime"],
                "missing independent world copy")
        parts = load(directory / "installation.json")["parts"]
        expected = {(part["dimension"], x, z) for part in parts.values()
                    for x in range(part["min"]["x"] // 16, part["max"]["x"] // 16 + 1)
                    for z in range(part["min"]["z"] // 16, part["max"]["z"] // 16 + 1)}
        observed = {(row["dimension"], row["x"], row["z"]) for row in copied["sourceChunks"]
                    if not {"region", "block_states", "sections"}.intersection(row["absentRecords"])}
        require(expected <= observed, ("missing serialized machine chunks", expected - observed))
        results["worldRevision"] = copied["worldRevision"]
        results["serializedMachineChunks"] = len(expected)
        results["frozenWorldFiles"] = len(baseline["files"])
        results["savedHighBits"] = sum(marker["storage"].values())
        if self.phase == "verify":
            self.stage("verify")
            save(self.folder / "observed.json", results)
        else:
            save(self.work / "observed.json", results)
        print("83 bits verified through cold start, write, reload, first edge and reset", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--phase", choices=("all", "compile", "save", "reopen", "verify"), default="all")
    parser.add_argument("--work-budget", type=int)
    options = parser.parse_args()
    run = Startup(options)
    if run.phase in ("all", "compile"):
        run.compile()
    for mode in ("save", "reopen"):
        if run.phase in ("all", mode):
            run.run_stage(mode)
    if run.phase in ("all", "reopen", "verify"):
        run.check_pair()
