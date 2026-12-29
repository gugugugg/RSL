"""Read all six contacts on a reverse-placed array. Keep each input and raw report."""
from pathlib import Path
import shutil
from verify_projects import arguments, invoke, read, run, save

kit, out, native = arguments()
project = out / "panel"
shutil.copytree(Path(__file__).resolve().parent / "array", project)
shutil.copytree(kit / "examples/twin/profiles", project / "profiles")
invoke(kit, project, project, "lock", "api", "lock_update")
results = {}
for name in ("equal", "second", "sixth"):
    target = out / name
    settings = read(project / (name + ".json"))
    built = invoke(kit, project, target, "compile", "compile", "--test", "Measure",
                   "--testParameters", "@" + str(project / (name + ".json")), "--out", target / "built")
    assert built.get("status") == "STATIC_OK" and built["cells"] == 48, built
    if native:
        report = run(kit, project, target, "sim", built)
        assert report.get("runId"), report
        raw = read(Path(report["report"]).parent / "observations.json")
        samples = raw["trials"][0]["samples"]
        probes = []
        for channel in range(6):
            first = next(s for s in samples if s["values"]["lamp" + str(channel)] != 0)
            applied = next(s for s in samples if s["values"]["send" + str(channel)] != 0)
            probes.append([first["phase"], first["gt"]])
            assert (applied["phase"], applied["gt"]) == ("post", 0)
        print(name, settings, probes, flush=True)
        delays = [6] * 6
        delays[settings["which"]] = 4 + 2 * int(settings["setting"][:-2])
        assert probes == [["pre", delay] for delay in delays]
        assert report["status"] == "PASS", report
        assert report["assertions"] == 12
        results[name] = dict(runId=report["runId"], candidateId=report["candidateId"],
                             specId=report["specId"], parameters=settings, first=probes)
if native:
    save(out / "readings.json", results)

