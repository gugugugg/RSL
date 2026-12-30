"""D2. Read an existing WordStep candidate, then compile isolated declaration and placement variants."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

HERE = Path(__file__).resolve().parent


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def check(condition, detail):
    if not condition:
        raise AssertionError(detail)


def project(kit, folder, name, entry):
    template = kit / "examples/logic-lab"
    (folder / "src").mkdir(parents=True)
    shutil.copytree(template / "profiles", folder / "profiles")
    shutil.copyfile(template / "rsl.lock", folder / "rsl.lock")
    config = (template / "rsl.toml").read_text(encoding="utf-8-sig")
    config = config.replace("bench.word.WordStep", entry).replace("bench.word", name)
    (folder / "rsl.toml").write_text(config, encoding="utf-8")


def inspect_word(client, base, blueprint, save):
    def locate(label, **kwargs):
        args = dict(base, **kwargs)
        page = client.source_locate(**args)
        save(label, args, page)
        return page

    pc = locate("word-pc", instance="", symbol="pc", bit=0, limit=2)
    check({"storage", "gate", "wire"} <= pc["firstByPhysical"].keys(), pc)
    check({"read", "write", "enable"} <= pc["firstByRole"].keys(), pc)
    check(any(group["symbol"] == "pc" and 1 in group["bits"] for group in pc["usedBy"]), pc)
    bulb = pc["firstByPhysical"]["storage"]
    check(bulb["direct"] and bulb["network"].endswith(".pc[0]"), bulb)
    back = locate("word-storage", pos=bulb["machinePos"], limit=8)
    check(back["items"][0]["symbol"] == "pc" and back["items"][0]["bit"] == 0, back)
    take = locate("word-take", instance="", symbol="take", limit=3)
    shared = take["firstByPhysical"]["gate"]
    check(shared["direct"], shared)
    with zipfile.ZipFile(blueprint) as archive:
        data = json.loads(archive.read("manifest.json"))["metadata"]["logicTemplates"]
    model = next(t["origins"] for t in data if t["origins"]["instance"] == "")
    gates = model["gates"]
    registers = {r["read"]: r for r in model["registers"]}
    witnesses = []
    for group in take["usedBy"]:
        if group["kind"] != "state":
            continue
        witness = group["examplePath"]
        for key, endpoint in [("toNext", "next"), ("toInhibit", "inhibit")]:
            path = witness[key]
            check(path[0] == shared["physicalNode"], path)
            check(path[-1] == registers[witness["readNode"]][endpoint], path)
            for parent, child in zip(path, path[1:]):
                check(parent in (gates[child]["a"], gates[child]["b"]), (parent, child))
        witnesses.append([group["symbol"], group.get("word"), witness["bit"]])
    check(len(witnesses) == 6, witnesses)

    query = dict(base, pos=shared["machinePos"], limit=20)
    served = []
    pages = 0
    while True:
        result = client.source_locate(**query)
        save("word-shared-" + str(pages), query, result)
        pages += 1
        served.extend((r["symbol"], r.get("word"), r["bit"]) for r in result["items"])
        if result["next"] is None:
            break
        check(result["next"] == len(served) and result["returned"] > 0, result)
        query.update(offset=result["next"], page_ref=result["pageRef"])
    expected = {("words", word, bit) for word in range(4) for bit in range(16)}
    expected.update(("pc", None, bit) for bit in range(2))
    expected.update(("acc", None, bit) for bit in range(16))
    expected.add(("take", None, 0))
    check(served[0][0] == "take" and len(served) == result["total"] == len(expected)
          and set(served) == expected, served)
    word = locate("word-3-bit-14", instance="", symbol="words", word=3, bit=14, limit=2)
    check(word["firstByPhysical"]["storage"]["network"].endswith(".words[3][14]"), word)
    return pc, dict(candidateId=base["candidate_id"], pc=pc["firstByPhysical"], sharedGate=shared,
                    pages=pages, relations=len(served), stateBits=len(served)-1, pathsChecked=witnesses)


def verify_small(client, api, kit, work):
    root = work / "fixture"
    project(kit, root, "bench.origin", "bench.origin.Probe")
    shutil.copyfile(HERE / "Probe.rsl", root / "src/Probe.rsl")
    build = client.design_compile(project=str(root))
    common = dict(project=str(root), candidateId=build["candidateId"], partId="main", view="logic", limit=4)

    def named(name, **kwargs):
        return dict(common, instance="", symbol=name, **kwargs)

    state = api("state", named("pointer", bit=0))
    point = state["firstByPhysical"]["storage"]
    check(point["direct"] and point["network"].endswith(".pointer[0]"), point)
    rev = api("storage", dict(common, pos=point["machinePos"], limit=28))
    check(any(t["symbol"] == "pointer" and t["bit"] == 0 and t["direct"] for t in rev["items"]), rev)
    more = dict(offset=state["next"], pageRef=state["pageRef"])
    second = api("next", named("pointer", bit=0, **more))
    check(state["items"] != second["items"] and state["total"] == second["total"], second)
    api("stale-bit", named("pointer", bit=1, **more), "STALE_PAGE")
    api("untied-page", named("pointer", bit=0, offset=13), "STALE_PAGE")
    api("mixed-selection", dict(common, pos=point["machinePos"], instance=""), "SELECTOR_CONFLICT")
    api("block-state-filter", named("pointer", state="delay"), "SELECTOR_CONFLICT")
    api("both-candidates", named("pointer", blueprint=build["blueprint"]), "SELECTOR_CONFLICT")
    api("non-array-word", named("pointer", word=0), "LOGIC_INDEX")
    rows = api("array", named("cells", word=1, bit=1))
    check(rows["firstByPhysical"]["storage"]["network"].endswith(".cells[1][1]"), rows)
    folded = api("folded", named("folded"))
    check(folded["physicalCells"] == 0 and folded["items"][0]["replacement"] == "0", folded)
    table = api("constant-table", named("addresses", word=1, bit=0))
    check(table["items"][0]["replacement"] == "1", table)
    ambiguous = api("ambiguous", named("selected"))
    check(ambiguous["sourceStatus"] == "AMBIGUOUS" and ambiguous["total"] == 2, ambiguous)
    indices = [r["indices"][0]["value"] for r in ambiguous["items"]]
    check(indices == ["0", "1"], indices)
    unique = api("selected-one", dict(common, instance="", symbolRef=ambiguous["items"][1]["symbolRef"]))
    check(unique["declaration"]["indices"][0]["value"] == "1", unique)
    query = named("receive", blueprint=build["blueprint"])
    del query["candidateId"]
    alias = api("shared", query)
    check("duplicate" in {a["symbol"] for a in alias["sharedWith"]}, alias)
    check({"cells", "pointer"} <= {a["symbol"] for a in alias["usedBy"]}, alias)
    gate = alias["firstByPhysical"]["gate"]["machinePos"]
    rev = api("shared-cell", dict(common, pos=gate, limit=28))
    check({"receive", "duplicate", "pointer", "cells"} <= {a["symbol"] for a in rev["items"]}, rev)
    targets = [(a.get("word"), a["bit"]) for a in rev["items"] if a["kind"] == "state"]
    check(len(targets) == 3 and len({b for _, b in targets}) == 1, targets)
    return dict(candidateId=build["candidateId"], cells=build["cells"], splitPlaneTargets=targets,
                generatedIndices=indices, folded=folded["items"][0]["noCellReason"])


def variants(client, api, kit, work):
    folder = work / "edits"
    project(kit, folder, "bench.variant", "bench.variant.Path")
    source = folder / "src/Variant.rsl"
    initial = (HERE / "Variant.rsl").read_text(encoding="utf-8-sig")
    common = dict(project=str(folder), partId="main", view="logic", limit=2)
    ids = []

    def compile_variant(text, params, entry="Path"):
        source.write_text(text, encoding="utf-8")
        result = client.design_compile(project=str(folder), entry="bench.variant."+entry, parameters=params)
        ids.append(result["candidateId"])
        return dict(common, candidateId=result["candidateId"])

    params = dict(opposite=True, high=False)
    first = compile_variant(initial, params)
    old = api("edits-first", dict(first, instance="", symbol="center"))
    perm = compile_variant(initial, dict(reversed(list(params.items()))))
    newer = api("edits-reorder", dict(perm, instance="", symbol="center"))
    check(old["firstByPhysical"] == newer["firstByPhysical"], newer)
    moved = compile_variant("\n\n"+initial, params)
    shifted = api("edits-shift", dict(moved, instance="", symbol="center"))
    lines = [p["declaration"]["source"]["line"] for p in (old, shifted)]
    check(lines[1] == lines[0]+2 and old["firstByPhysical"] == shifted["firstByPhysical"], lines)
    api("edits-stale-ref", dict(moved, instance="", symbolRef=old["declaration"]["symbolRef"]), "REFERENCE_MISMATCH")
    api("edits-stale-page", dict(moved, instance="", symbol="center", pageRef=old["pageRef"], offset=old["next"]), "STALE_PAGE")
    renamed = compile_variant(initial.replace("center", "midpoint"), params)
    after = api("edits-rename", dict(renamed, instance="", symbol="midpoint"))
    api("edits-obsolete", dict(renamed, instance="", symbol="center"), "UNKNOWN_SYMBOL")
    check(old == api("edits-reread", dict(first, instance="", symbol="center")), "old declaration changed")
    check(after["firstByPhysical"] == old["firstByPhysical"], after)
    host = compile_variant(initial, {}, "Harness")
    left = api("edits-left", dict(host, instance="first", symbol="center"))
    right = api("edits-right", dict(host, instance="rotated", symbol="center"))
    check(left["firstByPhysical"] != right["firstByPhysical"], "identical transformed positions")
    pos = right["firstByPhysical"]["gate"]["machinePos"]
    back = api("edits-pose", dict(host, pos=pos, limit=12))
    check(all(t["instance"] == "rotated" for t in back["items"]) and back["total"] > 0, back)
    api("edits-stale-instance", dict(host, instance="first", symbolRef=right["declaration"]["symbolRef"]),
        "REFERENCE_MISMATCH")
    return dict(candidateIds=ids, originalAndShiftedLines=lines, renamed=after["declaration"]["symbol"],
                originalRereadEqual=True, rotatedGate=pos)


def history(client, api, machines, work):
    def locate(label, folder, blueprint, at):
        args = dict(project=str(folder), blueprint=str(blueprint), partId="main", pos=at)
        old = api(label+"-physical", args)
        page = api(label+"-logic", dict(args, view="logic"))
        check(old["cell"] == page["cell"] and page["sourceStatus"] == "NOT_RECORDED" and page["total"] == 0, page)
        return old

    cpu = machines / "U4-16位可编程红石CPU/RSL"
    u4 = locate("legacy-u4", cpu, cpu / "blueprints/U4_P0017.rsbp", [210, 57, 30])
    check(u4["cell"]["block"] == "minecraft:repeater", u4["cell"])
    site = machines / "U2-超高速刷铁机"
    fixture = work / "iron"
    fixture.mkdir()
    for name in ("rsl.toml", "rsl.lock"):
        shutil.copyfile(site / name, fixture / name)
    for name in ("src", "profiles"):
        shutil.copytree(site / name, fixture / name)
    build = client.design_compile(project=str(fixture), parameters=dict(columns=3, rows=2, pitch=32))
    iron = locate("legacy-iron", fixture, build["blueprint"], [72, 0, 42])
    check("cells[5].furnace" in json.dumps(iron), iron["cell"])
    return dict(u4=u4["cell"]["block"], iron=iron["cell"]["owner"], logicalOrigins="NOT_RECORDED")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kit", type=Path, help="unpacked RSL release")
    parser.add_argument("work", type=Path, help="new directory for projects and raw responses")
    parser.add_argument("word_work", type=Path, help="WORK from ../word.py with a completed base compile")
    parser.add_argument("--machines", type=Path, default=HERE.parents[2] / "六台机器")
    parser.add_argument("--java", default="java", help="Java 25 executable")
    args = parser.parse_args()
    kit, work, word = (p.resolve() for p in (args.kit, args.work, args.word_work))
    raw = work / "responses"
    raw.mkdir(parents=True)
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(kit / "sdk/python"))
    from rsl import Client, RslError

    os.environ["RSL_HOME"] = str(kit)
    os.environ["RSL_LIBRARY"] = str(kit / "library")
    command = [args.java, "-Xmx384m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
               "-Dfile.encoding=UTF-8", "-cp", str(kit / "tools/lib/*"), "dev.rsl.tools.Main"]
    summary = dict(kit=kit.name, rejected={})

    def save(label, request, result):
        write(raw / (label+".json"), dict(request=request, result=result))

    def api(label, request, error=None):
        try:
            result = client.call("source_locate", request)
        except RslError as exc:
            if not error or exc.error.get("code") != error:
                raise
            summary["rejected"][label] = error
            save(label, request, exc.error)
            return
        check(error is None, label)
        save(label, request, result)
        return result

    build = read(word / "results.json")["base"]["compile"]
    base = dict(project=str(word / "project"), candidate_id=build["candidateId"], view="logic", part_id="main")
    blueprint = Path(build["blueprint"])
    with Client(command) as client:
        pc, summary["word"] = inspect_word(client, base, blueprint, save)
        summary["fixture"] = verify_small(client, api, kit, work)
        summary["edits"] = variants(client, api, kit, work)
        summary["history"] = history(client, api, args.machines.resolve(), work)
    with Client(command, mcp=True) as client:
        schema = next(t["inputSchema"] for t in client.tools() if t["name"] == "source_locate")
        check({"view", "candidateId", "instance", "symbol", "symbolRef", "word", "bit", "pageRef"} <=
              schema["properties"].keys(), schema)
        selection = dict(base, instance="", symbol="pc", bit=0, limit=2)
        mcp = client.source_locate(**selection)
        save("word-mcp", selection, mcp)
        check(pc == mcp, "SDK and MCP differ")
    cli = ["locate", str(blueprint), "--view", "logic", "--partId", "main", "--instance", "",
           "--symbol", "pc", "--bit", "0", "--limit", "2", "--project", base["project"], "--json"]
    result = json.loads(subprocess.check_output(command+cli, encoding="utf-8"))
    save("word-cli", cli, result)
    check(pc == result, "SDK and CLI differ")
    summary["identical"] = ["SDK", "MCP", "CLI"]
    write(work / "results.json", summary)
    print(work / "results.json", flush=True)


if __name__ == "__main__":
    main()
