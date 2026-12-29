"""U21. Do not count the five altered copies as independent Minecraft samples."""
from pathlib import Path
import json,os,shutil,sys,subprocess
here=Path(__file__).resolve().parent
kit,x=[Path(v).resolve() for v in sys.argv[1:3]]
x.mkdir(parents=True,exist_ok=True)
if not (x/"original").is_dir():
    shutil.copytree(kit/"preview/twin-fail.rsbp.files",x/"original")
    shutil.copyfile(kit/"preview/twin-fail.rsbp",x/"original/candidate.rsbp")
    shutil.copytree(kit/"examples/twin",x/"project",ignore=shutil.ignore_patterns(".rsl","out"))
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/"library"))
cp=str(kit/"tools/lib/*")
subprocess.run(["javac","-encoding","UTF-8","-cp",cp,"-d",x,here/"DiagnosticControls.java"],check=True)
def read(p):
    return json.loads(p.read_text("utf-8-sig"))
def save(p,v):
    p.write_text(json.dumps(v,ensure_ascii=False,indent=2)+"\n","utf8")
expectations={"blocked":"INVALID_STIMULUS","environment":"UNMET_ENVIRONMENT","missing":"INSUFFICIENT_EVIDENCE",
             "interrupted":"EXECUTOR_FAILURE","mixed":"INSUFFICIENT_EVIDENCE","original":"PREVIEW"}
results={}
for case,want in expectations.items():
    d=x/case
    if case!="original":
        subprocess.run(["java","-cp",os.pathsep.join([cp,str(x)]),"DiagnosticControls",x/"original",d,case],check=True)
    f=d/"report.json"
    record=read(f)
    args=d/"request.json"
    save(args,dict(project=str(x/"project"),blueprint=str(d/"candidate.rsbp"),report=str(f)))
    c=subprocess.run([kit/"rsl.bat","api","design_repair_preview","@"+str(args),"--json"],cwd=x,capture_output=True)
    verdict=json.loads(c.stdout.decode("utf-8-sig"))
    save(d/"preview.json",verdict)
    actual=verdict.get("stopReason",verdict.get("status"))
    reasons=[{"code":r["code"],"responsibility":r.get("responsibility"),"status":r.get("status")} for r in record["diagnostics"]]
    print(case,record.get("status"),actual,verdict.get("message","")[:104],reasons[:2],flush=True)
    results[case]=dict(status=record["status"],reasons=reasons,expected=want,actual=actual,
        path=case+"/preview.json",originalRun=record["runId"],control=(case!="original"),
        proposed=bool(verdict.get("lastPreview")),charged=verdict.get("budget",{}).get("counts",{}))
save(x/"summary.json",results)
for case,row in results.items():
    assert row["actual"]==row["expected"],(case,row)
    assert not row["charged"].get("SIMULATION")
    assert row["proposed"]==(case=="original")
assert results["mixed"]["status"]=="FAIL"
assert any(i["code"]=="TIMING_LATE" for i in results["mixed"]["reasons"])
