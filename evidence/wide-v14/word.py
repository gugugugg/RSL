"""Run H1 and V1 with an unpacked RSL kit. Only run/all starts Minecraft.

    python -X utf8 word.py KIT WORK --phase preview
    python -X utf8 word.py KIT WORK --case base --phase compile --work-budget 1000000000
    python -X utf8 word.py KIT WORK --case base --phase run
    python -X utf8 word.py KIT WORK --case bad fixed image updated full late --work-budget 1000000000
    python -X utf8 word.py KIT WORK --phase verify

Keep one WORK per kit. A compile includes its own preview. A run reuses the
selected compile and always obtains a new trial. Verify reads that trial only.
The full and late receiver cases are native-only. Each attempt has its own
directory. WORK/results.json points to the latest completed stages.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

PROTOTYPE = Path(__file__).resolve().parents[1] / "prototype-v14"
sys.path.insert(0, str(PROTOTYPE))
sys.dont_write_bytecode = True
from compare import compare, load, one
from preview import replace_once, save
from worlds import receiver

WORD = "bench.word.Issue"
DELAY = "bench.delay.Boundary"
CASES = ("base", "bad", "fixed", "image", "updated", "full", "late")
EXPECTED_FAILURES = {"bad", "image", "late"}
FROZEN = {"bad", "fixed"}
RECEIVERS = {"full", "late"}
# These pairs must freeze distinct specifications. The flag compares the hardware identities.
NEW_SPECS = {"image": {"base": False}, "updated": {"base": False, "image": True}, "late": {"full": True}}


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def subset(data, *keys):
    return {key: data[key] for key in keys}


def variant(text, name):
    if name == "bad":
        return replace_once(text, " & !seen", "")
    if name in ("image", "updated"):
        text = replace_once(text, "[0, 1, 3, 2]", "[3, 1, 0, 2]")
    if name == "updated":
        text = replace_once(text, ", 2, 2, 13]", ", 28, 28, 13]")
    return text


def inspect_preview(name, p):
    require(p["kind"] == "logic" and p["verdict"] is None and p["complete"], "incomplete preview")
    require(p["test"] == WORD and p["semanticRevision"] == "rsl-1.0-draft.4", "test binding")
    require(all(p["metrics"][k] == 0 for k in ("simulationTicks", "nativeTrials", "candidates")),
            "preview consumed physical work")
    trial = one(p["trialSummary"])
    require((trial["warmupGt"], trial["durationGt"], trial["edges"]) == (1200, 24000, 10), trial)
    require(p["unreached"] == p["unresolved"] == 0 and len(p["checkpoints"]) == 31, "coverage")
    image = [int(x["value"]) for x in p["parameters"]["image"]]
    require(image == ([3, 1, 0, 2] if name in ("image", "updated") else [0, 1, 3, 2]), image)
    require(int(p["parameters"]["width"]["value"]) == 16, "wrong word width")
    rows = p["checkpoints"]
    require(len(p["edges"]) == 10, "missing edge")
    for i, edge in enumerate(p["edges"]):
        require((edge["edgeIndex"], edge["requestedGt"], edge["phase"]) == (i, 2400*i, "post"), edge)
        for j, port in enumerate(("cursor", "result", "ack")):
            check = rows[3*i+j]
            require((check["edgeIndex"], check["requestedGt"], check["phase"], check["object"],
                     check["ideal"]) == (i, i*2400+800, "post", "dut."+port, edge["outputs"][port]), check)
    end = rows[-1]
    require((end["requestedGt"], end["phase"], end["object"], end["expected"]) ==
            (24000, "post", "dut.result", 13), end)
    fields = ("edgeIndex", "requestedGt", "object", "expected", "ideal")
    differences = [subset(r, *fields) for r in rows if r["status"] == "mismatch"]
    require(len(differences) == p["mismatch"] == 31-p["match"], "preview count mismatch")
    require((subset(p["firstMismatch"], *fields) if p["firstMismatch"] else None) ==
            (differences[0] if differences else None), "first mismatch")
    if name == "bad":
        require(differences and differences[0] == dict(edgeIndex=2, requestedGt=5600,
                object="dut.cursor", expected=1, ideal=2), differences)
    elif name == "image":
        require(differences == [dict(edgeIndex=i, requestedGt=i*2400+800,
                object="dut.result", expected=2, ideal=28) for i in (7, 8)], differences)
    else:
        require(not differences, differences)
    if name in ("image", "updated"):
        require([p["edges"][i]["outputs"]["result"] for i in (7, 8, 9)] == [28, 28, 13], "image")
    return dict(**subset(p, "revision", "profileId", "designId", "modelId", "match", "mismatch",
                         "compilerBuild", "rootJobId", "attempt"), image=image,
                differences=differences, final=end["ideal"])


def storage_rows(trial):
    """Only carry a previous reading forward when no bulb changed before the next edge."""
    initial = trial["initial"]["storage"]
    pins = {"pc", "seen", "acc", *(f"words[{i}]" for i in range(4))}
    require(initial.get("matches") and initial["bits"] == 83 and set(initial["timelineStart"]) == pins,
            f"missing or inconsistent storage snapshots: {initial}")
    old = initial["timelineStart"]
    rows = []
    for e in trial["edges"]:
        s = e["storage"]
        require(all(c["seq"] > e["edge"]["seq"] for c in s["changes"]),
                f"storage changed between a valid sample and edge {e['edgeIndex']}")
        new = s["fromRecordedTransitions"]
        require(s["sameAtValidFrom"] and set(new) == pins, f"storage disagrees at edge {e['edgeIndex']}")
        require(e["observed"] == dict(cursor=new["pc"], result=new["acc"], ack=new["seen"]), e)
        expected = {r["port"]: r["expected"] for r in trial["checks"] if r["gt"] == e["validFrom"]["gt"]}
        require(set(expected) == set(e["observed"]), f"missing RSL expectations at edge {e['edgeIndex']}")
        rows.append(dict(**subset(e, "edgeIndex", "edge", "validFrom", "requestedInputs", "receivedInputs",
                                  "ideal", "candidateOnReceived", "frozenOnReceived", "observed"),
                         expected=expected, beforeEdge=old, atValidFrom=new,
                         bulbEventSeq=[c["seq"] for c in s["changes"]]))
        old = new
    return rows


def verify_word(name, folder, directory, preview):
    inspect_preview(name, preview)
    c = compare(preview, directory)
    save(folder / "comparison.json", c)
    require(c["binding"]["status"] == "verified" and "evidenceGap" not in c["classification"],
            (c["binding"], c["gaps"], [t["gaps"] for t in c["trials"]]))
    n = c["counts"]
    require(n["edges"] == n["candidateEdgesCompared"] == 10 and n["checks"] == 31, n)
    require(n["logicMismatches"] == n["nativeMismatches"] == preview["mismatch"], n)
    require(not any(n[k] for k in ("driveDifferences", "edgeInputDifferences", "valueDifferences",
            "candidateOutputDifferences", "unresolved", "inputWindowViolations", "candidateFindings")), n)
    trial = one(c["trials"])
    require(trial["timing"]["candidateStatus"] == "PASS", trial["timing"])
    require(trial["timing"]["frozenStatus"] == ("FAIL" if name == "bad" else "PASS"), trial["timing"])
    rows = storage_rows(trial)
    if name == "bad":
        require(c["firstFrozenFinding"]["firstViolationGt"] == 5600, c["firstFrozenFinding"])
        require(rows[2]["frozenOnReceived"]["cursor"] == 1 and rows[2]["observed"]["cursor"] == 2, rows[2])
    else:
        require(not n["frozenFindings"] and all(e["frozenMatches"] for e in trial["edges"]), n)
        require(rows[5]["beforeEdge"]["words[2]"] == 0 and rows[5]["atValidFrom"]["words[2]"] == 13
                and rows[9]["beforeEdge"]["words[2]"] == trial["checks"][-1]["observed"] == 13,
                "write, readback or final hold differs")
    return dict(**subset(c, "binding", "counts", "firstNativeMismatch", "firstFrozenFinding"),
                initial=trial["initial"], edges=rows, final=trial["checks"][-1])


def verify_receiver(name, directory, report):
    data = receiver(directory, report)
    require(data["requiredGt"] == 320 and data["availableGt"] == 320-int(name == "late"), data)
    require(len(data["outputs"]) == 2 and all(r["status"] == "PASS" for r in data["outputs"]), data)
    raw = load(directory / "observations.json")
    for key in ("runId", "candidateId", "designId", "specId", "profileId", "planId"):
        require(raw[key] == report[key], f"receiver trace mismatch: {key}")
    trial = one(raw["trials"])
    edge = one(trial["events"], seq=data["edge"]["seq"])
    require(edge["port"] == "take.beat" and edge["gt"] == data["edge"]["gt"] and
            edge["before"] == 0 < edge["after"] and edge["beforeValues"]["take.x"] > 0, edge)
    for output in data["outputs"]:
        point = one(trial["samples"], gt=output["gt"], phase=output["phase"])
        output["sampledResult"] = point["values"]["result"]
        require(output["sampledResult"] == point["contacts"]["result"], point)
    require([r["sampledResult"] > 0 for r in data["outputs"]] == [False, True], data)
    findings = [d for d in report.get("diagnostics", []) if d.get("code") == "SETUP"]
    if name == "late":
        require(any(d.get("port") == "take.x" and d.get("responsibility") == "candidate" for d in findings),
                "missing receiver SETUP failure")
    else:
        require(not findings, findings)
    return dict(**data, setupFindings=findings)


class Experiment:
    def __init__(self, args):
        self.kit, self.work = args.kit.resolve(), args.work.resolve()
        self.exe = self.kit / ("rsl.bat" if os.name == "nt" else "rsl")
        self.project = self.work / "project"
        self.index = self.work / "results.json"
        self.records = load(self.index) if self.index.exists() else {}
        self.budget = args.work_budget
        self.phase = args.phase
        if args.phase == "verify":
            return
        require(self.exe.is_file() and any((self.kit / "tools/lib").glob("rsl-tools-*.jar")),
                f"provide an unpacked RSL distribution: {self.kit}")
        origin = self.kit / "examples/logic-lab"
        if not origin.is_dir():
            origin = PROTOTYPE / "logic"
        metadata = self.work / "input.json"
        identity = dict(kit=str(self.kit), source=str(origin))
        if not metadata.exists():
            self.project.mkdir(parents=True)
            for f in ("rsl.lock", "rsl.toml"):
                shutil.copyfile(origin / f, self.project / f)
            for d in ("src", "profiles"):
                shutil.copytree(origin / d, self.project / d)
            save(metadata, identity)
        require(load(metadata) == identity, "select a separate work directory for this kit")
        self.file = self.project / "src/WordStep.rsl"
        self.original = (origin / "src/WordStep.rsl").read_bytes().decode("utf-8")

    def remember(self, stage, **data):
        data["folder"] = self.folder.relative_to(self.work).as_posix()
        record = self.records.setdefault(self.name, {})
        if stage == "compile":
            record.pop("run", None)
        if stage in ("compile", "run"):
            record.pop("verify", None)
        record[stage] = data
        save(self.index, self.records)

    def selected(self, name, stage):
        row = self.records.get(name, {}).get(stage)
        require(row, f"first run --case {name} --phase {stage}")
        return self.work / row["folder"]

    def cli(self, label, args, *, split=False):
        cmd = [str(self.exe), *args, "--project", str(self.project), "--json"]
        env = os.environ.copy()
        if split:
            env["RSL_LOGIC_TRACE"] = "split"
        request = dict(argv=cmd, cwd=str(Path.cwd()), trace=env.get("RSL_LOGIC_TRACE"))
        path = self.folder / (label + "-command.json")
        save(path, request)
        print(self.folder, label, flush=True)
        start = time.perf_counter()
        raw = self.folder / (label + ".json")
        with raw.open("wb") as out, raw.with_suffix(".stderr").open("wb") as err:
            proc = subprocess.run(cmd, stdout=out, stderr=err, env=env)
        request.update(exitCode=proc.returncode, seconds=time.perf_counter()-start)
        save(path, request)
        try:
            value = load(raw)
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"{label} returned no usable JSON (exit {proc.returncode}), "
                               f"see {raw} and {raw.with_suffix('.stderr')}") from exc
        if proc.returncode and not (label == "native" and value.get("status") == "FAIL" and proc.returncode == 1):
            raise RuntimeError(f"{raw}: {value.get('status')} {value.get('message', '')}")
        return value

    def build(self):
        name = self.name
        word = name not in RECEIVERS
        frozen = name in FROZEN and self.phase != "preview"
        base = load(self.selected("base", "compile") / "compile.json") if frozen else None
        args = []
        if base:
            args = ["--root-job-id", base["rootJobId"]]
        elif self.budget is not None:
            save(self.folder / "budget.json", {"work": self.budget})
            args = ["--budget", "@"+str(self.folder / "budget.json")]
        if word:
            p = self.cli("preview", ["logic-preview", WORD, *args])
            summary = inspect_preview(name, p)
            self.remember("preview", **summary)
            print(name, "logic", p["match"], "matches,", p["mismatch"], "mismatches", flush=True)
            if self.phase == "preview":
                return
            args = ["--root-job-id", p["rootJobId"], "--profile-id", p["profileId"]]
            if base:
                args += ["--spec-id", base["specId"], "--incremental-from", base["blueprint"]]
            else:
                args += ["--test", WORD, "--revision", p["revision"]]
        else:
            args += ["--test", DELAY]
            if name == "late":
                save(self.folder / "late.json", {"late": True})
                args += ["--test-parameters", "@"+str(self.folder / "late.json")]
        built = self.cli("compile", ["compile", *args])
        require(built["status"] == "STATIC_OK", built.get("message", built["status"]))
        if word:
            for k in ("designId", "revision", "profileId", "parameters", "semanticRevision", "rootJobId"):
                require(built[k] == p[k], f"preview vs compile: {k}")
            if base:
                require(built["specId"] == base["specId"] and built["rootJobId"] == base["rootJobId"],
                        "original specification was not reused")
                require((built["designId"] == base["designId"]) == (name == "fixed"), "repair identity")
        for earlier, same_design in NEW_SPECS.get(name, {}).items():
            other = self.records.get(earlier, {}).get("compile")
            if other:
                require((built["designId"] == other["designId"]) == same_design and
                        built["specId"] != other["specId"], f"design or specification: {earlier} vs {name}")
        details = subset(built, "blueprint", "cells", "candidateId", "revision", "specId", "designId",
                         "profileId", "compilerBuild", "rootJobId", "attempt")
        self.remember("compile", **details, specRevision=base["revision"] if base else built["revision"])
        print(name, built["cells"], "cells", built["specId"], flush=True)

    def run(self):
        compiled = self.selected(self.name, "compile")
        b = load(compiled / "compile.json")
        data = self.cli("native", ["test", "--blueprint", b["blueprint"], "--spec-id", b["specId"],
                        "--root-job-id", b["rootJobId"], "--results", str(self.work / "trials"), "--offline"],
                        split=self.name not in RECEIVERS)
        require(data.get("report"), data.get("message", "missing native report"))
        record = subset(data, "runId", "status", "candidateId", "specId", "report", "advancedGt")
        self.remember("run", **record, directory=Path(data["report"]).parent.relative_to(self.work).as_posix(),
                      compile=self.records[self.name]["compile"])
        print(self.name, data["status"], data["runId"], flush=True)

    def verify(self):
        invocation = self.selected(self.name, "run")
        run = self.records[self.name]["run"]
        compiled = self.work / run["compile"]["folder"]
        b = load(compiled / "compile.json")
        result = load(invocation / "native.json")
        directory = self.work / run["directory"]
        report = load(directory / "report.json")
        require(report["complete"] and result["runId"] == report["runId"] == run["runId"], "trial identity")
        for key in ("designId", "candidateId", "specId", "profileId", "semanticRevision", "rootJobId"):
            require(result[key] == report[key] == b[key], f"native vs compile: {key}")
        require(report["candidateRevision"] == b["revision"] and
                report["specRevision"] == run["compile"]["specRevision"], "revision mismatch")
        if self.name in RECEIVERS:
            evidence = verify_receiver(self.name, directory, report)
        else:
            evidence = verify_word(self.name, self.folder, directory, load(compiled / "preview.json"))
        save(self.folder / "observed.json", evidence)
        expected = "FAIL" if self.name in EXPECTED_FAILURES else "PASS"
        require(result["status"] == report["status"] == expected, f"expected {expected}, got {report['status']}")
        summary = {k: evidence[k] for k in ("counts", "firstNativeMismatch", "final", "availableGt",
                                            "requiredGt") if k in evidence}
        self.remember("verify", runId=report["runId"], status=report["status"], **summary)
        print(self.name, "verified", report["status"], self.folder / "observed.json", flush=True)

    def execute(self, name):
        if name in RECEIVERS and self.phase == "preview":
            print(name, "native-only receiver")
            return
        self.name = name
        root = self.work / name
        latest = max((int(p.name) for p in root.glob("[0-9]*") if p.name.isdigit()), default=0)
        self.folder = root / f"{latest+1:04}"
        self.folder.mkdir(parents=True)
        previous = self.file.read_bytes() if self.phase != "verify" else None
        try:
            if self.phase in ("all", "compile", "preview"):
                self.file.write_bytes(variant(self.original, name).encode("utf-8"))
                shutil.copytree(self.project / "src", self.folder / "src")
                self.build()
            if self.phase == "run":
                source = self.selected(name, "compile") / "src/WordStep.rsl"
                self.file.write_bytes(source.read_bytes())
            if self.phase in ("all", "run"):
                self.run()
            if self.phase in ("all", "run", "verify"):
                self.verify()
        except Exception as exc:
            save(self.folder / "failure.json", {"phase": self.phase, "error": str(exc)})
            raise
        finally:
            if previous is not None:
                self.file.write_bytes(previous)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--case", nargs="+", choices=(*CASES, "all"), default=["all"])
    parser.add_argument("--phase", choices=("preview", "compile", "run", "verify", "all"), default="all")
    parser.add_argument("--work-budget", type=int, help="work units for each new root job")
    args = parser.parse_args()
    operation = Experiment(args)
    for name in CASES:
        if "all" in args.case or name in args.case:
            operation.execute(name)


if __name__ == "__main__":
    main()
