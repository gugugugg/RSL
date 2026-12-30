"""Run preselected prototype comparisons in new JVMs, then summarize all paired rows."""
import argparse
import json
from pathlib import Path
from statistics import median
import subprocess
import sys

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("kit", type=Path)
parser.add_argument("work", type=Path)
args = parser.parse_args()
work = args.work.resolve()
work.mkdir(parents=True, exist_ok=False)
rows = []


def measure(name, suite, cold_first, plain=False):
    command = [sys.executable, str(here / "verify.py"), str(args.kit.resolve()),
               str(work / name), "--suite", suite, "--lanes", "6"]
    if plain:
        command.append("--plain")
    if cold_first:
        command.append("--cold-first")
    subprocess.run(command, check=True)
    data = json.loads((work / name / "summary.json").read_text("utf-8"))
    for case, record in data.items():
        a, b = record["incremental"], record["cold"]
        if not plain:
            for arm in (a, b):
                if not {"publish", "write", "archiveReadback"} <= arm["stagesMs"].keys():
                    raise RuntimeError("Seal and readback timers were not active")
        rows.append(dict(run=name, case=case, coldFirst=cold_first, plain=plain, **record))
        print(name, case, "incremental / cold (ms)", a["apiMs"], b["apiMs"], flush=True)
    (work / "pairs.json").write_text(json.dumps(rows, ensure_ascii=False, indent=2), "utf-8")


for i in range(6):
    order = ["move", "scaled"] if i % 2 == 0 else ["scaled", "move"]
    for case in order:
        measure(f"{i+1}-{case}", case, i % 2 != 0)
measure("controls", "changes", True)
measure("plain-move", "move", False, True)
measure("plain-scaled", "scaled", True, True)


def span(values):
    return dict(median=median(values), minimum=min(values), maximum=max(values))


def summarize(items):
    d = {}
    for side in ("incremental", "cold"):
        arms = [x[side] for x in items]
        d[side] = {key: span([x[key] for x in arms])
                   for key in ("apiMs", "processMs", "peakBytes", "archiveBytes", "reopenMs", "checkMs")}
        d[side]["stagesMs"] = {key: span([x["stagesMs"][key] for x in arms])
                               for key in sorted(set.intersection(*(set(x["stagesMs"]) for x in arms)))}
    deltas = [x["incremental"]["apiMs"] - x["cold"]["apiMs"] for x in items]
    return dict(pairs=len(items), faster=sum(x < 0 for x in deltas), apiDeltaMs=span(deltas), **d)


summary = {case: summarize([x for x in rows if x["case"] == case and not x["plain"]])
           for case in ("move", "scaled")}
(work / "series.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), "utf-8")
