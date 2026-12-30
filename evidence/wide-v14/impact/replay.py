"""Read-only impact queries against fresh isolated compilations and optional archived WordStep cases."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent


def check(condition, detail):
    if not condition:
        raise AssertionError(detail)


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def create_project(kit, project, entry, source_name):
    template = kit / "examples/logic-lab"
    (project / "src").mkdir(parents=True)
    shutil.copytree(template / "profiles", project / "profiles")
    shutil.copyfile(template / "rsl.lock", project / "rsl.lock")
    config = (template / "rsl.toml").read_text(encoding="utf-8-sig")
    config = config.replace("bench.word.WordStep", entry).replace("bench.word", "bench.impact")
    (project / "rsl.toml").write_text(config, encoding="utf-8")
    source = project / "src" / source_name
    text = (HERE / source_name).read_text(encoding="utf-8")
    source.write_text(text, encoding="utf-8")
    return source, text


def fixture(kit, project, client):
    source, text = create_project(kit, project, "bench.impact.Relay", "Relay.rsl")
    left = client.design_compile(project=str(project), test="bench.impact.Drive")
    base = dict(project=str(project), blueprint=left["blueprint"])
    pair = client.spec_freeze(**base, group={"all": ["bench.impact.Drive", "bench.impact.Follow"]})
    roles = client.spec_freeze(**base, group={"all": [
        dict(role="send", test="bench.impact.Drive"), dict(role="take", test="bench.impact.Follow")]})
    edited = text.replace("data & enable", "data | enable")
    source.write_text(edited, encoding="utf-8")
    right = client.design_compile(project=str(project), spec_id=left["specId"], profile_id=left["profileId"],
                                  incremental_from=left["blueprint"])
    # The original tests are deliberately no longer resolvable in the live source.
    source.write_text(edited.split("testbench Drive")[0], encoding="utf-8")
    return dict(base=left, child=right, pair=pair, roles=roles)


def verify_routes(kit, project, client, api):
    source, text = create_project(kit, project, "bench.impact.Isolation", "Isolation.rsl")
    base = client.design_compile(project=str(project), test="bench.impact.Tick")
    options = dict(project=str(project), spec_id=base["specId"], profile_id=base["profileId"],
                   incremental_from=base["blueprint"])
    results = {}
    for name, variant in [("same", text), ("move", text.replace("first at (0,0,1)", "first at (3,0,1)")),
                          ("bounds", text.replace("Size(34,6,30)", "Size(38,6,30)"))]:
        source.write_text(variant, encoding="utf-8")
        child = client.design_compile(**options)
        args = dict(project=str(project), parent=base["blueprint"], child=child["blueprint"],
                    view="impact", spec=base["specId"], limit=8)
        page = api("route-"+name, args)
        scope = page["recomputation"]
        recorded = child["incremental"]["routes"]
        routes = scope["routes"]
        check(scope["status"] == "MATCHED" and routes["work"] == recorded["work"], routes)
        for key in ("rerouted", "removed", "reused", "rechecked"):
            check(routes[key] == len(recorded[key]), routes)
        check(routes["work"]["checkedReceivers"] == 3, routes)
        if name == "same":
            check(routes["reused"] == 3 and routes["work"]["searches"] == 0, routes)
        elif name == "move":
            check(routes["rerouted"] == 1 and routes["reused"] == 2 and not scope["fallback"], routes)
            page = api("route-endpoints", dict(args, offset=page["firstOffset"]["recompute"], pageRef=page["pageRef"]))
            row = next(t for t in page["items"] if t["dependency"] == "routes.rerouted")
            check(row["target"] == "first.trunk" and row["cause"] == recorded["causes"]["first.trunk"]
                  and row["endpoints"] == recorded["affected"]["first.trunk"], row)
            check(row["endpoints"]["before"]["at"]["x"] == 2 and row["endpoints"]["after"]["at"]["x"] == 5, row)
            if "decision" in row:
                check(row["decision"] in recorded["decisions"] and row["decision"]["driver"] == row["target"], row)
            check(page["regression"]["recommendation"]["arguments"]["cases"] == [{"trial": "case-1"}]
                  and page["regression"]["unknown"] == 1, page["regression"])
        else:
            check(scope["fallback"] and scope["fallbackReason"] == recorded["fallback"]
                  and routes["rerouted"] == 3 and not routes["reused"], scope)
        results[name] = dict(candidateId=child["candidateId"], fallback=scope["fallback"], routes=routes)
    return results


def verify_fixture(api, project, records):
    left, right = records["base"], records["child"]
    args = dict(project=str(project), parent=left["blueprint"], child=right["blueprint"])
    legacy = api("legacy", args)
    check("viewVersion" not in legacy, legacy)
    base = dict(args, view="impact", limit=5)
    unbound = api("design", base)
    check(unbound["viewVersion"] == 1 and unbound["counts"]["trial"] == 0
          and "regression" not in unbound and "trial" not in unbound["first"], unbound)
    equivalent = api("by-id", dict(base, parent=left["candidateId"], child=right["candidateId"]))
    check(unbound == equivalent, equivalent)
    one_args = dict(base, spec=left["specId"])
    one = api("single", one_args)
    check(one["counts"]["direct"] and one["counts"]["transitive"] and one["counts"]["unknown"], one)
    check(any(i["dependency"] == "logic-declaration" and i["target"].endswith("/opened")
              for i in one["items"]), one["items"])
    receipt = one["recomputation"]
    check(receipt["status"] == "MATCHED" and not receipt["fallback"]
          and receipt["reusedCells"] + receipt["rebuiltCells"] == right["cells"], receipt)
    check(one["wholeMachineRecheck"]["status"] == right["status"] == "STATIC_OK", one)
    if "workSnapshot" in one["child"]:
        physical = read(Path(right["blueprint"]).parent / "ir/physical.json")
        snapshot = one["child"]["workSnapshot"]
        check(snapshot["counts"] == physical["budget"]["counts"]
              and snapshot["materialization"] == physical["materialization"], snapshot)
    recommendation = one["regression"]["recommendation"]
    check(recommendation["operation"] == "sim_batch" and recommendation["arguments"] ==
          dict(project=str(project), blueprint=right["blueprint"], spec=left["specId"], cases=[dict(trial="case-1")]), recommendation)
    selected = api("single-trials", dict(one_args, offset=one["firstOffset"]["trial"], pageRef=one["pageRef"]))
    check([(i["trial"], i["status"]) for i in selected["items"] if i["kind"] == "trial"]
          == [("case-1", "POSSIBLE"), ("case-2", "UNKNOWN")], selected)
    same = api("no-selection", dict(one_args, child=left["blueprint"]))
    check(same["regression"]["possible"] == 0 and "recommendation" not in same["regression"], same)
    next_args = dict(one_args, offset=one["next"], pageRef=one["pageRef"])
    second = api("next", next_args)
    check(second["counts"] == one["counts"] and one["total"] == second["total"]
          and second["items"] != one["items"] and one["returned"] == second["offset"], second)
    end = api("last", dict(next_args, offset=one["total"]-1))
    check(end["returned"] == 1 and end["next"] is None and end["items"][0]["evidence"] == "BUILD_RECEIPT", end)
    api("stale-child", dict(next_args, child=left["blueprint"]), "STALE_PAGE")
    api("stale-spec", dict(next_args, spec=records["pair"]["specId"]), "STALE_PAGE")
    api("stale-limit", dict(next_args, limit=2), "STALE_PAGE")
    api("untied-offset", dict(one_args, offset=5), "STALE_PAGE")
    api("role-alone", dict(base, role="dut"), "SELECTOR_CONFLICT")
    api("mixed", dict(base, part="main"), "SELECTOR_CONFLICT")
    api("missing-view", dict(args, spec=left["specId"]), "INVALID_VIEW")
    pair_args = dict(base, spec=records["pair"]["specId"])
    pair = api("pair", pair_args)
    check(pair["regression"]["members"] == 2 and pair["regression"]["requiredOperation"] == "sim_run"
          and "recommendation" not in pair["regression"], pair)
    page = api("pair-trials", dict(pair_args, offset=pair["firstOffset"]["trial"], pageRef=pair["pageRef"]))
    rows = [item for item in page["items"] if item["kind"] == "trial"]
    check([(t["memberIndex"], t["trialIndex"], t["trial"], t["test"]) for t in rows]
          == [(i, j, "case-"+str(j+1), test) for i, test in enumerate(["bench.impact.Drive", "bench.impact.Follow"])
              for j in range(2)], rows)
    check(len(set(t["planId"] for t in rows)) == 2, rows)
    roles = dict(base, spec=records["roles"]["specId"])
    api("role-required", roles, "ROLE_REQUIRED")
    api("wrong-role", dict(roles, role="unknown"), "ROLE_MISMATCH")
    chosen = api("role-selected", dict(roles, role="take"))
    check(chosen["first"]["trial"]["memberIndex"] == 1 and chosen["first"]["trial"]["test"] == "bench.impact.Follow"
          and chosen["regression"]["requiredRoles"] == ["send", "take"]
          and "recommendation" not in chosen["regression"], chosen)
    api("stale-role", dict(roles, role="send", offset=chosen["next"], pageRef=chosen["pageRef"]), "STALE_PAGE")
    # Only a disposable, unregistered copy is used to exercise missing material and page invalidation.
    copy = project / "copy"
    copy.mkdir()
    archive = copy / "candidate.rsbp"
    shutil.copyfile(right["blueprint"], archive)
    copied = dict(base, child=str(archive))
    missing = api("missing", copied)
    check(missing["dependencies"]["status"] == "UNAVAILABLE" and missing["wholeMachineRecheck"]["status"] == "UNKNOWN"
          and missing["physical"] == one["physical"], missing)
    shutil.copyfile(Path(right["blueprint"]).parent / "compile.json", copy / "compile.json")
    api("changed-material", dict(copied, offset=missing["next"], pageRef=missing["pageRef"]), "STALE_PAGE")
    return one_args, one, dict(counts=one["counts"], firstDeclaration=next(i["target"] for i in one["items"]
                            if i["dependency"] == "logic-declaration"), pairedTrials=rows,
                            singleDiagnostic=recommendation["arguments"]["cases"], selectedRole=chosen["first"]["trial"]["role"])


def verify_word(api, word):
    cases = read(word / "results.json")
    builds = {k: cases[k]["compile"] for k in ("base", "bad", "fixed", "image")}
    args = dict(project=str(word / "project"), parent=builds["base"]["blueprint"], child=builds["bad"]["blueprint"],
                view="impact", spec=builds["base"]["specId"], limit=16)
    changed = api("word-change", args)
    check(any(i["dependency"] == "logic-declaration" and i["target"].endswith("/take")
              for i in changed["items"]), changed["items"])
    check(changed["regression"]["recommendation"]["arguments"]["cases"] == [{"trial": "default"}], changed)
    check(changed["recomputation"]["status"] == "MATCHED" and changed["physical"]["changedSections"], changed)
    restored = api("word-restored", dict(args, child=builds["fixed"]["blueprint"]))
    check(restored["recomputation"]["status"] == "MATCHED"
          and restored["recomputation"]["reusedCells"] == builds["fixed"]["cells"]
          and "recommendation" not in restored["regression"], restored)
    posthoc = api("word-other-parent", dict(args, parent=builds["bad"]["blueprint"], child=builds["fixed"]["blueprint"]))
    check(posthoc["recomputation"]["status"] == "DIFFERENT_PARENT"
          and "reusedCells" not in posthoc["recomputation"] and posthoc["physical"]["changedSections"], posthoc)
    api("word-fixed-parameter", dict(args, child=builds["image"]["blueprint"]), "FIXED_PARAMETER")
    return dict(candidateId=changed["child"]["candidateId"], changed=changed["physical"], receipt=changed["recomputation"],
                restored=restored["recomputation"], differentParent=posthoc["recomputation"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path, help="unpacked RSL release")
    parser.add_argument("work", type=Path, help="new directory for the isolated project and raw responses")
    parser.add_argument("--word-work", type=Path, help="existing WORK from ../word.py with base, bad, fixed and image")
    parser.add_argument("--java", default="java", help="Java 25 executable")
    args = parser.parse_args()
    kit, work = args.kit.resolve(), args.work.resolve()
    raw = work / "responses"
    raw.mkdir(parents=True)
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client, RslError

    os.environ["RSL_HOME"] = str(kit)
    os.environ["RSL_LIBRARY"] = str(kit / "library")
    command = [args.java, "-Xmx384m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
               "-Dfile.encoding=UTF-8", "-cp", str(kit / "tools/lib/*"), "dev.rsl.tools.Main"]
    results = dict(kit=kit.name, rejected={})

    def api(label, request, error=None):
        try:
            result = client.call("design_diff", request)
        except RslError as exc:
            if not error or exc.error.get("code") != error:
                raise
            results["rejected"][label] = error
            write(raw / (label+".json"), dict(request=request, error=exc.error))
            return
        check(error is None, label)
        write(raw / (label+".json"), dict(request=request, result=result))
        return result

    with Client(command) as client:
        project = work / "project"
        records = fixture(kit, project, client)
        write(work / "fixture.json", records)
        query, expected, results["fixture"] = verify_fixture(api, project, records)
        check(client.design_diff(**query) == expected, "SDK differs from design_diff")
        results["routes"] = verify_routes(kit, work / "routes", client, api)
        if args.word_work:
            results["word"] = verify_word(api, args.word_work.resolve())
    with Client(command, mcp=True) as client:
        schema = next(t["inputSchema"] for t in client.tools() if t["name"] == "design_diff")
        check({"view", "project", "parent", "child", "spec", "role", "pageRef", "offset", "limit"}
              <= schema["properties"].keys(), schema)
        observed = client.design_diff(**query)
        write(raw / "mcp.json", dict(request=query, result=observed))
        check(expected == observed, "MCP differs from design_diff")
    cli = ["diff", query["parent"], query["child"], "--project", query["project"], "--view", "impact",
           "--spec", query["spec"], "--limit", str(query["limit"]), "--json"]
    observed = json.loads(subprocess.check_output(command+cli, encoding="utf-8"))
    write(raw / "cli.json", dict(request=cli, result=observed))
    check(expected == observed, "CLI differs from design_diff")
    results["identical"] = ["SDK", "MCP", "CLI"]
    write(work / "results.json", results)
    print(work / "results.json", flush=True)


if __name__ == "__main__":
    main()
