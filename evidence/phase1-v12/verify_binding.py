"""Check a user-supplied bank size via three transports, then compare five spellings of a write."""
from pathlib import Path
import shutil
import sys
from verify_projects import arguments, invoke, read, save

def load_project(kit, out):
    base = Path(__file__).resolve().parent / "binding/bank"
    shutil.copytree(base, out)
    reference = kit / "examples/twin"
    shutil.copy2(reference / "rsl.lock", out / "rsl.lock")
    shutil.copytree(reference / "profiles", out / "profiles")
    return out

def compare_bindings(kit, out):
    sys.path.insert(0, str(kit / "sdk/python"))
    import rsl
    bank = load_project(kit, out / "bank")
    values = {"sizeLimit": 6}
    save(bank / "settings.json", values)
    cli = invoke(kit, bank, out, "cli", "compile", "--test", "FirstLane", "--testParameters",
                 "@settings.json", "--out", out / "cli")
    assert cli["cells"] == 48, cli
    record = read(cli["spec"])["dependencies"]
    assert record["testOrigins"]["sizeLimit"]["line"] == 2 and record["testParameters"]["sizeLimit"] == {"type": "Int", "value": "6"}, record
    for kind in ("sdk","mcp"):
        with rsl.Client(kit / "rsl.bat", cwd=bank, mcp=kind=="mcp", journal=out / (kind+".jsonl")) as client:
            result = client.design_compile(project=bank, test="FirstLane", out=out / kind, test_parameters=values)
            save(out / (kind+".json"), result)
            inspected = client.design_check(project=bank, test="FirstLane", test_parameters=values, ast=True)
            save(out / (kind+"-ast.json"), inspected)
            assert inspected["ast"] and inspected["cells"] == 48
            for key in ("designId", "specId", "profileId", "cells"):
                assert cli[key] == result[key], (key, cli, result)
    print("CLI / Python / MCP", cli["cells"], cli["designId"], cli["specId"], flush=True)

def compare_writes(kit, out):
    variants = ["self[p] = mc.glass", "self.at(p) = mc.glass", "set self[p] = mc.glass",
                "set self.at(p) = mc.glass", "set(self.at(p), mc.glass)"]
    results = []
    for index, statement in enumerate(variants):
        case = load_project(kit, out / ("write" + str(index)))
        source = case / "src/bank.rsl"
        code = """module lesson.bank
component Pad {
    let p = Pos(2, 1, -3)
    """ + statement + """
}
machine Bank {
    place Pad() as pad at (4, 7, -9)
}
"""
        source.write_bytes(code.encode("utf-8"))
        response = invoke(kit, case, case, "compile", "compile", "--out", case / "build")
        assert response.get("cells") == 1, response
        cell, = read(case / "build/ir/physical.json")["cells"]
        assert cell["pos"] == {"x": 6, "y": 8, "z": -12} and cell["owner"] == "pad", cell
        origin = cell["sources"]["block"]
        assert code[origin["start"]:origin["end"]] == "mc.glass" and origin["line"] == 4, origin
        comparable = {k:v for k,v in origin.items() if k not in ("start","end","column")}
        physical = {k:v for k,v in cell.items() if k != "sources"}
        results.append(dict(write=statement, source=origin, physical=physical, assignment=comparable))
    save(out / "normalized.json", results)
    assert all(r["physical"] == results[0]["physical"] and r["assignment"] == results[0]["assignment"] for r in results)
    print(len(results), "writing styles, same cell, owner, operation and trace to the glass token")

def compare_frozen(kit, out):
    import rsl
    base = Path(__file__).resolve().parent / "binding"
    def workspace(label, model):
        project = out / label
        shutil.copytree(base / model, project)
        shutil.copytree(kit / "examples/twin/profiles", project / "profiles")
        return project

    records = {}
    def reopen(tag, p, test="Check", **details):
        before = client.design_compile(project=p, test=test, out=p / test, **details)
        frozen = client.design_compile(project=p, spec=before["spec"], out=p / (test + "-again"))
        for key in ("status", "designId", "specId", "profileId", "parameters", "cells"):
            assert before.get(key) == frozen.get(key), (tag, key, before, frozen)
        assert before["status"] == "STATIC_OK" and before["candidateId"] != frozen["candidateId"]
        records[tag] = {"first":before, "reopened":frozen}
        return before

    with rsl.Client(kit / "rsl.bat", journal=out / "frozen.jsonl") as client:
        for tag, (definition, args, value, length) in read(base / "frozen-inputs.json").items():
            p = workspace("value-" + tag, "basic")
            text = f"""module survey
{definition}
machine Model({args}) {{
    self[0..<{length},0,0] = mc.stone
}}
environment Meadow {{
    world = empty(mc.overworld)
    chunks = loaded
}}
testbench Check for Model(width = {value}) in Meadow() {{ timeline {{ expect true }} }}
"""
            (p / "src/tool.rsl").write_bytes(text.encode("utf-8"))
            reopen(tag,p)
        p = workspace("typed","gen")
        small,large = [reopen(test,p,test) for test in ("Small","Large")]
        assert (small["cells"], large["cells"]) == (3, 7) and small["specId"] != large["specId"]
        p = workspace("worker","basic")
        stage = reopen("scene",p,"Site",test_parameters={"level":99})
        save(p / "different.json", {"y":65})
        item = invoke(kit, p, p, "fixed", "compile", "--spec", stage["spec"],
                      "--parameters", "@different.json", "--out", p / "conflict")
        assert item["status"] == "ERROR" and "FIXED_PARAMETER" in str(item), item
        test = reopen("arguments",p,"Measure",test_parameters={"size":5,"level":99})
        file = invoke(kit, p, p, "file", "compile", "--test", "Measure", "--testParameters", "@values.json",
                      "--out", p / "file-test")
        assert test["specId"] == file["specId"] and test["designId"] == file["designId"]
        assert read(file["spec"])["dependencies"]["testOrigins"]["level"]["line"] == 2
        p = workspace("missing","needed")
        check = client.design_check(project=p,test="Measure",parameters={"width":7})
        assert check["cells"] == 7
        save(out / "required.json", check)
    save(out / "frozen.json", records)
    print(len(records), "frozen bindings preserved, scene conflict rejected, explicit parameter file matched")

if __name__ == "__main__":
    installed, dest, _ = arguments()
    compare_bindings(installed, dest)
    compare_writes(installed, dest)
    compare_frozen(installed, dest)

