"""Pair only completed equivalent builds. Physical comparisons run outside the timer."""
import json
import math
from pathlib import Path
from statistics import median
import subprocess
import sys
import traceback

from meter import tree_size
from protocol import read, same, save, select
from workloads import MILLION, REUSE, load, require


def pairs(plan):
    for temperature in ("cold", "warm"):
        for i, order in enumerate(plan["order"][temperature], 1):
            name = temperature + "-" + str(i)
            kind = "comparison" if "P" in order else "noise"
            yield [dict(id=name + "-" + str(side), temperature=temperature, pair=name, kind=kind, arm=arm)
                   for side, arm in enumerate(order, 1)]


def twin_check(parent, a, p, comparison):
    reuse = load("twin_replay", REUSE / "replay.py")
    if comparison:
        audit = reuse.compare("program", None, dict(parent=parent, cold=a, incremental=p), False)
        return select(audit, "changedBlocks", "checks", "before", "after", "causes")
    left, right = (Path(t["blueprint"]).parent for t in (a, p))
    checks = {}
    for name in ("ir/structure.json", "ir/logic.json", "ir/layout.json", "ir/physical.json", "compile.json"):
        checks[name] = reuse.normalized(read(left / name)) == reuse.normalized(read(right / name))
    for name in ("acceptance.json", "scenario.json"):
        checks[name] = read(left / name) == read(right / name)
    before, after = map(lambda s: reuse.grid(read(Path(s["blueprint"]).parent / "ir/physical.json")), (parent, a))
    changed = [k for k in before.keys() | after.keys() if before.get(k) != after.get(k)]
    checks["localPhysicalChange"] = bool(changed) and all(k[1] < 0 for k in changed)
    return dict(checks=checks, changedBlocks=len(changed))


def million_check(parent, a, p, comparison):
    cmd = [sys.executable, "-B", "-X", "utf8", str(MILLION / "verify.py"),
           p["blueprint"], "--edited", "--cold", a["blueprint"]]
    test = subprocess.run(cmd, capture_output=True, encoding="utf-8", errors="replace")
    if test.returncode:
        raise ValueError(test.stdout + test.stderr)
    audit = json.loads(test.stdout)
    return dict(report=audit, checks=dict(equalToCold=audit["equalToCold"] == p["cells"],
                changedOne=audit["changedCells"] == 1,
                identities=audit["candidateId"] == p["candidateId"] and audit["coldCandidateId"] == a["candidateId"],
                parent=audit.get("parentCandidateId") == (parent["candidateId"] if comparison else None)))


def rows(work, pair):
    return [read(f) if f.is_file() else None for f in (work / s["id"] / "row.json" for s in pair)]


def verify(work, key, plan):
    if key == "legacy":
        return
    parent = read(work / "parent/row.json")["work"]
    for pair in pairs(plan):
        name = pair[0]["pair"]
        out = work / "verification" / (name + ".json")
        arms = rows(work, pair)
        if out.exists() or not all(s and s["state"] == "OK" for s in arms):
            continue
        print("audit", name, flush=True)
        a, p = sorted(arms, key=lambda r: r["arm"])
        result = {"candidates": [r["candidateId"] for r in arms]}
        try:
            audit = million_check if key == "million" else twin_check
            result.update(audit(parent, a["work"], p["work"], a["kind"] == "comparison"))
            result["equal"] = all(result["checks"].values())
        except Exception:
            result.update(equal=False, failure=traceback.format_exc())
        save(out, result)


def score(work, key, plan):
    notes = work / "disturbances.json"
    disturbances = read(notes) if notes.exists() else {}
    require(not set(disturbances) - {s["id"] for pair in pairs(plan) for s in pair}, "unknown disturbance")
    groups, minimum, unfinished = [], read(work / "locked.json")["freeBytes"], []
    records = [read(p) for p in sorted(work.glob("*-*-*/row.json"))]
    seen = [r.get("candidateId") for r in records]
    runs = [r.get("runId") for r in records]
    for temp in ("cold", "warm"):
        costs, invalid = [], []
        section = [r for r in records if r["temperature"] == temp]
        for pair in pairs(plan):
            if pair[0]["temperature"] != temp:
                continue
            name, kind = pair[0]["pair"], pair[0]["kind"]
            arms = rows(work, pair)
            problems = []
            for s, r in zip(pair, arms):
                ident = s["id"]
                if not r:
                    problems.append("MISSING " + ident)
                    if (work / ident / "started.json").is_file():
                        unfinished.append(ident)
                    continue
                minimum = min(minimum, r.get("volumeFreeMinimum", minimum))
                if r.get("state") != "OK" or not same(select(r, *s), s):
                    problems.append(ident + " " + r.get("error", "SCHEDULE_OR_STATE"))
                elif seen.count(r["candidateId"]) != 1 or (key == "legacy" and runs.count(r["runId"]) != 1):
                    problems.append("REUSED_ID " + ident)
                if ident in disturbances:
                    problems.append(ident + " " + str(disturbances[ident]))
            if not problems and not same(arms[0]["signature"], arms[1]["signature"]):
                problems.append("UNEQUAL_WORK_OR_FACT")
            if not problems and key != "legacy":
                path = work / "verification" / (name + ".json")
                audit = read(path) if path.exists() else {}
                if not audit.get("equal") or audit.get("candidates") != [r["candidateId"] for r in arms]:
                    problems.append("UNVERIFIED_PHYSICAL_PAIR")
            if problems:
                invalid.append(dict(pair=name, problems=problems))
                continue
            a, p = sorted(arms, key=lambda r: r["arm"])
            metrics = ("readyMs", "totalMs", "compileMs", "sessionMs")
            costs.append(dict(pair=name, kind=kind, delta={k: a[k] - p[k] for k in metrics}))
        counts = {k: sum(c["kind"] == k for c in costs) for k in ("noise", "comparison")}
        group = dict(temperature=temp, valid=counts, pairs=costs, invalid=invalid, slowest={},
                     decision="PENDING_OR_INCOMPARABLE")
        for k in ("readyMs", "totalMs", "compileMs", "sessionMs", "processTreePeakRss", "combinedPeakRss",
                  "requestBytes", "responseBytes", "observationBytes", "retainedBytes"):
            values = [(r[k], r["id"]) for r in section if k in r]
            if values:
                value, arm = max(values)
                group["slowest"][k] = dict(value=value, id=arm)
        if not invalid and counts == plan["validPairs"]:
            for k in costs[0]["delta"]:
                noise = sorted(abs(c["delta"][k]) for c in costs if c["kind"] == "noise")
                delta = [c["delta"][k] for c in costs if c["kind"] == "comparison"]
                group[k] = dict(B=noise[math.ceil(.95 * len(noise)) - 1], D=median(delta))
            band, difference = group["readyMs"]["B"], group["readyMs"]["D"]
            if key == "legacy":
                group["decision"] = "D_GE_NEG_B" if difference >= -band else "D_LT_NEG_B"
            else:
                group["decision"] = "D_GT_B" if difference > band else "D_LE_B"
        groups.append(group)
    parent = work / "parent/row.json"
    initial = read(work / "locked.json")["freeBytes"]
    summary = dict(workload=key, armsRecorded=len(records), interrupted=unfinished, groups=groups,
                   sampledVolumeFreeDropBytes=initial-minimum, retainedBytes=tree_size(work), disturbances=disturbances)
    if parent.is_file():
        summary["parent"] = select(read(parent), "state", "candidateId", "compileMs", "readyMs", "sessionMs",
                                   "processTreePeakRss", "retainedBytes", "error", "budget")
    save(work / "summary.json", summary)
    return groups
