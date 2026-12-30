"""Read both D3 members plus older inventories through design_diagnose and trace_read.

python -B -X utf8 replay.py KIT WORK [--classes DIR] [--serve]
WORK is the directory previously used by native.py. No game is launched.
"""
import argparse
import inspect
import json
import os
from pathlib import Path
import shutil
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[3]


def read(path):
    return json.loads(path.read_bytes())


def cases(work, scratch):
    for name in ("Ring", "Buffer"):
        run = read(sorted((work / name).glob("run-*.json"))[-1])
        src = work / "trials" / run["runId"]
        folder = scratch / name / "out/runs" / run["runId"]
        shutil.copytree(src, folder)
        yield name, folder
    for name, archive in (("OneForm", "rsl-OrderCourt.zip"), ("QuickOrder", "rsl-Courtyard.zip"),
                          ("FirstDelivery", "FirstDelivery.zip")):
        file, = (ROOT / "六台机器").glob("U*/evidence/" + archive)
        with ZipFile(file) as z:
            report, = [p for p in z.namelist() if Path(p).name == "report.json"]
            folder = scratch / name / "out/runs" / json.loads(z.read(report))["runId"]
            folder.mkdir(parents=True)
            for path in z.namelist():
                if not path.endswith("/") and Path(path).parent == Path(report).parent:
                    with z.open(path) as source, (folder / Path(path).name).open("xb") as dest:
                        shutil.copyfileobj(source, dest)
        yield name, folder


def verify(client, name, folder, error):
    saved = read(folder / "report.json")
    observed = read(folder / "observations.json")
    trial, = observed["trials"]
    history = trial["history"]
    scope = dict(project=str(folder.parents[2]), report=saved["runId"])

    def explain(**args):
        if "plan_check_index" in inspect.signature(client.design_diagnose).parameters:
            keys = {"planCheckIndex": "plan_check_index", "pageRef": "page_ref", "problemRef": "problem_ref"}
            return client.design_diagnose(**scope, view="explain", section="flow",
                                          **{keys.get(k, k): v for k, v in args.items()})
        return client.call("design_diagnose", **scope, view="explain", section="flow", **args)

    def detail(index):
        selector = dict(trial=trial["id"], planCheckIndex=index, limit=5 if name in ("Ring", "Buffer") else 100)
        first = page = explain(**selector)
        rows = list(page["flow"])
        while page.get("next") is not None:
            page = explain(**selector, pageRef=first["pageRef"], offset=page["next"])
            assert page["pageRef"] == first["pageRef"]
            rows.extend(page["flow"])
        assert len(rows) == page["total"]
        assert all(r["trial"] == trial["id"] and r["planCheckIndex"] == index for r in rows)
        return rows

    references = {}

    def original(row):
        ref = row["evidenceRef"]
        if ref not in references:
            reply = client.trace_read(**scope, view="evidence", evidence_ref=ref)
            assert reply["verified"] and reply["trial"] == trial["id"]
            record, = reply["records"]
            path = reply["recordKind"]
            source = history[path.split(".")[1]] if path.startswith("history.") else observed[path]
            assert record in source, path
            references[ref] = record
        return references[ref]

    page = explain()
    assert page["verified"] and page["verdict"] == saved["status"]
    overview = {r["planCheckIndex"]: r for r in page["flow"]}
    index = {"Ring": 0, "Buffer": 0, "QuickOrder": 6, "OneForm": 9, "FirstDelivery": 6}[name]
    rows = detail(index)
    head = rows[0]
    assert head == overview[index]
    assert original(head["cut"])["gt"] == head["deadlineGt"]
    legs = [r for r in rows if r["kind"] == "TRANSFER"]
    result = dict(runId=saved["runId"], verdict=page["verdict"], planCheckIndex=index,
                  deadlineGt=head["deadlineGt"], transfers=len(legs), missing=head.get("missing", []))
    if name in ("Ring", "Buffer"):
        assert not head.get("missing")
        assert original(head["request"])["count"] == (1 if name == "Ring" else 7)
        for leg in legs:
            a, b = original(leg["previous"]), original(leg)
            assert a["to"] == b["from"] and a["toInstance"] == b["fromInstance"]
            assert b["gt"] - a["gt"] == leg["elapsedGt"] and a["seq"] < b["seq"]
        for wait in (r for r in rows if r["kind"] == "WAIT"):
            assert original(wait)["reason"] == wait["reason"] and not wait["confirmedRejection"]
            assert wait["throughGt"] <= head["deadlineGt"]
        for pos in head["lastKnown"]:
            event = original(pos)
            assert pos["holder"] in (event["from"], event["to"])
        result.update(firstDelivery=head["delivery"]["firstDelivery"], intake=head["delivery"]["intake"],
                      positions=[(p["holder"], p["minimum"], p["maximum"]) for p in head["lastKnown"]],
                      elapsedGt=[r["elapsedGt"] for r in legs])
        for bad in (dict(planCheckIndex=0), dict(problemRef="p"), dict(trial=trial["id"], planCheckIndex=1,
                     pageRef=page["pageRef"], offset=1), dict(trial="unknown")):
            try:
                explain(**bad)
            except error:
                continue
            raise AssertionError(bad)
    if name == "Ring":
        assert head["delivery"]["firstDelivery"] == {"minimum": 1, "maximum": 1}
        assert head["delivery"]["intake"] == sum(r.get("crossing") == "ENTER" for r in legs) > 1
        assert head["lastKnown"][0]["holder"] == legs[-1]["to"]
        assert head["delivery"]["inTarget"]["maximum"] == overview[1]["inventory"]["quantity"] == 0
    elif name == "Buffer":
        assert head["firstShortfallGt"] == head["deadlineGt"] == 12 and head["checkStatus"] == "FAIL"
        assert head["interruption"]["status"] == "NOT_ESTABLISHED"
        assert head["delivery"]["inTransit"]["minimum"] == overview[1]["inventory"]["quantity"] == 6
        assert head["delivery"]["firstDelivery"]["maximum"] == 1
        assert sum(r["count"] for r in legs) == 1 and all(r["gt"] <= 12 for r in legs)
        later = detail(2)
        assert later[0]["checkStatus"] == "PASS" and later[0]["delivery"]["firstDelivery"]["minimum"] == 7
        assert len([r for r in later if r["kind"] == "TRANSFER"]) == 7
        result.update(shortfallGt=head["firstShortfallGt"], allArrivedGt=original(later[0]["lastMovement"])["gt"])
    elif name == "OneForm":
        gaps = [original(r) for r in rows if r["kind"] == "GAP"]
        assert gaps == history["gaps"] and [r["gt"] for r in gaps] == [873, 934]
        assert all(not (r.get("previous", {}).get("gt", 934) < 934 <= r["gt"]) for r in legs)
        assert original(head["inventory"])["quantity"] == 1 and "BATCH_MAPPING_INCOMPLETE" in head["missing"]
        result.update(gaps=[r["reason"] for r in gaps])
    elif name == "QuickOrder":
        ambiguous = [r for r in legs if r.get("timingMissing") == "ORIGIN_NOT_UNIQUE"]
        assert ambiguous and all("elapsedGt" not in r for r in ambiguous)
        assert "NO_OPERATION_READBACK" in head["missing"]
        original(ambiguous[0])
        result.update(unpairedLegs=len(ambiguous))
    else:
        assert 1 not in overview and 3 not in overview
        batches = {r["batch"] for r in rows if r["kind"] == "BATCH"}
        assert head["inventory"]["quantity"] == 125 and len(batches) == head["batchCount"] == 31
        assert batches == {r["batch"] for r in history["events"] if r["kind"] == "drop" and r["item"] == "minecraft:iron_ingot"}
        original(head["inventory"])
        result.update(iron=head["inventory"]["quantity"], batches=len(batches))
    result.update(referencesRead=len(references))
    return result


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("kit", type=Path)
    ap.add_argument("work", type=Path)
    ap.add_argument("--classes", type=Path)
    ap.add_argument("--serve", action="store_true")
    args = ap.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client, RslError
    cp = [str(kit / "tools/lib/*")]
    if args.classes:
        cp.insert(0, str(args.classes.resolve()))
    java = Path(os.environ.get("JAVA_HOME", "")) / "bin" / ("java.exe" if os.name == "nt" else "java")
    command = [java if java.is_file() else "java", "-Xmx1200m", "-XX:ActiveProcessorCount=2",
               "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(cp), "dev.rsl.tools.Main"]
    results = dict(kit=kit.name, transport="serve" if args.serve else "MCP", overlay=bool(args.classes), members={})
    with TemporaryDirectory(dir=work) as temp:
        scratch = Path(temp)
        os.environ.update(RSL_HOME=str(kit), RSL_LIBRARY=str(kit / "library"), TEMP=temp, TMP=temp,
                          RSL_STATE_HOME=str(scratch / "state"), RSL_JOBS=str(scratch / "jobs"))
        with Client(command, cwd=scratch, mcp=not args.serve) as client:
            for name, folder in cases(work, scratch):
                results["members"][name] = verify(client, name, folder, RslError)
                print(name, results["members"][name], flush=True)
    suffix = "-overlay" if args.classes else ""
    (work / f"flow-{results['transport']}{suffix}.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
