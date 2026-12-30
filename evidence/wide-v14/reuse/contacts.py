"""Check that changing a ROM retains the public input contacts and actually changes the selected data."""
from pathlib import Path
import json, os, shutil, subprocess, sys, zipfile

kit, work = (Path(arg).resolve() for arg in sys.argv[1:])
project = work / "project"
source = project / "src" / "Twin.rsl"
source.parent.mkdir(parents=True)
sample = kit / "examples/logic-lab"
shutil.copytree(sample / "profiles", project / "profiles")
shutil.copyfile(sample / "rsl.lock", project / "rsl.lock")
config = (sample / "rsl.toml").read_text("utf8").replace("bench.word.WordStep", "bench.program.Twin")
(project / "rsl.toml").write_text(config, encoding="utf8")
text = Path(__file__).with_name("Twin.rsl").read_text("utf8")
env = dict(os.environ, RSL_LIBRARY=str(kit / "library"), RSL_STATE_HOME=str(work / "state"),
           RSL_JOBS=str(work / "state/jobs"), JAVA_TOOL_OPTIONS="-Xmx1400m -XX:ActiveProcessorCount=3")

def run(name, *args):
    files = work / (name + ".json")
    with files.open("xb") as out, files.with_suffix(".stderr").open("xb") as err:
        subprocess.run([str(kit / ("rsl.bat" if os.name == "nt" else "rsl")), *args, "--project", str(project),
                        "--json"], cwd=work, env=env, stdout=out, stderr=err, check=True)
    return json.loads(files.read_text("utf-8-sig"))

results = {}
prior = None
for name, words in (("before",[0,1,3,2]), ("after",[0,2,3,2])):
    tests = []
    for i in (0, 1, 3, 2):
        other = 3-i
        tests += [f"        drive dut.westAddress = {i}", f"        drive dut.eastAddress = {other}",
                  "        wait 480gt", f"        expect dut.westOp.value == {words[i]} && dut.eastOp.value == {i}"]
    program = text.split("    timeline {")[0].replace("[0, 1, 3, 2]", str(words))
    source.write_text(program + "    timeline {\n" + "\n".join(tests) + "\n    }\n}\n", encoding="utf8", newline="\n")
    extra = ["--incremental-from", prior] if prior else []
    b = run(name, "compile", "--test", "bench.program.Fetch", *extra)
    prior = b["blueprint"]
    with zipfile.ZipFile(prior) as archive:
        layout = json.loads(archive.read("manifest.json"))["metadata"]["layout"]
    inputs = {k:v["pos"] for k,v in layout["ports"].items() if ".pc[" in k}
    assert len(inputs) == 4
    t = run(name+"-world", "test", "--blueprint", prior, "--spec-id", b["specId"],
            "--root-job-id", b["rootJobId"], "--offline")
    assert t["status"] == "PASS" and t["assertions"] >= 5
    results[name] = dict(cells=b["cells"], candidate=b["candidateId"], spec=b["specId"], inputs=inputs, words=words,
                         trial={k:t[k] for k in ("status", "runId", "advancedGt", "assertions", "checks")})
    print(name, b["cells"], t["runId"], t["status"], t["assertions"], flush=True)
assert results["before"]["inputs"] == results["after"]["inputs"]
(work/"contacts.json").write_text(json.dumps(results, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
