"""Rejudge the original observations and verify the stored split stream. This never starts Minecraft."""
import argparse
import base64
from collections import Counter
import gzip
import io
import json
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

from compare import Stream, blueprint, compare, load
from preview import save
from worlds import receiver


def verify_electrical(raw, path):
    with io.TextIOWrapper(io.BytesIO(raw), encoding="utf-8-sig") as f:
        data = Stream(f)
        for name in data.fields():
            if name == "logicTrace":
                internal = data.value()["internal"]
            elif name == "trials":
                data.take("[")
                trial = {}
                for key in data.fields():
                    if key in ("warmup", "nativeT0", "events"):
                        trial[key] = data.value()
                    else:
                        data.skip()
                data.take("]")
            else:
                data.skip()
    wire = base64.b64decode(internal["payload"], validate=True)
    copy = path / "internal-events.jsonl.gz"
    if copy.is_file():
        assert wire == copy.read_bytes()
    assert internal["setupGtOffset"] == -trial["warmup"]
    public = trial["events"]
    assert [r["seq"] for r in public] == list(range(1,len(public)+1))
    last, prev = -trial["warmup"], 0
    types = Counter()
    with gzip.GzipFile(fileobj=io.BytesIO(wire)) as source:
        for line in source:
            event = json.loads(line)
            i = event["publicSeq"]
            t = event["gt"] + (internal["setupGtOffset"] if event["stage"] == "setup" else 0)
            assert prev <= i <= len(public) and last <= t
            assert event["nativeTime"] - trial["nativeT0"] == t
            assert (i == 0 or public[i-1]["gt"] <= t) and (i == len(public) or public[i]["gt"] >= t)
            types[event["kind"]] += 1
            prev, last = i, t
    assert sum(types.values()) == internal["count"]
    return dict(publicEvents=len(public), internalEvents=internal["count"], byKind=dict(types),
                compressedBytes=len(wire), setupGtOffset=internal["setupGtOffset"],
                orderedWithinPublicEvents=True, nativeTimeMatches=True)


def layout(path):
    meta = blueprint(path / "candidate.rsbp")["metadata"]
    logic = meta["logic"]
    model = meta["logicContracts"][0]
    result = {k: logic[k] for k in ("implementation","estimatedRequiredGt","timingGt")}
    result["planes"] = logic.get("planes",1)
    result["inputDelayGt"] = logic.get("inputDelayGt",0)
    result["receivers"] = [dict(name=model["gates"][reg["old"]]["name"],
                              feedbackGt=reg["estimatedFeedbackGt"], readGt=reg["readGt"], at=reg["storage"])
                           for reg in logic["registers"]]
    result["slowestFeedbackGt"] = max(r["feedbackGt"] for r in result["receivers"])
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("kit", type=Path)
    p.add_argument("worlds", type=Path)
    p.add_argument("out", type=Path)
    args = p.parse_args()
    launcher = args.kit.resolve() / ("rsl.bat" if os.name == "nt" else "rsl")
    folder = args.worlds.resolve()
    summary = {}
    for name, job in load(folder / "results.json").items():
        run = folder / "trials" / job["runId"]
        report = load(run / "report.json")
        test = ET.parse(run / "gametest.xml")
        assert any("rsl_tests_measurement" in x.get("name","") for x in test.iter("testcase"))
        assert not list(test.iter("failure")) and not list(test.iter("error"))
        cmd = [str(launcher), "test", "--report", str(run / "report.json"), "--json"]
        repeat = json.loads(subprocess.run(cmd, stdout=subprocess.PIPE).stdout)
        fields = ("runId","specId","profileId","candidateId","status","checks","diagnostics","obligations")
        for key in fields:
            if repeat.get(key) != report[key]:
                raise AssertionError((name, key, repeat.get("message")))
        row = dict(status=report["status"], originalGt=report["advancedGt"], replayEqual=list(fields))
        assert row["status"] == job["status"]
        original = (run / "observations.json").read_bytes().rstrip()
        with gzip.open(run / "history.rsev") as f:
            assert original in f.read()
        row["identicalArchivedObservations"] = True
        if job["split"]:
            row["electrical"] = verify_electrical(original, run)
        del original
        if (folder/name/"preview.json").is_file():
            row["layout"] = layout(run)
            result = compare(load(folder/name/"preview.json"), run)
            assert "evidenceGap" not in result["classification"] and result["counts"] == job["counts"]
            assert result == load(folder/name/"comparison.json")
            row["comparisonReproduced"] = True
        else:
            assert receiver(run, report) == load(folder/name/"receiver.json")
            row["receiverReproduced"] = True
        summary[name] = row
        print(name, row["status"], "unchanged", row.get("electrical",{}).get("internalEvents",""), flush=True)
        save(args.out, summary)


if __name__ == "__main__":
    main()
