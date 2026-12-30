"""H2. Reuse the prototype projects and a fresh work directory for each kit.

    python -X utf8 variants.py KIT WORK --phase preview
    python -X utf8 variants.py KIT WORK --phase reject
    python -X utf8 variants.py KIT WORK --phase compile --case swap reverse rom bank --work-budget 1000000000
    python -X utf8 variants.py KIT WORK --phase run --case swap reverse rom bank
    python -X utf8 variants.py KIT WORK --phase verify --case swap reverse rom bank

Only run starts Minecraft. Compile includes preview. Verify reads existing trials.
"""
import argparse
import gzip
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
PROTOTYPE = HERE.parent / "prototype-v14"
sys.dont_write_bytecode = True
sys.path.insert(0, str(PROTOTYPE))
from compare import assertion, load, observations, one, same, words
from preview import replace_once, save


SWAPS = ("swap", "reverse")
SWAP_EXPECTED = {"left": [True, False, True, False, True], "right": [False, True, False, True, False]}
# Test, entry component, rising edges, independently expected observations per port.
CASES = {
    **{name: ("bench.swap.Swap", "Exchange", 4, SWAP_EXPECTED) for name in SWAPS},
    "rom": ("bench.words.ReadTable", "Lookup", 0, {"selected": [7, 13, 9, 4], "mirror": [11, 11]}),
    "deep": ("bench.words.FiveRows", "Palette", 0, {"selected": [100, 41, 67], "mirror": [3]}),
    "fresh": ("bench.colour.ReadColours", "Palette", 0, {
        "tone": [12, 29, 3, 16, 25, 6, 21, 21], "alternate": [12, 29, 3, 16, 25, 6, 29, 29]}),
    "bank": ("bench.bank.ReadWrite", "Bank", 9, {"captured": [0, 7, 9, 11, 13, 5, 13, 0, 0, 0]}),
    "narrow": ("bench.words.Narrow", "Bank", 2, {"captured": [7, 9], "last": [13, 0]}),
}


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def fields(value, *keys):
    return {k: value[k] for k in keys}


def source(name):
    if name in SWAPS:
        text = (HERE / "variants/Exchange.rsl").read_text("utf-8")
        if name == "reverse":
            cells = [line for line in text.splitlines() if "place Cell(" in line]
            require(len(cells) == 2, cells)
            text = replace_once(text, "\n".join(cells), "\n".join(reversed(cells)))
        return "Exchange.rsl", text
    if name == "fresh":
        return "Palette.rsl", (HERE / "variants/Palette.rsl").read_text("utf-8")
    if name == "bank":
        return "Bank.rsl", (PROTOTYPE / "logic/src/Bank.rsl").read_text("utf-8")
    text = (PROTOTYPE / "words/src/Tables.rsl").read_text("utf-8")
    if name in ("rom", "deep"):
        # Let the physical decoder and its wiring settle between address changes.
        before, after = text.split("testbench Capture")
        text = before.replace("wait 100gt", "wait 480gt") + "testbench Capture" + after
        if name == "deep":
            text = text.replace("Lookup", "Palette")
    elif name == "narrow":
        text = replace_once(text, "expect dut.last.value == 0\n", "expect dut.last.value == 0\n        wait 1600gt\n")
    return "Tables.rsl", text


def negative_cases():
    # Each negative project starts from the same unmodified, valid Tables.rsl.
    _, text = source("original")
    cross = replace_once(text, "input clk: Clock", "input clk: Clock\n    input aux: Clock")
    cross = replace_once(cross, "for k in 0..<3", "for k in 0..<2")
    cross = replace_once(cross, "captured = q", "on rising(aux) {\n            rows[2] = rows[2]\n        }\n        captured = q")
    yield "cross", "Capture", cross, "MULTI_DRIVER", "rows[2] = rows[2]"
    for label, old, new, code in (
        ("double", "rows[k] = reset", "rows[0] = reset", "MULTI_DRIVER"),
        ("dynamic", "rows[k] = reset", "rows[addr] = reset", "PHASE"),
        ("width", "rows, addr, 6", "rows, addr, Bits<3>(6)", "LOGIC_WIDTH"),
        ("initial", "3> = [7, 11, 13]", "3> = [7, 16, 13]", "WORD_INIT"),
        ("index", "last = rows[2]", "last = rows[3]", "LOGIC_INDEX"),
        ("narrowId", "Bits<2>, 3> = [0, 1, 2]", "Bits<1>, 3> = [0, 1, 2]", "VALUE_RANGE"),
    ):
        test = "Narrow" if label == "narrowId" else "Capture"
        yield label, test, replace_once(text, old, new), code, new
    old = "selected = readWord(image, addr, other)"
    loop = "selected = readWord(image, selected[0..<2], other)"
    yield "loop", "ReadTable", replace_once(text, old, loop), "COMBINATIONAL_LOOP", loop
    bad = old.replace("= ", "= true ? ") + " : image[depth + 1]"
    yield "deadIndex", "ReadTable", replace_once(text, old, bad), "LOGIC_INDEX", bad
    params = replace_once(text, "Capture for Bank()", "Capture(width: PositiveInt = 4) for Bank(width)")
    bad = "q = true ? readWord(rows, addr, 6) : readWord(rows, addr, 17)"
    yield "deadWidth", "Capture", replace_once(params, "q = readWord(rows, addr, 6)", bad), "VALUE_RANGE", bad


def project(kit, folder, test, entry, filename, text):
    root = folder / "project"
    (root / "src").mkdir(parents=True)
    (root / "profiles").mkdir()
    template = PROTOTYPE / "words"
    module = test.rsplit(".", 1)[0]
    config = (template / "rsl.toml").read_text("utf-8")
    config = replace_once(config, "bench.words.Bank", module + "." + entry)
    config = replace_once(config, 'name = "bench.words"', f'name = "{module}"')
    (root / "rsl.toml").write_bytes(config.encode())
    (root / "src" / filename).write_bytes(text.encode())
    shutil.copyfile(template / "rsl.lock", root / "rsl.lock")
    profile = "profiles/lab-fabric.json"
    shutil.copyfile(kit / "examples/twin" / profile, root / profile)
    return root


def check_outputs(name, outputs):
    expected = CASES[name][3]
    require(outputs == expected and all(same(a, b) for key in outputs
                                        for a, b in zip(outputs[key], expected[key])), (name, outputs, expected))


def preview_summary(name, p):
    require(p.get("kind") == "logic" and p["complete"] and p["verdict"] is None, p.get("message", name))
    require(p["test"] == CASES[name][0] and p["semanticRevision"] == "rsl-1.0-draft.4", name)
    require(all(p["metrics"][key] == 0 for key in ("simulationTicks", "nativeTrials", "candidates")), p["metrics"])
    require(p["mismatch"] == p["unresolved"] == p["unreached"] == 0 and
            p["match"] == len(p["checkpoints"]), p.get("firstMismatch"))
    outputs = {}
    for r in p["checkpoints"]:
        require(r["status"] == "match" and same(r["expected"], r["ideal"]), r)
        outputs.setdefault(r["object"].removeprefix("dut."), []).append(r["ideal"])
    check_outputs(name, outputs)
    require(len(p["edges"]) == CASES[name][2], (name, len(p["edges"])))
    return dict(**fields(p, "match", "designId", "revision", "compilerBuild", "rootJobId"),
                edges=len(p["edges"]), outputs=outputs, nativeTrials=p["metrics"]["nativeTrials"])


def exchange_layout(name, b):
    ir = load(Path(b["blueprint"]).parent / "ir/physical.json")
    order = [r["path"] for r in ir["instances"] if r["path"] in ("west", "east")]
    require(order == (["east", "west"] if name == "reverse" else ["west", "east"]), order)
    metadata = ir["metadata"]
    initial = {}
    for cell in metadata["logicContracts"]:
        side = cell["instance"]
        reg = one(cell["registers"])
        initial[side] = reg["initial"]
        require(cell["clock"] == side + ".beat" and cell["outputs"] == [side + ".held"] and
                cell["gates"][reg["next"]]["name"] == side + ".peer", side)
    require(initial == {"west": True, "east": False}, initial)
    layout = metadata["layout"]
    require(layout["exposed"] == {"beat": "pulse.pin", "left": "west.held", "right": "east.held"}, layout["exposed"])
    drivers = {"west.peer": "east.held", "east.peer": "west.held",
               "west.beat": "pulse.line", "east.beat": "pulse.line"}
    timing = layout["timing"]
    require(all(timing[k]["driver"] == v for k, v in drivers.items()), "clock or data driver changed")
    return dict(order=order, initial=initial, drivers=drivers, estimatedGt={k: timing[k]["gt"] for k in drivers})


def exchange_events(directory, report, outputs):
    # Internal contacts (including both clock branches) are absent from the public port map.
    path = directory / "observations.json"
    if path.exists():
        raw = one(load(path)["trials"])
    else:
        with gzip.open(directory / "history.rsev", "rt", encoding="utf-8-sig") as stream:
            raw = one(json.load(stream)["observations"]["trials"])
    contacts = {(s["gt"], s["phase"]): s["contacts"] for s in raw["samples"]}
    evidence = {}
    for side, pin, other in (("west", "left", "right"), ("east", "right", "left")):
        clock, peer, held = side + ".beat", side + ".peer", side + ".held"
        audit = one(report["obligations"], scope="PUBLIC", operation="timing", clock=clock)
        cycles = one(audit["trials"])["cycles"]
        arrivals = [e for e in raw["events"] if e.get("port") == clock and e.get("before") == 0
                    and e.get("after") and e.get("stage") == "timeline"]
        require(len(arrivals) == len(cycles) == 4, (clock, len(arrivals), len(cycles)))
        rows = []
        for i, (cycle, event) in enumerate(zip(cycles, arrivals)):
            edge, valid = cycle["edge"], cycle["validFrom"]
            require((edge["gt"], edge["seq"]) == (event["gt"], event["seq"]), edge)
            cascade = one(cycle["cascades"], destination=peer)
            require(cascade["domain"] == "COMMON_SOURCE" and
                    cascade["launchSource"] == cascade["receiverSource"] == "pulse.line", cascade)
            old = event["beforeValues"][held] > 0
            received = event["beforeValues"][peer] > 0
            new = contacts[valid["gt"], valid["phase"]][held] > 0
            require(old == outputs[pin][i] and received == outputs[other][i] == cycle["inputs"][peer] and
                    old != received == new == outputs[pin][i + 1] == cycle["observed"][held], (side, i, cycle))
            rows.append(dict(edge=fields(edge, "gt", "phase", "seq"), validFrom=valid,
                             old=old, received=received, observed=new, domain=cascade["domain"]))
        evidence[side] = rows
    return evidence


def read_trial(name, directory, report):
    trial = one(load(directory / "scenario.json")["trials"])
    installation = load(directory / "installation.json")
    archive, ids, traces = observations(directory, installation, None)
    for key in ("runId", "candidateId", "designId", "specId", "profileId", "planId"):
        require(ids[key] == report[key], f"trace vs report: {key}")
    trace = one(traces)
    require(trace.info["complete"] and not trace.info["skipped"] and not trace.gaps, trace.gaps)
    require(ids["eventCounts"][trial["id"]] == trace.event_count, "event count differs")
    details = [r for r in report["checks"] if r.get("trial") == trial["id"] and "mode" in r]
    require(len(details) == len(trial["checks"]), "missing testbench checks")
    outputs, rows = {}, []
    for check, result in zip(trial["checks"], details):
        port, expected = assertion(check)
        stage, gt = check["source"]["reason"], check["gt"]
        pins = [p for p in trace.pins if p == port or p.startswith(port + "[")]
        require(result["status"] == "PASS" and result["stage"] == stage and result["phase"] == "post"
                and result["gt"] == result["evaluatedGt"] == gt and result["source"] == check["source"]
                and set(result["ports"]) == set(pins), result)
        observed = words(trace.bits(pins, 2 * gt + 1, stage))[port]
        require(same(expected, observed), (port, gt, expected, observed))
        rows.append(dict(port=port, gt=gt, stage=stage, phase="post", expected=expected, observed=observed))
        outputs.setdefault(port, []).append(observed)
    check_outputs(name, outputs)
    evidence = dict(archive=archive, checks=rows, outputs=outputs)
    if name in SWAPS:
        evidence["exchange"] = exchange_events(directory, report, outputs)
    else:
        timing = [r for r in report["obligations"] if r.get("operation") == "timing" and r["scope"] == "PUBLIC"]
        cycles = [e for r in timing for e in one(r["trials"])["cycles"]]
        require(len(cycles) == CASES[name][2], (name, len(cycles)))
        evidence["cycles"] = [dict(edge=fields(c["edge"], "gt", "phase", "seq"), validFrom=c["validFrom"],
                                   inputs=words(c["inputs"]), observed=words(c["observed"])) for c in cycles]
    return evidence


class Experiment:
    def __init__(self, args):
        self.kit, self.work = args.kit.resolve(), args.work.resolve()
        self.phase, self.budget = args.phase, args.work_budget
        self.exe = self.kit / ("rsl.bat" if os.name == "nt" else "rsl")
        self.index = self.work / "results.json"
        self.records = load(self.index) if self.index.exists() else {}
        if self.phase != "verify":
            require(self.exe.is_file(), f"missing RSL kit: {self.kit}")
            self.work.mkdir(parents=True, exist_ok=True)
            marker = self.work / "input.json"
            if not marker.exists():
                save(marker, {"kit": str(self.kit)})
            require(load(marker)["kit"] == str(self.kit), "use a new WORK per kit")

    def begin(self, name):
        self.name = name
        self.case = self.records.setdefault(name, {})
        directory = self.work / name
        number = 1 + max((int(p.name) for p in directory.glob("[0-9]*") if p.name.isdigit()), default=0)
        self.folder = directory / f"{number:04}"
        self.folder.mkdir(parents=True)
        self.limits = []
        if self.budget and self.phase in ("compile", "preview", "reject"):
            save(self.folder / "budget.json", dict(work=self.budget))
            self.limits = ["--budget", "@" + str(self.folder / "budget.json")]

    def remember(self, stage, **facts):
        if stage == "compile":
            self.case.pop("run", None)
        if stage in ("compile", "run"):
            self.case.pop("verify", None)
        self.case[stage] = dict(folder=self.folder.relative_to(self.work).as_posix(), **facts)
        save(self.index, self.records)

    def cli(self, root, label, args):
        env = dict(RSL_STATE_HOME=str(self.work / "state"), RSL_JOBS=str(self.work / "state/jobs"),
                   RSL_LIBRARY=str(self.kit / "library"))
        if label == "native" and self.name in ("bank", "narrow"):
            env["RSL_LOGIC_TRACE"] = "split"
        command = [str(self.exe), *args, "--project", str(root), "--json"]
        path = self.folder / (label + ".json")
        with path.open("wb") as output, path.with_suffix(".stderr").open("wb") as errors:
            result = subprocess.run(command, env={**os.environ, **env}, stdout=output, stderr=errors)
        save(path.with_suffix(".command.json"), dict(argv=command, cwd=str(Path.cwd()), env=env, exitCode=result.returncode))
        data = load(path)
        if result.returncode and not (label == "preview" and data.get("status") == "ERROR" or
                                      label == "native" and data.get("status") == "FAIL"):
            raise RuntimeError(f"{path}: {data.get('message', data.get('status'))}")
        return data

    def reject(self):
        failures = []
        for name, test, text, code, location in negative_cases():
            self.begin("reject/" + name)
            test = "bench.words." + test
            entry = "Lookup" if test.endswith("ReadTable") else "Bank"
            root = project(self.kit, self.folder, test, entry, "Tables.rsl", text)
            p = self.cli(root, "preview", ["logic-preview", test, *self.limits])
            try:
                require(p.get("status") == "ERROR" and p.get("code") == code, p.get("message", "accepted"))
                diagnostic = p["diagnostics"][0]
                point = diagnostic["source"]
                line = text.splitlines()[point["line"] - 1]
                hit = text[point["start"]:point["end"]]
                require(diagnostic["code"] == code and point["file"] == "src/Tables.rsl"
                        and location in line and hit and line.startswith(hit, point["column"] - 1)
                        and (hit in location or location in hit), (point, line))
                self.remember("reject", code=code, source=fields(point, "file", "line", "column"),
                              lineText=line.strip(), hit=hit, message=p["message"])
                print(name, code, point["line"], point["column"], flush=True)
            except ValueError as exc:
                failures.append((name, str(exc)))
                print(name, "unexpected", exc, flush=True)
        require(not failures, failures)

    def build(self):
        name = self.name
        test, entry = CASES[name][:2]
        root = project(self.kit, self.folder, test, entry, *source(name))
        p = self.cli(root, "preview", ["logic-preview", test, *self.limits])
        summary = preview_summary(name, p)
        self.remember("preview", **summary)
        print(name, summary.get("code", summary.get("outputs")), flush=True)
        if self.phase == "preview":
            return
        limits = self.limits if "code" in summary else [
            "--root-job-id", p["rootJobId"], "--revision", p["revision"], "--profile-id", p["profileId"]]
        b = self.cli(root, "compile", ["compile", "--test", test, *limits])
        require(b["status"] == "STATIC_OK" and test in b["tests"] and load(Path(b["spec"]))["name"] == test,
                b.get("message", (b["status"], test, b["tests"])))
        if "code" not in summary:
            for key in ("designId", "revision", "profileId", "parameters", "semanticRevision", "rootJobId"):
                require(b[key] == p[key], f"preview vs compile: {key}")
        facts = fields(b, "cells", "candidateId", "revision", "specId", "profileId", "designId",
                       "rootJobId", "compilerBuild", "semanticRevision")
        if name in SWAPS:
            facts["exchange"] = exchange_layout(name, b)
        self.remember("compile", **facts)
        print(name, b["cells"], "cells", b["specId"], flush=True)

    def run(self):
        compiled = self.work / self.case["compile"]["folder"]
        b = load(compiled / "compile.json")
        result = self.cli(compiled / "project", "native", ["test", "--blueprint", b["blueprint"],
                          "--spec-id", b["specId"], "--root-job-id", b["rootJobId"],
                          "--results", str(self.work / "trials"), "--offline"])
        require(result.get("report"), result.get("message", "no native report"))
        self.remember("run", **fields(result, "runId", "status", "advancedGt", "candidateId", "specId"),
                      directory=Path(result["report"]).parent.relative_to(self.work).as_posix())
        print(self.name, result["status"], result["runId"], flush=True)

    def verify(self):
        run = self.case["run"]
        compiled = self.work / self.case["compile"]["folder"]
        b = load(compiled / "compile.json")
        result = load(self.work / run["folder"] / "native.json")
        directory = self.work / run["directory"]
        report = load(directory / "report.json")
        require(report["complete"] and report["runId"] == result["runId"] == run["runId"], "trial identity")
        for key in ("candidateId", "designId", "specId", "profileId", "semanticRevision", "rootJobId"):
            require(b[key] == report[key] == result[key], f"compile vs native: {key}")
        require(report["candidateRevision"] == report["specRevision"] == b["revision"], "revision mismatch")
        require(result["status"] == report["status"] == "PASS", (result["status"], directory))
        evidence = read_trial(self.name, directory, report)
        preview = preview_summary(self.name, load(compiled / "preview.json"))
        if "outputs" in preview:
            require(preview["outputs"] == evidence["outputs"], "logic and native disagree")
        evidence.update(runId=report["runId"], status=report["status"])
        save(self.folder / "observed.json", evidence)
        self.remember("verify", **fields(evidence, "runId", "status", "outputs"), checks=len(evidence["checks"]))
        print(self.name, "verified", evidence["outputs"], flush=True)
        if self.name in SWAPS and all("verify" in self.records.get(k, {}) for k in SWAPS):
            pair = [self.records[k] for k in SWAPS]
            require(pair[0]["verify"]["outputs"] == pair[1]["verify"]["outputs"] and
                    pair[0]["verify"]["runId"] != pair[1]["verify"]["runId"] and
                    pair[0]["compile"]["exchange"]["order"] == pair[1]["compile"]["exchange"]["order"][::-1],
                    "exchange order or observations")
            print("opposite instance orders, same observed exchange", flush=True)

    def execute(self, name):
        self.begin(name)
        try:
            if self.phase in ("compile", "preview"):
                self.build()
            elif self.phase == "run":
                self.run()
                self.verify()
            else:
                self.verify()
        except Exception as exc:
            save(self.folder / "failure.json", dict(phase=self.phase, error=str(exc)))
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("kit", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--phase", choices=("preview", "reject", "compile", "run", "verify"), default="preview")
    parser.add_argument("--case", nargs="+", choices=CASES, default=list(CASES))
    parser.add_argument("--work-budget", type=int)
    args = parser.parse_args()
    experiment = Experiment(args)
    if args.phase == "reject":
        experiment.reject()
    else:
        for name in args.case:
            experiment.execute(name)


if __name__ == "__main__":
    main()
