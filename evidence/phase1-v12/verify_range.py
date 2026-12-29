"""Exercise conversions of a freshly observed analogue level in two separate worlds."""
from pathlib import Path
import shutil
from verify_projects import arguments, invoke, read, run

kit, out, native = arguments()
project = out / "input"
shutil.copytree(Path(__file__).resolve().parent / "numbers/dynamic", project)
shutil.copytree(kit / "examples/twin/profiles", project / "profiles")
invoke(kit, project, project, "lock", "api", "lock_update")
for name in ("Limit", "Convert"):
    target = out / name
    compiled = invoke(kit, project, target, "compile", "compile", "--test", name, "--out", target / "built")
    assert compiled.get("status") == "STATIC_OK", compiled
    if native:
        result = run(kit, project, target, "sim", compiled)
        assert result.get("runId"), result
        tr = read(Path(result["report"]).parent / "observations.json")["trials"][0]
        readings = [(step["requested"], step["driver"], step["contact"]) for step in tr["driveReadbacks"]]
        if name == "Limit":
            assert result.get("status") == "ERROR", result
            assert result["diagnostics"][0]["code"] == "TEST_EVALUATION", result
            assert result["metrics"][0]["value"] == 7 and readings == [(7, 7, 7)]
            assert [a["port"] for a in result["unappliedActions"]] == ["level"]
        else:
            assert result.get("status") == "PASS", result
            assert result["metrics"][0]["value"]["tag"] == "Err", result
            assert readings == [(7, 7, 7), (4, 4, 4)]
        print(name, result["metrics"][0]["value"], readings, flush=True)

