"""Reproduce a real failure, observe the exact 24+24 gt charge and retry across transports."""
from pathlib import Path
import argparse,json,os,shutil,subprocess,sys,time
ap=argparse.ArgumentParser()
ap.add_argument("kit",type=Path)
ap.add_argument("out",type=Path)
ap.add_argument("--prepare",action="store_true")
ap.add_argument("--twin",type=Path,help="Unpacked original candidate, for development")
a=ap.parse_args()
kit,x=a.kit.resolve(),a.out.resolve()
x.mkdir(parents=True,exist_ok=True)
project=x/"pr"
tool=kit/"rsl.bat"
sys.path.insert(0,str(kit/"sdk/python"))
from rsl import Client
os.environ.update(RSL_LIBRARY=str(kit/"library"),RSL_HOME=str(kit))
def save(label,value):
    p=x/(label+".json")
    p.write_text(json.dumps(value,ensure_ascii=False,indent=2)+"\n","utf8")
    return p
def read(p):return json.loads(p.read_text("utf-8-sig"))
def cli(label,op,**args):
    file=save(label+".request",dict(project=str(project),**args))
    q=subprocess.run([tool,"api",op,"@"+str(file),"--json"],cwd=x,capture_output=True)
    try:row=json.loads(q.stdout.decode("utf-8-sig"))
    except Exception:print(q.stderr[-405:]);raise
    save(label,row)
    print(label,row.get("status"),row.get("stopReason"),row.get("message","")[:185],flush=True)
    return row
if a.twin:
    candidate=a.twin.resolve()/"candidate.rsbp"
    directory=candidate.parent
else:
    candidate=kit/"preview/twin-fail.rsbp"
    directory=candidate.with_name(candidate.name+".files")
if not project.exists():
    shutil.copytree(kit/"examples/twin",project,ignore=shutil.ignore_patterns("out",".rsl"))
old=read(directory/"report.json")
pair=dict(blueprint=str(candidate),report=str(directory/"report.json"))
if not (x/"proposal.json").exists():
    p=cli("proposal","design_repair_preview",**pair,budget={"simulationTicks":48})
else:p=read(x/"proposal.json")
assert p.get("status")=="PREVIEW" and p["lastPreview"]["parentRunId"]==old["runId"],str(p)[:190]
if a.prepare:sys.exit(0)
job=p["rootJobId"]
params=dict(**pair,rootJobId=job,proposalId=p["lastPreview"]["proposalId"])
with Client([tool],cwd=x,mcp=True,journal=x/"mcp.jsonl") as mcp,Client([tool],cwd=project,mcp=False,journal=x/"sdk.jsonl") as sdk:
    initial=mcp.call("design_repair",project=str(project),**params)
    save("handle",initial)
    assert initial["jobId"]==job and not initial.get("candidates")
    while not sdk.job_status(job,project=project)["done"]:time.sleep(1)
    receipt=sdk.job_result(job,project=project)
    save("sdk-receipt",receipt)
    body=receipt["result"]
    b=receipt["budget"]
    print(job,body.get("status"),body.get("message","")[:184],b["counts"],flush=True)
    assert body["status"]=="PASS" and body["stopReason"]=="SATISFIED"
    assert b["limits"]["simulationTicks"]==b["counts"]["SIMULATION"]==48 and not b["allocated"]
    rows=body["candidates"]
    assert len(rows)==3 and rows[0]["status"]=="PASS"
    broken=[r for r in rows if r["candidateId"]==old["candidateId"] and r["status"]=="FAIL"]
    assert len(broken)==2 and old["runId"] in [row["runId"] for row in broken]
    assert len({row["runId"] for row in rows})==3
    for row in rows:
        r=read(Path(row["report"]))
        assert r["candidateId"]==row["candidateId"] and r["runId"]==row["runId"] and r["advancedGt"]==24
        t=read(Path(row["report"]).with_name("observations.json"))["trials"][0]
        assert t["warmup"]==12 and t["duration"]==12
    assert {t["runId"] for t in body["attempts"]}|{old["runId"]}=={r["runId"] for r in rows}
    retry=cli("retry","design_repair",**params)
    current=mcp.job_result(job,project=project)
    save("after",current)
    assert retry["status"]=="BUDGET_EXHAUSTED" and retry["unfinished"]
    assert current["budget"]["counts"]["SIMULATION"]==48 and not current["budget"]["allocated"]
    assert rows[0]["candidateId"] in json.dumps(current["completed"])
    assert rows[0]["runId"] in json.dumps(current)
    assert current["budget"]["used"]>=b["used"] and current["budget"]["remaining"]<=b["remaining"]
    assert current["budget"]["remaining"]+current["budget"]["allocated"]+current["budget"]["used"]==current["budget"]["limits"]["work"]
    for idx,row in enumerate([broken[0],broken[1],rows[0]]):
        located=cli(f"show-{idx}","design_diagnose",blueprint=row["blueprint"],report=row["report"])
        assert located["previewRunId"]==row["runId"] and located["previewCandidateId"]==row["candidateId"]
        assert len(located["candidates"])==1 and located["candidates"][0]["runId"]==row["runId"] and "lastPreview" not in located
        if idx==2:assert not located["diagnostics"] and not located.get("trace") and not located.get("location")
        else:
            assert located["diagnostics"][0]["observedGt"]==10
            assert located["trace"]["runId"]==row["runId"]
    save("verification",dict(status="PASS",jobId=job,simulationTicks=48,rootBefore=b,rootAfter=current["budget"],attempts=body["attempts"],
        unfinished=retry["unfinished"],retainedCandidate=rows[0]["candidateId"],retry=retry["status"],
        runIds=[r["runId"] for r in rows],failedCandidate=old["candidateId"]))
    print("verified original, reproduction and repair",flush=True)
