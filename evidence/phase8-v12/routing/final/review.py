"""Recheck A04 from the delivery ZIP using raw records or fresh --suite native --only river16 output."""
import argparse
import csv
import json
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile, ZIP_DEFLATED


def read(path):
    return json.loads(path.read_bytes())


def archive(source, path):
    parent = read(source / "river16-parent.json")
    child = read(source / "river16-repair.json")
    with ZipFile(path, "w", compression=ZIP_DEFLATED) as out:
        for name in ("river16-parent.json", "river16-repair.json", "river16-repair-request.json",
                     "river16/rsl.toml", "river16/src/main.rsl"):
            out.write(source / name, name)
        out.write(parent["blueprint"], "river16/parent/candidate.rsbp")
        out.write(child["blueprint"], "river16/child/candidate.rsbp")
        out.write(Path(child["jobsDir"]) / child["rootJobId"] / "events.jsonl", "river16/events.jsonl")
        fixtures = Path(child["spec"]).parent.parent
        for item in fixtures.glob("*/*"):
            if item.is_file():
                out.write(item, "river16/fixtures/" + item.relative_to(fixtures).as_posix())
        for attempt in child["attempts"]:
            for item in Path(attempt["summary"]).parent.iterdir():
                if item.is_file() and item.suffix in (".json", ".tsv", ".xml"):
                    out.write(item, "river16/" + attempt["runId"] + "/" + item.name)


here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("package", type=Path)
parser.add_argument("work", type=Path)
parser.add_argument("--source", type=Path, help="Use a new run instead of the accompanying river16.zip")
args = parser.parse_args()
work = args.work.resolve()
work.mkdir(parents=True, exist_ok=False)
with ZipFile(args.package) as z:
    z.extractall(work / "kit")
kit = next((work / "kit").glob("*/manifest.json")).parent
manifest = read(kit / "manifest.json")
record = here / "river16.zip"
if args.source:
    record = work / "river16.zip"
    archive(args.source.resolve(), record)
with ZipFile(record) as z:
    z.extractall(work)

parent = read(work / "river16-parent.json")
answer = read(work / "river16-repair.json")
assert answer["operation"] == "design_route_repair" and answer["status"] == "PASS"
assert answer["parentId"] == parent["candidateId"] != answer["candidateId"]
source, repaired = answer["attempts"]
assert answer["feedback"]["runId"] == source["runId"] != repaired["runId"]
assert source["specId"] == repaired["specId"] == answer["specId"]
assert source["result"] == "FAIL" and repaired["result"] == "PASS"
summaries = [read(work / "river16" / row["runId"] / "summary.json") for row in answer["attempts"]]
assert summaries[1]["triggerRunId"] == summaries[0]["runId"] == source["runId"]
for row, summary in zip(answer["attempts"], summaries):
    for key in ("candidateId", "specId", "runId", "result", "simulationTicks", "caseCount", "assertions", "failedAssertions"):
        assert summary[key] == row[key], key
info = work / "record.json"
info.write_text(json.dumps({"river16": answer}), encoding="utf-8")
java = Path(os.environ.get("JAVA_HOME", "_")) / "bin/java.exe"
if not java.is_file() or 'JAVA_VERSION="25.' not in (java.parents[1] / "release").read_text():
    java = next(Path("C:/Program Files/Eclipse Adoptium").glob("jdk-25*/bin/java.exe"), "java")
command = [java, "-Dfile.encoding=UTF-8", "-cp", str(kit / "tools/lib/*"), here.parent / "ReviewWaves.java",
           work, info, "--river16"]
env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"),
           RSL_STATE_HOME=str(work / "state"), RSL_JOBS=str(work / "jobs"))
output = subprocess.check_output(command, cwd=work, env=env, encoding="utf-8")
geometry, before, after = [json.loads(line) for line in output.splitlines()]
assert geometry["parentId"] == answer["parentId"] and geometry["candidateId"] == answer["candidateId"]
def coordinate(pos):
    return tuple(pos[key] for key in ("x", "y", "z"))


assert sorted(map(coordinate, geometry["changedCells"])) == sorted(coordinate(x["pos"]) for x in answer["physicalChanges"])
for side in ("baseline", "retested"):
    with (work / "river16" / "fixtures" / side / "crossings.tsv").open(encoding="utf-8") as stream:
        crossings = list(csv.DictReader(stream, delimiter="\t"))
    assert crossings and all(int(x["upperY"]) - int(x["lowerY"]) == int(x["gap"]) > 0 for x in crossings)
    geometry[side + "Crossings"] = len(crossings)
assert before["failedAssertions"] > 0 and after["failedAssertions"] == 0

meter = answer["work"]
balance = []
for line in (work / "river16/events.jsonl").read_text(encoding="utf-8-sig").splitlines():
    event = json.loads(line)["data"]
    if "progress" in event:
        p = event["progress"]
        assert p["used"] + p["allocated"] + p["remaining"] == p["limits"]["work"]
        if event.get("event") in ("allocated", "settled"):
            balance.append(dict(event=event["event"], allocated=p["allocated"], used=p["used"],
                                advanced=p["counts"].get("SIMULATION", 0), remaining=p["remaining"]))
assert balance[-1]["allocated"] == meter["allocated"] == 0
assert meter["counts"]["SIMULATION"] == sum(t["simulationTicks"] for t in answer["attempts"]) == balance[-1]["advanced"]
assert meter["used"] + meter["remaining"] == meter["limits"]["work"]
assert meter["used"] == sum(n for k, n in meter["counts"].items() if k not in ("ITERATION", "CANDIDATE"))
result = dict(package=args.package.name, bytes=args.package.stat().st_size,
              build={k: manifest[k] for k in ("version", "build", "semanticRevision", "minecraft")},
              job=answer["rootJobId"], spec=answer["specId"], operation=answer["operation"],
              before=before, after=after, geometry=geometry,
              alternative={k: v for k, v in answer["fullRebuild"].items() if k != "total"},
              charges=balance, work=meter, status=answer["status"])
(work / "result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print(result["status"], result["job"], before["failedAssertions"], after["failedAssertions"], meter["used"])
