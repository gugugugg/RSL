"""Read-only checks for the runtime extracts and, optionally, the original run directory."""
from pathlib import Path
import gzip
import json
import sys

FILE = Path(__file__).with_name("kit01.json")
FAULTS = FILE.with_name("interruptions.json")
SETTLEMENT = FILE.with_name("settlement.json")


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def pick(row, *keys):
    return {k: row[k] for k in keys if k in row}


def ledger(folder):
    state = load(folder / "state.json")
    events, calls = [], []
    for line in (folder / "events.jsonl").read_text(encoding="utf-8-sig").splitlines():
        row = json.loads(line)
        data = row["data"]
        if row["kind"] == "request":
            calls.append([row["attempt"], data["operation"]])
        kind = data.get("event")
        if kind not in {"allocated", "trial_started", "settled", "stopping_after_world"}:
            continue
        event = dict(seq=row["seq"], event=kind, attempt=row["attempt"])
        if kind in {"allocated", "settled"}:
            ticket = data["allocation"]
            event.update(pick(ticket, "runId", "trialIndex", "amount"), allocation=ticket["id"])
            event.update(pick(data, "actual"), allocated=data["progress"]["allocated"])
        else:
            event.update(pick(data, "runId", "trialIndex", "allocation", "trial"))
        events.append(event)
    return dict(jobId=state["jobId"], calls=calls, events=events, status=state["status"],
                simulationGt=state["budget"]["counts"]["SIMULATION"], allocated=state["budget"]["allocated"])


def member(folder):
    timer = load(folder / "timing.json")
    ticket = load(folder / "reservation.json")
    result = pick(ticket, "runId", "rootJobId", "attempt", "specId", "planId", "reservedGt")
    result.update(pick(timer, "mode", "sealed", "offsetNs", "observationBytes", "archiveBytes", "indexBytes"))
    result["trials"] = []
    for row in timer["trials"]:
        native = row["native"]
        child = folder
        if len(ticket["allocations"]) > 1:
            child = folder / "trials" / str(row["trialIndex"]) / result["runId"]
        usage = load(child / "tick-usage.json")
        assert usage["receipt"] == ticket and usage["trialIndex"] == row["trialIndex"]
        assert usage["tickUsage"] == row["tickUsage"]
        assert load(child / "execution.json") == row["execution"]
        assert load(child / "native-timing.json") == native
        step = pick(row, "trial", "trialIndex", "preparedReuse", "fullDecodes", "observationBytes", "offsetNs")
        step.update(pick(usage["tickUsage"][0], "setupGt", "timelineGt", "teardownGt", "advancedGt"))
        step.update(pick(row["execution"], "serverEndTicks", "levelTicks", "peakSampledHeapBytes"))
        step.update(pick(native, "processId", "processReadBytes", "processWriteBytes", "processPeakResidentBytes"))
        step["nativeOffsetNs"] = native["offsetNs"]
        result["trials"].append(step)
    if timer["sealed"]:
        report = load(folder / "report.json")
        original = load(folder / "observations.json")
        with gzip.open(folder / "history.rsev", "rt", encoding="utf-8") as compressed:
            archive = json.load(compressed)
        assert archive["observations"] == original and archive["index"] == report["history"]
        assert original["receipt"] == ticket and report["runId"] == original["runId"] == timer["runId"]
        assert report["advancedGt"] == load(folder / "tick-usage.json")["advancedGt"]
        result.update(pick(report, "test", "status", "advancedGt", "semanticRevision", "level"))
        result["archiveFormat"] = archive["index"]["format"]
        if "branch" in report:
            branch = report["branch"]
            assert branch == archive["branch"] == load(folder / "branch.json")
            result["branch"] = pick(branch, "parentRunId", "trial", "at", "phase", "mode", "attemptedLevel",
                                    "recoveryStatus", "comparison", "inheritVerdict", "firstDifference")
            if "checkpoint" in branch:
                result["branch"]["checkpoint"] = pick(branch["checkpoint"], "applied", "cursorVerified")
            if "snapshotAttempt" in report:
                assert report["snapshotAttempt"] == load(folder / "snapshot-attempt.json")
                result["snapshotAttemptRunId"] = report["snapshotAttempt"]["runId"]
    else:
        assert not (folder / "report.json").exists() and not (folder / "trials/1").exists()
    return result


def extract(root):
    rack = root / "release/examples/retake"
    rig = root / "two"
    base, replay, multi = [load(root / name) for name in ("basis.json", "recovery.json", "two-results.json")]
    cancel = load(root / "cancel/summary.json")
    snapshots = [rack / "out/runs" / base["runId"] / "history/0/pre-2.rssp", root / "delayed-copy.rssp"]
    planned = [next(iter(load(file)["worlds"].values()))["blockTicks"][0]["remaining"] for file in snapshots]
    jobs = [ledger(rack / ".rsl/jobs" / base["jobId"]), ledger(rig / ".rsl/jobs" / multi["jobId"]),
            ledger(root / "cancel/jobs" / cancel["jobId"])]
    members = [member(rack / "out/runs" / row["runId"]) for row in (base, replay["snapshotAttempt"], replay)]
    members.extend([member(rig / "out/runs" / multi["runId"]), member(next((root / "cancel/runs").glob("run-*")))])
    offline = load(root / "audit/audit.json")
    audit = pick(offline, "count", "trials", "status", "observationsEqual", "archiveEqual", "sourceUnchanged",
                 "unknownRequiredEventRejected", "duplicateChargeIgnored", "misboundRejected", "conflictingChargeRejected")
    for key in ("budget", "resume", "cancelled", "lowLimit"):
        audit[key] = pick(offline[key], "used", "allocated", "remaining", "reservations")
    return dict(build="kit01", semanticRevision="rsl-1.0-draft.2", directEngine=True, tier1=True,
                snapshotRemainingGt=planned, jobs=jobs, members=members,
                cancellation=pick(cancel, "sealedCount", "unfinishedCount", "complete", "verdictReason"),
                offlineReceiptInjection=audit)


def check(data):
    base, failed, retry, multi, partial = data["members"]
    assert data["snapshotRemainingGt"] == [4, 6]
    assert len({row["runId"] for row in data["members"]}) == 5
    assert [row["status"] for row in (base, failed, retry, multi)] == ["PASS", "FAIL", "PASS", "PASS"]
    assert failed["branch"]["checkpoint"] == dict(applied=True, cursorVerified=True)
    assert failed["branch"]["attemptedLevel"] == "L3" and failed["branch"]["comparison"] == "DIVERGED"
    diff = failed["branch"]["firstDifference"]
    assert [diff[k]["gt"] for k in ("expected", "observed")] == [6, 8]
    assert retry["level"] == "L2" and retry["branch"]["comparison"] == "MATCH"
    assert retry["snapshotAttemptRunId"] == failed["runId"]
    assert [t["preparedReuse"] for t in multi["trials"]] == [False, True]
    assert len({t["processId"] for t in multi["trials"]}) == 2
    assert [t["advancedGt"] for t in multi["trials"]] == [14, 13]
    assert not partial["sealed"] and len(partial["trials"]) == 1
    assert data["cancellation"] == dict(sealedCount=0, unfinishedCount=1, complete=False, verdictReason="INCOMPLETE")
    for item in data["members"]:
        for trial in item["trials"]:
            assert trial["fullDecodes"] == 1
            assert trial["advancedGt"] == sum(trial[k] for k in ("setupGt", "timelineGt", "teardownGt"))
        if item["sealed"]:
            assert item["advancedGt"] == sum(trial["advancedGt"] for trial in item["trials"])
            stamps = item["offsetNs"]
            assert stamps["judged"] <= stamps.get("recoveryCompared", stamps["judged"]) <= stamps["compressionStart"]
            assert stamps["compressionStart"] <= stamps["compressed"] <= stamps["indexed"] <= stamps["reportReady"]
    for job, expected in zip(data["jobs"], (72, 27, 14)):
        active, started, total = {}, set(), 0
        for e in job["events"]:
            key = (e["runId"], e["attempt"], e["trialIndex"], e.get("allocation"))
            if e["event"] == "allocated":
                assert key not in active
                active[key] = e["amount"]
            elif e["event"] == "trial_started":
                assert key in active and key not in started
                started.add(key)
            elif e["event"] == "settled":
                assert 0 <= e["actual"] <= active.pop(key)
                assert key in started or e["actual"] == 0
                total += e["actual"]
            if "allocated" in e:
                assert e["allocated"] == sum(active.values())
        assert not active and job["allocated"] == 0 and total == job["simulationGt"] == expected
    audit = data["offlineReceiptInjection"]
    assert audit["budget"] == audit["resume"]
    assert (audit["budget"]["used"], audit["budget"]["allocated"], audit["budget"]["remaining"]) == (44, 44, 912)
    assert [ticket["trialIndex"] for ticket in audit["budget"]["reservations"].values()] == [1]
    assert audit["cancelled"]["allocated"] == audit["lowLimit"]["allocated"] == audit["lowLimit"]["used"] == 0
    assert all(audit[key] for key in ("duplicateChargeIgnored", "misboundRejected", "conflictingChargeRejected",
                                      "unknownRequiredEventRejected", "observationsEqual", "archiveEqual", "sourceUnchanged"))


def interruptions(root):
    cases = {}
    for kind in ("site", "missing", "short", "archive"):
        native = kind == "site"
        if native:
            folder = root / "site-review"
        else:
            candidates = [f.parent for f in root.glob(f"abort-{kind}-*/summary.json")]
            folder = max(candidates, key=lambda p: load(p / "summary.json")["job"]["endedEpochMs"])
        summary = load(folder / "summary.json")
        details = load(folder / ("job.json" if native else "result.json"))["result"]
        account = ledger(folder / "jobs" / summary["jobId"])
        run_id = account["events"][0]["runId"]
        run = root / "site-v3/out/runs" / run_id if native else folder / "runs" / run_id
        timer = load(run / "timing.json")
        assert not (run / "report.json").exists() and not timer["sealed"]
        assert timer["runId"] == run_id and account["allocated"] == summary["root"]["budget"]["allocated"]
        assert account["simulationGt"] == summary["job"]["simulationTicks"]
        case = pick(summary, "attempt", "sealedCount", "unfinishedCount", "complete", "verdict", "verdictReason")
        case.update(pick(details, "status", "code", "stage", "responsibility", "accountingStatus"))
        case.update(runId=run_id, ledger=account, published=False, exitCodes=[t["exitCode"] for t in timer["trials"]])
        if native:
            child = run / "trials/0" / run_id
            assert details["site"] == load(run / "site.json") == load(child / "site.json")
            assert details["usage"] == load(child / "tick-usage.json")
            assert details["usage"]["receipt"] == load(run / "reservation.json")
            assert not (run / "trials/1").exists()
            case.update(pick(details, "trialIndex", "trial", "candidateId", "planId", "specId"))
            case["semanticRevision"] = load(run / "scenario.json")["dependencies"]["semanticRevision"]
            failed = next(check for chunk in details["site"]["chunks"] for check in chunk["checks"]
                          if check["status"] == "FAIL")
            case["condition"] = pick(failed["rule"]["source"], "text", "worldPoint", "matches")
        elif kind == "archive":
            assert (run / "report.json.partial").is_dir() and (run / "history.rsev").is_file()
            assert "indexed" in timer["offsetNs"] and "reportReady" not in timer["offsetNs"]
            case["failureAt"] = "report.json.partial"
        else:
            bill = run / "trials/1" / run_id / "tick-usage.json"
            assert bill.exists() == (kind == "short")
            if bill.exists():
                assert bill.read_text(encoding="utf-8").strip() == '{"receipt":'
            case["pending"] = summary["job"]["firstReservation"]
            case["retry"] = load(folder / "retry.json")["code"]
        cases[kind] = case
    imported = load(root / "import-results.json")
    explained = load(root / "explain-results.json")
    for item in imported + explained:
        item["bundle"] = {"old-from prior": "legacyGroup", "old-legacy-branch": "legacyRestore",
                          "old-recovered-target": "restoreWithBranchFile"}[item["bundle"]]
    reviewed = []
    for report in load(root / "v3-single.json"):
        member_result = pick(report, "runId", "status", "revision")
        member_result["rejectedWhenMissing"] = [k[7:] for k, v in report.items() if k.startswith("missing") and v == "rejected"]
        reviewed.append(member_result)
    controls = load(next(root.glob("dispatch-review-*/review.json")))
    return dict(nativeKit02=cases.pop("site"), offlineReplay=cases, imports=imported,
                controls=pick(controls, "historyOnly", "divergent", "drop-branch", "write-match", "crossProjectRestoreRejected"),
                explainKit03=explained, membersKit03=reviewed)


def check_interruptions(data):
    site = data["nativeKit02"]
    assert (site["code"], site["responsibility"], site["trialIndex"]) == ("SITE_FAIL", "environment", 0)
    assert site["condition"]["worldPoint"]["x"] == -33 and not site["condition"]["matches"]
    assert site["semanticRevision"] == "rsl-1.0-draft.3"
    for kind, case in {"site": site, **data["offlineReplay"]}.items():
        assert not case["published"] and not case["complete"] and case.get("verdict") is None
        assert (case["sealedCount"], case["unfinishedCount"], case["verdictReason"]) == (0, 1, "EXECUTION_ERROR")
        reserved, started, charged = {}, [], 0
        job = case["ledger"]
        for row in job["events"]:
            assert (row["attempt"], row["runId"]) == (case["attempt"], case["runId"])
            key = (row["allocation"], row["trialIndex"])
            if row["event"] == "allocated":
                assert key not in reserved
                reserved[key] = row["amount"]
            elif row["event"] == "trial_started":
                assert key in reserved
                started.append(row["trialIndex"])
            elif row["event"] == "settled":
                assert 0 <= row["actual"] <= reserved.pop(key)
                charged += row["actual"]
        assert (charged, sum(reserved.values())) == (job["simulationGt"], job["allocated"])
        if kind == "site":
            assert started == [0] and charged == 0 and not reserved
        elif kind == "archive":
            assert started == [0, 1] and charged == 27 and not reserved
            assert case["code"] == "ENGINE_ARCHIVE_FAILED" and case["responsibility"] == "engine"
        else:
            assert started == [0, 1] and charged == 14 and case["exitCodes"] == [0, 23]
            assert case["code"] == "ENGINE_INTERRUPTED" and case["responsibility"] == "engine"
            assert case["retry"] == case["accountingStatus"] == "PENDING_ACCOUNTING"
            assert reserved == {(case["pending"]["id"], 1): 13}
    group = next(item for item in data["imports"] if "withheldMember" in item)
    assert (group["status"], group["withheldMember"]) == ("PASS", "HISTORICAL")
    assert group["groupRevision"] == group["memberRevision"] == "SEMANTIC_REVISION"
    assert group["memberTest"] == group["memberCandidateRevision"] == "GROUP_MISMATCH"
    controls = data["controls"]
    assert controls["historyOnly"] == "HISTORICAL" and controls["crossProjectRestoreRejected"]
    assert controls["divergent"] == dict(status="INCONCLUSIVE", recoveryStatus="FAIL", observationStatus="PASS")
    assert controls["drop-branch"] == controls["write-match"] == "BRANCH_MISMATCH"
    assert len(data["explainKit03"]) == 4 and len(data["membersKit03"]) == 2
    for item in data["explainKit03"]:
        assert item["verified"] and item["remove"] == item["change"] == "BRANCH_MISMATCH"
        origin = next(record for record in data["imports"] if record["runId"] == item["runId"] and record["bundle"] == item["bundle"])
        assert item["verdict"] == origin["status"] and item["recoveryStatus"] == origin["recoveryStatus"]
    for item in data["membersKit03"]:
        assert item["status"] == "PASS" and item["revision"] == "rsl-1.0-draft.3"
        assert set(item["rejectedWhenMissing"]) == {"semanticRevision", "candidateRevision", "planId", "test"}


def settlement(root):
    cases = {}
    for kind in ("conflict", "offset", "execution", "candidate", "design", "profile", "successMissing",
                 "exitConflict", "meterOnly", "rawOnly", "shortObs"):
        folder = max((p.parent for p in root.glob(f"abort-{kind}-*/summary.json")),
                     key=lambda p: load(p / "summary.json")["job"]["endedEpochMs"])
        summary = load(folder / "summary.json")
        job = summary["job"]
        ledger_data = ledger(folder / "jobs" / summary["jobId"])
        events = ledger_data["events"]
        run_id = events[0]["runId"]
        run = folder / "runs" / run_id
        child = run / "trials" / "1" / run_id
        timing = load(run / "timing.json")
        assert not (run / "report.json").exists() and not timing["sealed"]
        assert [event["trialIndex"] for event in events if event["event"] == "trial_started"] == [0, 1]
        details = load(folder / "result.json")["result"]
        item = pick(details, "code", "responsibility", "accountingStatus")
        item.update(jobId=summary["jobId"], runId=run_id, charged=ledger_data["simulationGt"],
                    pending=ledger_data["allocated"], exit=timing["trials"][1]["exitCode"],
                    published=summary["sealedCount"], unfinished=summary["unfinishedCount"],
                    settled=[e["trialIndex"] for e in events if e["event"] == "settled"])
        assert item["charged"] == job["simulationTicks"]
        assert item["pending"] == summary["root"]["budget"]["allocated"]
        assert summary.get("verdict") is None
        if (folder / "retry.json").exists():
            item["retry"] = load(folder / "retry.json")["code"]
        for key, file in (("meter", "tick-usage.json"), ("observation", "observations.json")):
            src = child / file
            if not src.exists():
                continue
            if kind == "shortObs" and key == "observation":
                assert src.read_text(encoding="utf-8").strip() == '{"receipt":'
                item[key] = "truncated"
                continue
            value = load(src)
            row = value["tickUsage"][0]
            assert load(run / "reservation.json") == value["receipt"] and value["trialIndex"] == 1
            assert row["advancedGt"] == value["advancedGt"] == row["setupGt"] + row["timelineGt"] + row["teardownGt"]
            assert row["startNativeTime"] + row["setupGt"] == row["nativeT0"]
            assert row["startNativeTime"] + row["advancedGt"] == row["endNativeTime"]
            item[key] = pick(row, "advancedGt", "nativeT0")
        cases[kind] = item
    def recent(prefix):
        return max(root.glob(prefix + "-*/checks.json"), key=lambda p: p.stat().st_mtime_ns)

    archive = load(recent("archive-review"))
    batch = recent("batch-review")
    single = batch.parent / "runs" / archive["runId"]
    body = (single / "observations.json").read_bytes()
    assert len(body) == archive["size"]
    assert b',"observations":' + body + b',"branch":' in gzip.decompress((single / "history.rsev").read_bytes())
    altered = recent("archive-review").parent / "changed"
    assert (altered / "observations.json").read_bytes() == body + b" " and not (altered / "history.rsev").exists()
    linked = load(recent("fallback-review"))
    portable = load(recent("roundtrip"))
    for row in portable:
        row["source"] = {"old-recovered-target": "import", "old-legacy-branch": "legacy"}[row["source"]]
    return dict(replay=cases, batch=load(batch), restore=linked, roundtrip=portable,
                receipts=load(root / "latest-members.json"), archive=archive)


def check_settlement(data):
    assert len(data["replay"]) == 11
    for kind, case in data["replay"].items():
        trusted = kind in {"meterOnly", "rawOnly", "shortObs"}
        failure = trusted or kind == "exitConflict"
        assert case["exit"] == (23 if failure else 0)
        assert (case["published"], case["unfinished"]) == (0, 1)
        assert case["code"] == ("ENGINE_INTERRUPTED" if failure else
                                "MISSING_TICK_ACCOUNTING" if kind == "successMissing" else "RECEIPT_MISMATCH")
        assert case["responsibility"] == ("engine" if failure else "evidence")
        if trusted:
            assert (case["charged"], case["pending"], case["settled"]) == (27, 0, [0, 1])
        else:
            assert case["accountingStatus"] == case["retry"] == "PENDING_ACCOUNTING"
            assert (case["charged"], case["pending"], case["settled"]) == (14, 13, [0])
        if kind in {"conflict", "exitConflict"}:
            assert (case["meter"]["advancedGt"], case["observation"]["advancedGt"]) == (12, 13)
        if kind == "offset":
            assert case["meter"]["advancedGt"] == case["observation"]["advancedGt"] == 13
            assert case["meter"]["nativeT0"] == case["observation"]["nativeT0"] + 1
    assert [row["ticks"] for row in data["batch"]] == [27, 13]
    assert [row["caseIndex"] for row in data["batch"]] == [0, 1]
    for row in data["batch"]:
        assert row["archiveMatches"] and row["status"] == "PASS"
        assert row["unbound"] == row["replaceCase"] == row["recoveryMode"] == "BRANCH_MISMATCH"
    raw = data["archive"]
    assert raw["runId"] == data["batch"][1]["runId"] and raw["bytesMatch"] and raw["changedOnlyWhitespace"]
    assert raw["changedIssue"] == "EVIDENCE_MISMATCH" and not raw["changedPublished"]
    assert {row["source"] for row in data["restore"]} == {"local", "legacy", "import"}
    for row in data["restore"]:
        assert row["initial"] == "PASS"
        assert row["removeLink"] == row["changeLink"] == row["changeAttempt"] == "RESTORE_ATTEMPT_MISMATCH"
        if row["source"] == "local":
            assert row["removeBackup"] == "RESTORE_ATTEMPT_MISMATCH"
            assert row["batchLaundering"] == row["relabelMismatch"] == "BRANCH_MISMATCH"
            for name, code in (("report", "RESTORE_ATTEMPT_MISMATCH"), ("observations", "MISSING_RECEIPT"),
                               ("tick-usage", "RECEIPT_MISMATCH"), ("branch", "BRANCH_MISMATCH")):
                assert row[f"parent_{name}.json"] == [code] * 4
    assert {row["source"] for row in data["roundtrip"]} == {"legacy", "import"}
    for row in data["roundtrip"]:
        assert row["attemptOmission"] and row["attempt"]["recoveryStatus"] == "FAIL"
        assert row["fallback"]["status"] == row["fallback"]["recoveryStatus"] == "PASS"
        assert row["withoutGrant"] == "STALE_REVISION" and not row["importedGrants"]
        assert row["freshCandidateId"] != row["candidateId"]
    assert len(data["receipts"]) == 4
    assert any(r["revision"] == "rsl-1.0-draft.3" and r["trials"] == 2 and r["status"] == "FAIL"
               for r in data["receipts"])
    for row in data["receipts"]:
        assert row["noReceipt"] == row["missingAllocationsNoSidecars"] == "MISSING_RECEIPT"
        for issue in ("noAllocations", "reservationDisagrees", "meterDisagrees", "incorrectOrdinal", "unknownTrial", "excessReservation"):
            assert row[issue] == "RECEIPT_MISMATCH"
        if row["trials"] > 1:
            assert row["duplicateAllocation"] == "RECEIPT_MISMATCH"


if __name__ == "__main__":
    data = load(FILE)
    faults = load(FAULTS)
    latest = load(SETTLEMENT)
    if len(sys.argv) == 2:
        assert extract(Path(sys.argv[1])) == data
        assert interruptions(Path(sys.argv[1])) == faults
        assert settlement(Path(sys.argv[1])) == latest
    check(data)
    check_interruptions(faults)
    check_settlement(latest)
    print("kit01 verified 5 runs across 6 isolated servers, 72 + 27 + 14 charged gt, 44 gt pending in the fault replay")
    print("Verified site rejection, two interrupted trials, failed publication and imported records")
    print("kit05 verified 11 accounting cases, 2 batch members, raw bytes, 3 recovery chains, 2 round trips and 4 receipts")
