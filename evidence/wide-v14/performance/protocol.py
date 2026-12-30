"""Frozen inputs, identical first-failure fields and the paired decision rule."""
import json
import math
import shutil
from pathlib import Path
from statistics import median

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
PROTO = ROOT / "evidence/prototype-v14/logic"


def read(path):
    return json.loads(Path(path).read_bytes())


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False, allow_nan=False) + "\n", encoding="utf-8")


def same(a, b):
    # In Python 1 == True. A signal type change must not satisfy the identity check.
    return json.dumps(a, sort_keys=True) == json.dumps(b, sort_keys=True)


def select(obj, *names):
    return {k: obj[k] for k in names if k in obj}


def source(task):
    return (PROTO / "src" if task["id"] == "word" else HERE) / task["file"]


def texts(task):
    base = source(task).read_text(encoding="utf-8")
    if base.count(task["remove"]) != 1:
        raise ValueError(f"{task['file']} expected one guard")
    return base, base.replace(task["remove"], "")


def project(folder, kit, task, plan):
    p = folder / "project"
    (p / "src").mkdir(parents=True)
    (p / "profiles").mkdir()
    profile = Path("profiles/lab-fabric.json")
    shutil.copyfile(kit / "examples/twin" / profile, p / profile)
    shutil.copyfile(PROTO / "rsl.lock", p / "rsl.lock")
    (p / "rsl.toml").write_text(
        f"""[project]
name = "{task['project']}"
version = "0.1.0"
language = "1.0"
semanticRevision = "{plan['revision']}"
entry = "{task['project']}.{task['entry']}"

[target]
minecraft = "{plan['target']}"
loader = "fabric"
profile = "profiles/lab-fabric.json"
""", encoding="utf-8", newline="\n")
    base, bad = texts(task)
    file = p / "src" / task["file"]
    file.write_text(base, encoding="utf-8", newline="\n")
    return p, file, bad.encode()


def schedule(plan):
    for task in plan["workloads"]:
        last_cold = None
        for temp in ("cold", "warm"):
            for pair, arms in enumerate(plan["order"][temp], 1):
                key = f"{task['id']}-{temp}-{pair}"
                for side, arm in enumerate(arms, 1):
                    label = f"{key}-{side}"
                    if temp == "cold":
                        last_cold = label
                    yield dict(id=label, workload=task["id"], temperature=temp, pair=key,
                               kind="comparison" if "P" in arms else "noise", side=side,
                               arm=arm, session=last_cold)


def fact(entry, native):
    if not entry:
        return None
    out = select(entry, "trial", "trialIndex", "stage", "phase", "edgeIndex", "planCheckIndex", "expected")
    if native:
        out.update(gt=entry.get("gt"), object="dut." + entry.get("port", ""), actual=entry.get("observed"))
    else:
        out.update(gt=entry.get("requestedGt"), object=entry.get("object"), actual=entry.get("ideal"))
    return out


def check_logic(page, task):
    reasons = []
    metrics = page.get("metrics", {})
    if page.get("kind") != "logic" or page.get("verdict") is not None or not page.get("complete"):
        reasons.append("PREVIEW_INCOMPLETE")
    if any(metrics.get(k) != 0 for k in ("simulationTicks", "candidates", "nativeTrials")):
        reasons.append("PREVIEW_USED_NATIVE_WORK")
    if metrics.get("checkpoints") != task["checkpoints"] or metrics.get("edges") != task["edges"]:
        reasons.append("PREVIEW_COVERAGE_CHANGED")
    if page.get("unreached") or page.get("unresolved") or page.get("test") != task["test"]:
        reasons.append("PREVIEW_UNRESOLVED")
    if not same(fact(page.get("firstMismatch"), False), task["fact"]):
        reasons.append("PREVIEW_FIRST_FACT_DIFFERS")
    return reasons


def check_native(summary, task):
    reasons = []
    first = summary.get("firstDifference") or {}
    if first.get("kind") != "checkpoint" or not same(fact(first, True), task["fact"]):
        reasons.append("NATIVE_FIRST_FACT_DIFFERS")
    if not first.get("paired") or first.get("nativeStatus") != "FAIL" or first.get("candidateMatches") is not True:
        reasons.append("UNPAIRED_OR_PHYSICAL_DIVERGENCE")
    if first.get("receivedEdgeIndex") != task["fact"]["edgeIndex"]:
        reasons.append("WRONG_EDGE")
    for key in ("firstInputDifference", "firstArrivalDifference", "firstEdgeDifference",
                "firstTimingViolation", "firstUnresolved", "firstUnpaired"):
        row = summary.get(key)
        if row and (row.get("gt") is None or row["gt"] < task["fact"]["gt"]):
            reasons.append("EARLIER_" + key)
    counts = summary.get("counts", {})
    if counts.get("checkpoint") != task["checkpoints"] or counts.get("edge") != task["edges"]:
        reasons.append("NATIVE_COVERAGE_CHANGED")
    if counts.get("unresolved") or counts.get("unpaired"):
        reasons.append("INCOMPLETE_PAIRING")
    return reasons


def score(plan, records, disturbances=None):
    disturbances = disturbances or {}
    by_id = {r["id"]: r for r in records}
    if len(records) != len(by_id):
        raise ValueError("duplicated trial row")
    if set(disturbances) - {r["id"] for r in schedule(plan)}:
        raise ValueError("unrecognized disturbance arm")
    run_ids = [r["runId"] for r in records if r.get("runId")]
    output = []
    for task in plan["workloads"]:
        for temp in ("cold", "warm"):
            expected = [s for s in schedule(plan) if s["workload"] == task["id"] and s["temperature"] == temp]
            section = [by_id[s["id"]] for s in expected if s["id"] in by_id]
            pairs, invalid = [], []
            for a, b in zip(expected[::2], expected[1::2]):
                sides = [by_id.get(s["id"]) for s in (a, b)]
                problems = []
                for s, r in zip((a, b), sides):
                    if not r:
                        problems.append("MISSING " + s["id"])
                    elif not same(select(r, *s), s):
                        problems.append("SCHEDULE_CHANGED " + s["id"])
                    elif r.get("problems"):
                        problems.extend(r["problems"])
                    elif r.get("state") != "OK":
                        problems.append("INCOMPLETE " + s["id"])
                    elif not r.get("runId") or run_ids.count(r["runId"]) != 1:
                        problems.append("MISSING_OR_REUSED_RUN " + s["id"])
                    if s["id"] in disturbances:
                        problems.append("DISTURBANCE " + str(disturbances[s["id"]]))
                if not problems and not same(sides[0]["signature"], sides[1]["signature"]):
                    problems.append("UNEQUAL_NATIVE_WORK_OR_OUTCOME")
                if problems:
                    invalid.append(dict(pair=a["pair"], reasons=problems))
                    continue
                left, right = sorted(sides, key=lambda x: x["arm"])
                diff = {key: left[key] - right[key] for key in ("firstMs", "totalMs", "nativeMs")}
                pairs.append(dict(pair=a["pair"], kind=a["kind"], delta=diff))
            result = dict(workload=task["id"], temperature=temp, pairs=pairs, invalid=invalid,
                          valid={k: sum(p["kind"] == k for p in pairs) for k in ("noise", "comparison")})
            result["slowest"] = {}
            for key in ("firstMs", "totalMs", "nativeMs", "processTreePeakRss", "firstProcessTreePeakRss",
                        "combinedPeakRss", "retainedBytes", "observationBytes", "requestBytes", "responseBytes"):
                values = [(r[key], r["id"]) for r in section if r.get(key) is not None]
                if values:
                    value, arm = max(values)
                    result["slowest"][key] = dict(id=arm, value=value)
            if result["valid"] == plan["validPairsPerWorkloadAndTemperature"] and not invalid:
                for key in ("firstMs", "nativeMs", "totalMs"):
                    noise = sorted(abs(p["delta"][key]) for p in pairs if p["kind"] == "noise")
                    delta = [p["delta"][key] for p in pairs if p["kind"] == "comparison"]
                    band = noise[math.ceil(.95 * len(noise)) - 1]
                    result[key] = dict(B=band, D=median(delta))
                result["decision"] = "D_GT_B" if result["firstMs"]["D"] > result["firstMs"]["B"] else "D_LE_B"
            else:
                result["decision"] = "PENDING_OR_INCOMPARABLE"
            output.append(result)
    return output
