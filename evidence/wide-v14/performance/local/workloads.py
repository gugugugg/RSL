"""Private source copies, task-specific SDK operations and selected facts."""
import importlib.util
import shutil
from pathlib import Path

from measure import wait
from meter import Stage, elapsed
from protocol import ROOT, read, same, select

WIDE = ROOT / "evidence/wide-v14"
MILLION = WIDE / "million"
REUSE = WIDE / "reuse"
LEGACY = ROOT / "dist/RSL-0.1.0-v1.3"


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def require(condition, message):
    if not condition:
        raise ValueError(message)


def copy(source, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)


def lines(edit):
    coord = ", ".join(map(str, edit["pos"]))
    return tuple(f'    self[{coord}] = block("{edit[k]}")\n'.encode("ascii") for k in ("before", "after"))


def template(destination, key, task, kit, legacy):
    if key == "program":
        example = kit / "examples/logic-lab"
        copy(REUSE / "Twin.rsl", destination / task["source"])
        copy(example / "rsl.lock", destination / "rsl.lock")
        profile = "profiles/lab-fabric.json"
        copy(example / profile, destination / profile)
        config = (example / "rsl.toml").read_text("utf-8")
        config = config.replace("bench.word", "bench.program").replace("WordStep", "Twin")
        (destination / "rsl.toml").write_text(config, encoding="utf-8", newline="\n")
    else:
        src = ROOT / ".lab/wide14/million/project" if key == "million" else legacy / "examples/twin"
        for file in task["files"]:
            copy(src / file, destination / file)
    require(read(destination / "rsl.lock")["semanticRevision"] == task["revision"], "wrong template revision")
    if key == "million":
        manifest = read(MILLION / "input.json")
        require(same(select(manifest["edit"], *task["edit"]), task["edit"]), "changed edit")
        source = destination / task["source"]
        require(source.stat().st_size == manifest["sourceBytes"] == task["sourceBytes"], "changed input size")
        with source.open("rb") as stream:
            stream.seek(task["edit"]["offset"])
            require(stream.readline() == lines(task["edit"])[0], "expected an unmodified parent")


def edit_private(project, task):
    source = project / task["source"]
    change = task["edit"]
    if "pos" in change:
        old, new = lines(change)
        with source.open("r+b") as stream:
            stream.seek(change["offset"])
            require(len(old) == len(new) and stream.readline() == old, "unexpected original block")
            stream.seek(change["offset"])
            stream.write(new)
            stream.seek(change["offset"])
            require(stream.readline() == new, "edit missing")
    else:
        data = source.read_bytes()
        old = change["before"].encode()
        require(data.count(old) == 1, "unexpected original program")
        source.write_bytes(data.replace(old, change["after"].encode()))


def build(client, project, task, cfg, stages, receipts, prior=None):
    with Stage(stages, client, "compile"):
        result = client.design_compile(task["entry"], project=project, test=task.get("test"),
                                       incremental_from=prior, budget={"work": cfg["workBudget"]})
        receipts["build"] = result
        require(result.get("status") == "STATIC_OK", result.get("message", result.get("status")))
    return result


def query(client, project, key, task, compiled, stages, receipts):
    candidate = compiled["candidateId"]
    with Stage(stages, client, "reopen"):
        if key == "million":
            pos = task["edit"]["pos"]
            section = ",".join(str(n // 16) for n in pos)
            page = client.blueprint_read(candidate, project=project, section=section, part="main")
            receipts["section"] = page
            cell, = [c for c in page["cells"] if c["pos"] == dict(zip("xyz", pos))]
            fact = select(cell, "block", "pos", "state", "part")
        else:
            page = client.blueprint_read(candidate, project=project, full=True)
            receipts["blueprint"] = page
            require(len(page["cells"]) == compiled["cells"], "incomplete published cells")
            fact = dict(cells=len(page["cells"]), ports=len(page["ports"]))
        for field in ("candidateId", "profileId", "designId"):
            require(compiled[field] == page[field], "mismatched published " + field)
        require(page["semanticRevision"] == task["revision"], "wrong semantic revision")
    if key == "program":
        with Stage(stages, client, "spec"):
            spec = client.spec_read(project=project, spec_id=compiled["specId"])
            receipts["spec"] = spec
            require(spec["specId"] == compiled["specId"], "unresolved executable test")
            fact["specId"] = spec["specId"]
    return fact


def routing(archive):
    # Only for the small parallel instance. The million-cell physical IR stays on disk.
    ir = read(archive.parent / "ir/physical.json")
    cache = ir["metadata"]["layout"]["incrementalRoutes"]
    return dict(materialization=ir["materialization"], routing=cache["work"], reused=cache["reused"],
                rerouted=cache["rerouted"], checkedReceivers=list(ir["metadata"]["layout"]["timing"]))


def local_work(row, receipts, key, task, parent, edited):
    b = receipts["build"]
    inc = b.get("incremental", {})
    reuse = parent is not None
    info = select(b, "blueprint", "candidateId", "revision", "designId", "profileId", "specId", "cells")
    info.update(parentCandidateId=inc.get("parentCandidateId"), budget=b["budget"]["counts"])
    row.update(signature=select(info, "revision", "designId", "profileId", "specId", "cells"), work=info)
    row["signature"]["fact"] = row["fact"]
    expected = parent["candidateId"] if reuse else None
    require(info["parentCandidateId"] == expected, "wrong or missing incremental parent")
    if key == "million":
        require(info["cells"] == task["cells"], "different million-cell workload")
        require(row["fact"]["block"] == task["edit"]["after" if edited else "before"], "wrong block")
        info["literalExpansion"] = inc.get("literalExpansion")
        if reuse:
            stage = info["literalExpansion"] or {}
            require(stage.get("reusedExpansionCells", 0) > 0 and stage.get("checkedWrites") == info["cells"]
                    and stage["expandedCells"] + stage["reusedExpansionCells"] == info["cells"],
                    "no verified local expansion reuse")
    else:
        info.update(routing(Path(b["blueprint"])))
        require(info["routing"]["checkedCells"] == info["cells"], "incomplete route checks")
        if reuse:
            require(info["routing"]["reusedExpansions"] > 0 and info["routing"]["reusedSearches"] > 0,
                    "no verified route work saved")
        else:
            require(not info["reused"] and not info["materialization"]["reusedCells"], "control reused work")


def issue(problem):
    return {**select(problem, "trial", "port", "code", "edgeKind"),
            **select(problem["time"], "expectedGt", "observedGt", "observedPhase", "evaluatedGt")}


def at_origin(record, t0, *, observation=False):
    """Compare native timestamps on the trial timeline. Keep raw clock values in the original receipt."""
    def relative(value, name=""):
        if name in ("nativeTime", "effectiveNativeTime") and value is not None:
            return value - t0
        if isinstance(value, list):
            return [relative(item) for item in value]
        if isinstance(value, dict):
            return {k: relative(v, k) for k, v in value.items()
                    if not observation or k not in ("nativeT0", "wallMillis")}
        return value

    return relative(record)


def observations_at_origin(trial):
    return at_origin(trial, trial["nativeT0"], observation=True)


def legacy_run(client, project, cfg, compiled, row, receipts, start):
    stages = row["stages"]
    with Stage(stages, client, "simulation"):
        ticket = client.sim_run(compiled["blueprint"], project=project, spec_id=compiled["specId"],
                                root_job_id=compiled["rootJobId"], offline=True, results=project / "out/runs")
        receipts["submit"] = ticket
        receipts["status"] = wait(client, project, ticket, cfg["pollSeconds"])
    with Stage(stages, client, "summary"):
        sealed = client.job_result(ticket["jobId"], project=project, attempt=ticket["attempt"],
                                   view="summary", limit=1)
        receipts["summary"] = sealed
        first = sealed["firstProblem"]
    with Stage(stages, client, "explanation"):
        explanation = client.design_diagnose(project, first["report"], role=first["role"], view="explain",
                                              problem_ref=first["problemRef"], limit=1)
        receipts["explanation"] = explanation
        problem = explanation["problems"][0]
        row["fact"] = issue(problem)
        row["runId"] = first["runId"]
    row["readyMs"] = elapsed(start)
    with Stage(stages, client, "evidence"):
        page = client.trace_read(first["report"], project=project, view="evidence",
                                 evidence_ref=problem["evidenceRef"], start=8, end=10, limit=5)
        receipts["evidence"] = page
        row["waveform"] = [[r["gt"], r["phase"], r["values"]["outB"]] for r in page["records"]]


def legacy_review(project, task, row, receipts):
    explanation = receipts["explanation"]
    directory = project / "out/runs" / row["runId"]
    report = read(directory / "report.json")
    observations = read(directory / "observations.json")
    compiled = receipts["build"]
    budget = receipts["status"]["budget"]
    row.update(advancedGt=report["advancedGt"], nativeVerdict=report["status"], totalBudget=budget,
               observationBytes=(directory / "observations.json").stat().st_size,
               historyBytes=(directory / "history.rsev").stat().st_size,
               server=select(read(directory / "execution.json"), "elapsedMs", "peakSampledHeapBytes", "levelTicks"))
    require(explanation.get("verified") and report.get("complete") and row["runId"] == report["runId"]
            == explanation["runId"] and report["candidateId"] == compiled["candidateId"]
            and report["status"] == explanation["verdict"] == receipts["summary"]["verdict"] == "FAIL"
            and report["semanticRevision"] == task["revision"] and report["test"] == task["test"],
            "incomplete or different native outcome")
    require(row["advancedGt"] == task["advancedGt"] == budget["counts"]["SIMULATION"]
            and not budget.get("reservations"), "wrong native work")
    require(same(row["fact"], task["fact"]) and same(row["waveform"], task["samples"]), "different legacy fact")
    row["collection"] = select(report["history"], "format", "eventScope", "internalEvents", "trials")
    row["origins"] = [dict(nativeT0=t["nativeT0"], historyTiming=select(t.get("history", {}), "wallMillis"))
                      for t in observations["trials"]]
    require(not report["history"].get("internalEvents"), "additional event collection")
    # This workload has a single timeline. The upstream path embeds native events too.
    require(len(row["origins"]) == 1, "expected exactly one legacy trial")
    diagnostics = at_origin(report["diagnostics"], row["origins"][0]["nativeT0"])
    row["signature"] = dict(**select(report, "test", "specId", "semanticRevision", "advancedGt", "profileId",
                            "assertions", "checks", "inputs"), diagnostics=diagnostics, cells=compiled["cells"],
                            fact=row["fact"], samples=row["waveform"],
                            coverage=report["history"]["trials"],
                            observations=[observations_at_origin(t) for t in observations["trials"]])
