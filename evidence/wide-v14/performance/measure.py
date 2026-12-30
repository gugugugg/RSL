"""The measured path uses the kit's own MCP client and a new physical run in every arm."""
import os
import sys
import time
from pathlib import Path

from meter import Monitor, Stage, elapsed, instrument
from protocol import check_logic, check_native, fact, project, read, same, save, select


def launch(kit, java, folder, settings, probe=False):
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client
    # Do not inherit a caller's job pointer, temporary directory or VM flags.
    for key in ("RSL_JOBS", "RSL_TRIAL_INDEX", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        os.environ.pop(key, None)
    folder.mkdir(parents=True)
    os.environ.update(settings["env"], RSL_STATE_HOME=str(folder / "state"), RSL_HOME=str(kit),
                      RSL_LIBRARY=str(kit / "library"), TEMP=str(folder), TMP=str(folder))
    vm = ["-Xmx512m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1"] if probe else settings["toolVm"]
    cmd = [str(java), *vm, "-Dfile.encoding=UTF-8", "-cp", str(kit / "tools/lib/*"), "dev.rsl.tools.Main"]
    cls = instrument(Client)
    start = time.perf_counter_ns()
    client = cls(cmd, cwd=folder, mcp=True)
    startup = elapsed(start)
    sent, received = client.counters()
    save(folder / "initialize.json", client.requests)
    client.requests.clear()
    return client, dict(ms=startup, requestBytes=sent, responseBytes=received, serverInfo=client.server_info)


def wait(client, path, ticket, period):
    while True:
        state = client.job_status(ticket["jobId"], project=path)
        if state["attempt"] != ticket["attempt"]:
            raise ValueError("attempt changed while waiting")
        if state["done"]:
            return state
        time.sleep(period)


def preview(client, path, task, cfg, inspect, stages, receipts):
    with Stage(stages, client, "preview"):
        submit = client.logic_preview(path, task["test"], revision=inspect["revision"],
                                      profile_id=inspect["profileId"], budget={"work": cfg["workBudget"]})
        receipts["logic-submit"] = submit
        receipts["logic-status"] = wait(client, path, submit, cfg["pollSeconds"])
    with Stage(stages, client, "logicPage"):
        page = client.job_result(submit["jobId"], project=path, view="logic", attempt=submit["attempt"],
                                 limit=cfg["pageSize"])
        receipts["logic"] = page
    return page


def native(client, path, task, cfg, inspect, stages, receipts, logic):
    with Stage(stages, client, "compile"):
        compiled = client.design_compile(project=path, test=task["test"], revision=inspect["revision"],
                                         profile_id=inspect["profileId"], root_job_id=logic["rootJobId"] if logic else None,
                                         budget=None if logic else {"work": cfg["workBudget"]})
        # The candidate and job ledger already contain the full build artifacts.
        build = select(compiled, "status", "message", "entry", "test", "revision", "profileId", "specId", "designId",
                       "candidateId", "blueprint", "rootJobId", "attempt", "compilerBuild", "semanticRevision",
                       "meteringVersion", "budget", "cells", "metrics", "work", "jobsDir")
        receipts["build"] = build
        del compiled
    if build.get("status") != "STATIC_OK":
        raise ValueError("no physical candidate: " + str(build.get("message", build.get("status"))))
    with Stage(stages, client, "simulation"):
        ticket = client.sim_run(build["blueprint"], project=path, spec_id=build["specId"],
                                root_job_id=build["rootJobId"], offline=True,
                                results=str(Path(path) / "out/runs"))
        receipts["simulation-submit"] = ticket
        receipts["simulation-status"] = wait(client, path, ticket, cfg["pollSeconds"])
    with Stage(stages, client, "sealedPage"):
        sealed = client.job_result(ticket["jobId"], project=path, attempt=ticket["attempt"], view="summary",
                                   limit=cfg["pageSize"])
        receipts["sealed"] = sealed
        member, = sealed["members"]
    with Stage(stages, client, "comparison"):
        result = client.design_diagnose(path, member["runId"], view="explain", section="comparison",
                                        limit=cfg["pageSize"])
        receipts["comparison"] = result
    return result


def delta(before, after):
    a, b = before.get("counts", {}), after["counts"]
    return dict(used=after["used"] - before.get("used", 0),
                counts={k: b.get(k, 0) - a.get(k, 0) for k in sorted(set(a) | set(b))})


def review(row, receipts, task, directory, plan):
    problems = row["problems"]
    logic = receipts.get("logic")
    build = receipts["build"]
    report_page = receipts["comparison"]
    comparison = report_page["comparisonSummary"]
    member, = receipts["sealed"]["members"]
    run_id = member["runId"]
    archived = read(directory / "report.json")
    execution = read(directory / "execution.json")
    row.update(runId=run_id, jobId=build["rootJobId"], candidateId=build["candidateId"],
               report=f"project/out/runs/{run_id}/report.json", nativeVerdict=archived.get("status"),
               advancedGt=archived.get("advancedGt"), server=select(execution, "elapsedMs", "serverEndTicks",
                  "levelTicks", "peakSampledHeapBytes", "minecraft", "observedTicksPerSecond"))
    row["observationBytes"] = (directory / "observations.json").stat().st_size
    row["historyBytes"] = (directory / "history.rsev").stat().st_size
    row["candidateBytes"] = Path(build["blueprint"]).stat().st_size
    row["history"] = select(archived["history"], "trials", "internalEvents", "eventScope", "format")
    for d in archived.get("diagnostics", []):
        gt = d.get("firstViolationGt", d.get("evaluatedGt", d.get("gt")))
        if d.get("status") == "FAIL" and (gt is None or gt < task["fact"]["gt"]):
            problems.append("EARLIER_OR_UNDATED_NATIVE_DIAGNOSTIC")
            break
    if logic:
        problems.extend(check_logic(logic, task))
        if any(logic.get(key) != build.get(key) for key in ("revision", "profileId", "rootJobId", "designId")):
            problems.append("PREVIEW_AND_CANDIDATE_DIFFER")
    problems.extend(check_native(comparison, task))
    if not (report_page["verified"] and report_page["runId"] == archived["runId"] == run_id
            and archived["test"] == task["test"] and archived.get("complete")
            and archived["candidateRevision"] == receipts["inspect"]["revision"] == build["revision"]
            and archived["semanticRevision"] == plan["revision"]
            and all(archived[k] == build[k] for k in ("candidateId", "designId", "profileId", "specId", "rootJobId"))):
        problems.append("WRONG_OR_PARTIAL_RUN")
    if archived.get("status") != "FAIL" or report_page.get("verdict") != "FAIL":
        problems.append("UNEXPECTED_VERDICT")
    if archived.get("advancedGt") != task["warmupGt"] + task["durationGt"]:
        problems.append("ADVANCE_CHANGED")
    if not same(row.get("fact"), task["fact"]) or not same(row.get("nativeFact"), task["fact"]):
        problems.append("WRONG_FIRST_FACT")
    prior = logic["budget"] if logic else {}
    end = receipts["simulation-status"]["budget"]
    row["budget"] = dict(preview=delta({}, prior) if prior else None, compile=delta(prior, build["budget"]),
                         simulation=delta(build["budget"], end), used=end["used"], counts=end["counts"],
                         meteringVersion=build["meteringVersion"])
    if end.get("reservations") or row["budget"]["simulation"]["counts"].get("SIMULATION") != archived["advancedGt"]:
        problems.append("UNCLOSED_OR_DIFFERENT_CHARGE")
    row["signature"] = dict(**select(build, "revision", "profileId", "designId", "specId", "semanticRevision", "cells"),
                            gt=archived.get("advancedGt"), observations=row["history"],
                            fact=row["nativeFact"], comparisons=comparison.get("counts"), inputs=archived["inputs"],
                            edges=archived["observedEdges"],
                            checks=[select(c, "trial", "gt", "phase", "mode", "status", "evaluatedGt",
                                           "firstViolationGt") for c in archived["checks"]])


def measure(client, startup, folder, kit, task, plan, row, receipts):
    cfg = plan["process"]
    root, source, bad = project(folder, kit, task, plan)
    stages = row["stages"] = {}
    row["problems"] = []
    row["startup"] = startup
    path = str(root)
    meter = Monitor(client.pid, folder, cfg["sampleSeconds"])
    meter.start()
    start = time.perf_counter_ns()
    try:
        with Stage(stages, client, "edit"):
            source.write_bytes(bad)
        with Stage(stages, client, "inspect"):
            inspect = client.project_inspect(path)
            receipts["inspect"] = select(inspect, "revision", "profileId", "semanticRevision", "compilerBuild", "status")
        logic = None
        if row["arm"] == "P":
            logic = preview(client, path, task, cfg, inspect, stages, receipts)
            row["fact"] = fact(logic.get("firstMismatch"), False)
            row["firstMs"] = elapsed(start)
        verify_start = time.perf_counter_ns()
        physical = native(client, path, task, cfg, inspect, stages, receipts, logic)
        row["nativeFact"] = fact(physical["comparisonSummary"].get("firstDifference"), True)
        end = time.perf_counter_ns()
        row["totalMs"] = (end - start) / 1e6
        row["nativeMs"] = (end - verify_start) / 1e6
        if logic is None:
            row.update(fact=row["nativeFact"], firstMs=row["totalMs"])
        row.update(endToEndMs=startup["ms"] + row["totalMs"], firstIncludingStartupMs=startup["ms"] + row["firstMs"])
    finally:
        row["observedWallMs"] = elapsed(start)
        row.update(meter.finish())
        meter.report(start, row, receipts)
        receipts["requests"] = client.requests.copy()
        client.requests.clear()
        for key in ("requestBytes", "responseBytes"):
            row[key] = sum(s[key] for s in stages.values())
            if row[key] != sum(q[key] for q in receipts["requests"]):
                row["problems"].append("INCONSISTENT_" + key)
            row["first" + key[0].upper() + key[1:]] = sum(s[key] for label, s in stages.items()
                if row["arm"] != "P" or label in ("edit", "inspect", "preview", "logicPage"))
    if row["samplingErrors"] or not any(not s["tool"] and s["name"].lower().startswith("java")
                                       for s in row["processSamples"]):
        row["problems"].append("INCOMPLETE_PROCESS_MEASUREMENT")
    directory = root / "out/runs" / physical["runId"]
    review(row, receipts, task, directory, plan)
    row["state"] = "INCOMPARABLE" if row["problems"] else "OK"
