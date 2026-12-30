"""Compare short high/low pulses on the original row and the folded grid."""
from pathlib import Path
import sys, os, json, subprocess, shutil, zipfile

home = Path(__file__).resolve().parent
kit, work = map(lambda p: Path(p).resolve(), sys.argv[1:3])
work.mkdir(parents=True,exist_ok=False)
root = work / "project"
src = root / "src"
src.mkdir(parents=True)
sample = kit / "examples/logic-lab"
shutil.copyfile(home / "Clock.rsl", src / "Clock.rsl")
for f in ["rsl.toml", "rsl.lock"]:
    shutil.copyfile(sample / f, root / f)
shutil.copytree(sample / "profiles", root / "profiles")
cli = kit / ("rsl.bat" if os.name=="nt" else "rsl")
result = {}

def run(label, *params):
    command = [str(cli), *params, "--project", str(root), "--json"]
    print(label, flush=True)
    (work/(label+".argv.json")).write_text(json.dumps(command,ensure_ascii=False), encoding="utf-8")
    with (work/(label+".stderr")).open("wb") as err:
        p = subprocess.run(command, stdout=subprocess.PIPE, stderr=err)
    (work/(label+".json")).write_bytes(p.stdout)
    return json.loads(p.stdout)

for width in (1,40):
    args = ["--test","bench.pulse.Edge","--test-parameters",json.dumps({"width":width,"word":(1<<width)-1},separators=(",",":"))]
    if width == 40:
        hit = run("budget","compile",*args,"--budget",'{"work":5000000,"expansions":1}')
        if hit["status"] != "BUDGET_EXHAUSTED":
            raise ValueError((hit["status"],hit.get("message")))
    built = run("compile"+str(width),"compile",*args)
    if built["status"] != "STATIC_OK": raise ValueError(built.get("message",built["status"]))
    with zipfile.ZipFile(built["blueprint"]) as z:
        model = json.loads(z.read("manifest.json"))["metadata"]["logic"]
    result[width]=dict(cells=built["cells"],grid=model.get("grid"),timing=model["estimatedRequiredGt"],
                       bounds=built["parts"][0],clockDelayGt=model.get("clockDelayGt"))
    print(result[width],flush=True)
    if "--static" in sys.argv: continue
    run_id = run("trial"+str(width),"test","--blueprint",built["blueprint"],"--spec-id",built["specId"],
                 "--results",str(work / "trials"),"--offline")
    report = json.loads(Path(run_id["report"]).read_bytes())
    result[width].update(status=run_id["status"],runId=run_id["runId"],checks=report["checks"])
    (work / "results.json").write_text(json.dumps(result, ensure_ascii=False,indent=2),encoding="utf-8")
    print(width,run_id["status"],flush=True)
    if "--reference" not in sys.argv: assert run_id["status"]=="PASS"
    else: break
