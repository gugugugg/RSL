"""Cross-check V3 SDK pages against their own trial reports and original electrical observations."""
import argparse
import io
import json
import mmap
from pathlib import Path
import re


def read(path):
    with path.open("rb") as f:
        return json.load(f)


def records(path, key):
    """Read one array from the single-trial fixture without materializing the event history."""
    with path.open("rb") as f:
        with mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as data:
            trials = re.search(br'"trials"\s*:\s*\[', data)
            array = re.compile(rb'"' + key.encode() + rb'"\s*:\s*\[').search(data, trials.end())
            f.seek(array.end())
        with io.TextIOWrapper(f, "utf-8") as text:
            buf, pos = text.read(65536), 0
            decode = json.JSONDecoder().raw_decode
            while True:
                while pos < len(buf) and buf[pos] in " \n\r\t,":
                    pos += 1
                if pos < len(buf) and buf[pos] == "]":
                    return
                try:
                    record, pos = decode(buf, pos)
                except json.JSONDecodeError:
                    more = text.read(65536)
                    if not more:
                        raise
                    buf, pos = buf[pos:] + more, 0
                else:
                    yield record


def pick(row, *fields):
    return {k: row[k] for k in fields if k in row}


def portable(value):
    if isinstance(value, dict):
        return {k: portable(v) for k, v in value.items() if k != "evidenceRef"}
    if isinstance(value, list):
        return [portable(v) for v in value]
    return value


def lock_evidence(path, report, rows):
    coverage, = report["sampleCoverage"]
    assert coverage["complete"] and coverage["eventStreamComplete"]
    samples = list(records(path, "samples"))
    assert len(samples) == report["history"]["trials"][0]["samples"]
    at = {(s["gt"], s["phase"]): s["values"] for s in samples}
    changes = []
    count = 0
    for event in records(path, "events"):
        count += 1
        assert event["seq"] == count
        if event["kind"] == "power" and event.get("port") in ("busy", "request", "clk", "ack", "marker", "held"):
            if bool(event["before"]) != bool(event["after"]):
                changes.append(pick(event, "seq", "gt", "phase", "port", "before", "after"))
    assert count == report["history"]["trials"][0]["events"]
    request, release = [x["gt"] for x in changes if x["port"] == "request"][:2]
    assert at[request, "pre"]["busy"] and not at[request, "pre"]["request"]
    assert at[request, "post"]["busy"] and at[request, "post"]["request"]
    edges = [r for r in rows if r["kind"] == "edge" and request <= r["gt"] < release]
    for e in edges:
        assert e["status"] == "MATCH" and e["receivedInputs"]["request"]
    blocked = [r for r in edges if r["receivedInputs"]["busy"]]
    accepted = next(r for r in edges if not r["receivedInputs"]["busy"])
    assert blocked and all(r["gt"] < accepted["gt"] and not r["observed"]["ack"] for r in blocked)
    assert accepted["observed"]["ack"] and accepted["observed"]["marker"]
    ack, = [x for x in changes if x["port"] == "ack" and x["gt"] < release]
    assert accepted["gt"] <= ack["gt"] <= accepted["outputSample"]["gt"] and ack["after"] > 0
    assert all(not s["values"]["ack"] for s in samples if s["gt"] < ack["gt"])
    assert all(s["values"]["ack"] for s in samples if ack["gt"] < s["gt"] < release)
    return {"eventCount": count, "sampleCount": len(samples),
            "preRequest": pick(at[request, "pre"], "request", "busy", "ack"),
            "requestGt": request, "releaseGt": release,
            "changes": [x for x in changes if x["gt"] <= release and (x["port"] != "clk" or x["after"])],
            "blockedGt": [r["gt"] for r in blocked], "firstLegalGt": accepted["gt"],
            "firstValidAt": accepted["outputSample"], "firstAck": ack, "ackRisesBeforeRelease": 1}


def receiver_evidence(report, rows):
    assert all(check["status"] == "PASS" for check in report["checks"])
    requests = [r for r in rows if r["kind"] == "drive" and r["port"] == "beat" and r["request"]["strength"] > 0]
    assert len(requests) == 2 and all(r["paired"] and r["arrivalMatches"] for r in requests)
    clocks = [r for r in rows if r["kind"] == "receiverEdge"]
    assert len(clocks) == 4 and all(r["edge"]["gt"] == r["gt"] for r in clocks)
    return {"valueChecksPassed": True,
            "drive": [{"requestedGt": r["request"]["requestedGt"], "actionIndex": r["actionIndex"],
                       "server": pick(r["server"], "gt", "phase", "seq", "actionSeq"),
                       "portEdge": pick(r["transitions"][0], "gt", "seq", "phase")} for r in requests],
            "received": [{"clock": r["receiver"]["clock"], "boundary": pick(r, "gt", "phase"),
                          "edge": pick(r["edge"], "gt", "seq", "phase", "before", "after", "world"),
                          **pick(r, "sampledInputs", "outputsStatus")} for r in clocks]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--native-kit", required=True)
    parser.add_argument("--reader-kit", required=True)
    args = parser.parse_args()
    work = args.work
    labels = ("mail", "onTime", "late", "swap", "wire", "locked", "gap")
    raw, reports, summary, rows, ids = {}, {}, {}, {}, {}
    for label in labels:
        src = raw[label] = read(work / (label + ".json"))
        report = reports[label] = read(Path(src["report"]))
        folder = "gap-view" if label == "gap" else "views"
        view = read(work / folder / (src["runId"] + ".json"))
        assert view["verified"] and view["runId"] == report["runId"] == src["runId"]
        assert view["verdict"] == report["status"] == src["status"]
        s = summary[label] = view["comparisonSummary"]
        rows[label] = view["rows"]
        active = [row for row in rows[label] if row["kind"] == "drive"]
        assert all(r["paired"] and r["actionIndex"] == r["readback"]["actionIndex"] == r["server"]["actionIndex"]
                   and r["readback"]["requestSeq"] == r["server"]["seq"] for r in active)
        assert s["observationPlan"]["status"] == "VERIFIED"
        ids[label] = {**pick(view, "runId", "test", "verdict", "total"),
                      **pick(report, "specId", "candidateId"), **pick(src, "advancedGt"),
                      "verifiedActions": len(active), "traceRead": len(view["traces"]),
                      "comparison": s["status"], "plan": s["observationPlan"]["status"]}
    assert [ids[k]["verdict"] for k in labels] == ["PASS", "PASS", "FAIL", "ERROR", "FAIL", "PASS", "INCONCLUSIVE"]
    assert summary["mail"]["status"] == summary["locked"]["status"] == "MATCH"
    assert len({ids[k]["runId"] for k in labels[:-1]}) == 6
    for k in ("wire", "swap", "gap"):
        assert ids[k]["specId"] == ids["mail"]["specId"]
        assert raw[k]["control"]["sourceRunId"] == ids["mail"]["runId"]
        assert summary[k]["candidateModelId"] == summary["mail"]["candidateModelId"]
        assert summary[k]["frozenModelId"] == summary["mail"]["frozenModelId"]
    out = {"nativeKit": args.native_kit, "readerKit": args.reader_kit, "nativeExecutions": len(labels) - 1,
           "advancedGt": sum(ids[k]["advancedGt"] for k in labels[:-1]), "runs": ids}
    heads = summary["swap"]
    first, missed = heads["firstDifference"], heads["firstArrivalDifference"]
    assert first["difference"] == "SERVER_TARGET" and first["arrivalMatches"]
    assert missed["request"]["value"] and not missed["sample"] and not missed["contact"]
    assert reports["swap"]["diagnostics"][0]["code"] == "DRIVE_MISMATCH"
    fields = ("gt", "stage", "request", "readback", "server", "driver", "contact", "sample", "arrivalMatches", "difference")
    out["misroute"] = {"control": raw["swap"]["control"], "diagnostic": "DRIVE_MISMATCH",
                       "firstWrongTarget": pick(first, *fields), "firstIncorrectLevel": pick(missed, *fields)}
    shift = {k: receiver_evidence(reports[k], rows[k]) for k in ("onTime", "late")}
    violation = summary["late"]["firstTimingViolation"]
    assert violation["finding"]["code"] == "SETUP"
    for k in ("onTime", "late"):
        assert summary[k]["firstUnresolved"]["reason"] == "REQUIRES_SINGLE_ROOT_CLOCK"
    last = [shift[k]["received"][-1]["edge"] for k in ("onTime", "late")]
    assert last[0]["gt"] == last[1]["gt"] + 1 and last[1]["seq"] == violation["observedEdge"]["seq"]
    out["receiverShift"] = {**shift, "firstViolation": pick(violation, "clock", "windowGt", "gt", "phase", "finding"),
                            "modelGap": summary["late"]["firstUnresolved"]["reason"]}
    wire = summary["wire"]
    wrong, check = wire["firstEdgeDifference"], wire["firstCheckpointDifference"]
    only_bit, = wrong["differences"]
    assert only_bit["port"] == check["port"] == "held"
    assert check["expected"] == check["ideal"] == check["candidateOnReceived"] == check["frozenOnReceived"]
    assert check["observed"] != check["expected"] and wrong["changedInputs"] == []
    assert wrong["gt"] == wire["firstTimingViolation"]["gt"] < check["gt"]
    assert ids["wire"]["candidateId"] != ids["mail"]["candidateId"]
    out["wiring"] = {"control": raw["wire"]["control"], **pick(wire, "candidateModelId", "frozenModelId"),
                     "firstValidDifference": pick(wrong, "gt", "phase", "edge", "receivedInputs", "observed", "differences"),
                     "firstCheckDifference": pick(check, "gt", "phase", "port", "expected", "ideal", "candidateOnReceived",
                                                  "frozenOnReceived", "observed", "previousMatch")}
    out["locked"] = lock_evidence(Path(raw["locked"]["report"]).with_name("observations.json"),
                                  reports["locked"], rows["locked"])
    gap = summary["gap"]
    cut = raw["gap"]["control"]["removed"]
    bounds = gap["firstEventGap"]
    assert ids["gap"]["runId"] == ids["mail"]["runId"] and not raw["gap"]["control"]["newNativeExecution"]
    assert cut["beforeSeq"] == bounds["before"]["seq"] and cut["afterSeq"] == bounds["after"]["seq"]
    assert cut["seq"] == bounds["missingSeq"]["from"] == bounds["missingSeq"]["through"]
    assert gap["counts"]["different"] == 0 and gap["status"] == "PARTIAL"
    for r in rows["gap"]:
        if r["kind"] in ("edge", "checkpoint") and r["gt"] >= bounds["gt"]:
            assert "candidateOnReceived" not in r and "frozenOnReceived" not in r
    out["missingEvent"] = {"control": raw["gap"]["control"], "firstEventGap": bounds,
                           "firstUnresolved": gap["firstUnresolved"], "counts": gap["counts"],
                           "computedEdges": sum("candidateOnReceived" in r for r in rows["gap"] if r["kind"] == "edge")}
    reread = read(work / "reread.json")
    assert reread["runId"] == ids["wire"]["runId"] and reread["sameSummaryRowsAndTraces"] and reread["restored"]
    out["sourceChange"] = reread
    args.output.write_text(json.dumps(portable(out), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print({"nativeExecutions": out["nativeExecutions"], "advancedGt": out["advancedGt"],
           "traceReads": sum(record["traceRead"] for record in ids.values()), "reread": reread["sameSummaryRowsAndTraces"]})


if __name__ == "__main__":
    main()
