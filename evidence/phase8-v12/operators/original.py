"""Independent processes for old-group re-execution after the source and its default test changed."""
import argparse, json, os, shutil, subprocess, sys, time
from pathlib import Path
from contextlib import ExitStack
here=Path(__file__).resolve().parent
ap=argparse.ArgumentParser()
ap.add_argument("kit",type=Path)
ap.add_argument("output",type=Path)
ap.add_argument("--step",choices=("base","changed","renew","compare","all"),default="all")
ap.add_argument("--routes",nargs="+",choices=("cli","java","sdk","mcp"),default=["cli","java","sdk","mcp"])
a=ap.parse_args()
kit,x=a.kit.resolve(),a.output.resolve()
project=x/"source"
tool=kit/"rsl.bat"
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/"library"))
sys.path.insert(0,str(kit/"sdk/python"))
from rsl import Client, RslError
def save(name,data):
    file=x/(name+".json")
    file.write_text(json.dumps(data,ensure_ascii=False,indent=2)+"\n","utf8")
    return file
def read(name):
    return json.loads((x/(name+".json")).read_text("utf-8-sig"))
def check(row):
    print(row.get("status"),row.get("specId",""),row.get("runId",""),row.get("message","")[:186],flush=True)
    if row.get("status")=="ERROR" and "code" not in row:print(str(row.get("diagnostics"))[:328],flush=True)
    return row
def invoke(label,op,client="cli",**kwargs):
    kwargs["project"]=str(project)
    path=save(label+".request",kwargs)
    print(label,client,op,end=" ",flush=True)
    if client in ("sdk","mcp"):
        api=external[client]
        try:
            if op=="sim_run" and client=="sdk":
                kw={"project":project,"blueprint":kwargs["blueprint"],"offline":True}
                if "specId" in kwargs:kw["spec_id"]=kwargs["specId"]
                if "specFromRun" in kwargs:kw["spec_from_run"]=kwargs["specFromRun"]
                r=api.sim_run(**kw)
            elif op=="acceptance_review" and client=="sdk":
                r=api.acceptance_review(kwargs["reports"],project=project,blueprint=kwargs["blueprint"],spec_id=kwargs["specId"])
            else:r=api.call(op,**kwargs)
            if op=="sim_run" and r.get("jobId") and not r.get("runId"):
                save(label+"-handle",r)
                while not api.job_status(r["jobId"],project=project)["done"]:time.sleep(1)
                job=api.job_result(r["jobId"],project=project)
                save(label+"-job",job)
                r=job.get("result",job)
        except RslError as err:r=err.error
    else:
        if client=="java":command=[*java,op,path]
        elif op=="sim_run" and "group" not in kwargs:
            command=[tool,"test","--project",project,"--blueprint",kwargs["blueprint"],"--offline"]
            for key,flag in (("specId","--spec"),("specFromRun","--spec-from-run")):
                if key in kwargs:command.extend([flag,kwargs[key]])
            command.append("--json")
        elif op=="acceptance_review":
            refs=save(label+"-refs",kwargs["reports"])
            command=[tool,"review","--project",project,"--spec",kwargs["specId"],"--blueprint",kwargs["blueprint"],"--reports","@"+str(refs),"--json"]
        else:command=[tool,"api",op,"@"+str(path),"--json"]
        proc=subprocess.run(command,cwd=x/client,capture_output=True)
        try:r=json.loads(proc.stdout.decode("utf-8-sig"))
        except Exception:print(proc.stdout[-430:],proc.stderr[-430:]);raise
    save(label,r)
    return check(r)

def frozen(result,statuses):
    assert result.get("status")==("PASS" if set(statuses)=={"PASS"} else "FAIL"),str(result)[:220]
    assert [e["status"] for e in result["members"]]==statuses
    assert result["groupRunId"]==result["runId"]
    assert all(m["groupRunId"]==result["runId"] and m["specId"]==result["specId"] and m["advancedGt"]==24 for m in result["members"])
    assert len({m["runId"] for m in result["members"]})==len(statuses)
    return result
group={"all":["demo.twin.Timing","demo.twin.Guard"]}
def initial():
    shutil.copytree(kit/"examples/twin",project,ignore=shutil.ignore_patterns("out",".rsl"))
    f=project/"src/twin.rsl"
    source=f.read_text("utf8")
    tail=source[source.index("testbench Timing"):].replace("testbench Timing","testbench Guard")
    tail=tail.replace("expect firstRise(dut.outB, phase = pre) == expectedDelay()","expect heldHigh(dut.outB, 10gt..=12gt)")
    assert "testbench Guard" in tail and "expectedDelay()" not in tail
    f.write_text(source+"\n"+tail,"utf8")
    shutil.copyfile(f,x/"before.rsl")
    orig=invoke("original-candidate","design_compile",test="demo.twin.Timing")
    opts=dict(blueprint=orig["candidateId"],group=group,revision=orig["revision"])
    frozen1=invoke("original-freeze","spec_freeze",**opts)
    frozen2=invoke("original-unchanged","spec_freeze",**opts,budget={"work":910000})
    assert frozen1["specId"]==frozen2["specId"]
    original=frozen(invoke("original","sim_run",**opts,offline=True),["FAIL","PASS"])
    assert original["specId"]==frozen1["specId"]
def revise():
    before=read("original")
    f=project/"src/twin.rsl"
    text=(x/"before.rsl").read_text("utf8").replace("tail = 3rt","tail = 2rt").replace("return 8gt","return 10gt")
    f.write_text(text,"utf8")
    shutil.copyfile(f,x/"after.rsl")
    child=invoke("replacement","design_compile",test="demo.twin.Timing")
    assert child["candidateId"]!=read("original-candidate")["candidateId"]
    new=invoke("new-freeze","spec_freeze",blueprint=child["candidateId"],group=group,revision=child["revision"])
    assert new["specId"]!=before["specId"] and child["specId"]!=read("original-candidate")["specId"]
    newrun=frozen(invoke("new","sim_run",blueprint=child["candidateId"],group=group,revision=child["revision"],offline=True),["FAIL","PASS"])
    assert newrun["specId"]==new["specId"]
    assert read("new")["members"][0]["observedEdges"]["default/outB/firstRise"]==8
    assert read("original")["members"][0]["observedEdges"]["default/outB/firstRise"]==10

def renew():
    child,orig=read("replacement"),read("original")
    for client in a.routes:
        for key,ref in (("specId",orig["specId"]),("specFromRun",orig["members"][0]["runId"])):
            label=f"{client}-{key}"
            request=dict(blueprint=child["candidateId"],offline=True,**{key:ref})
            fresh=frozen(invoke(label,"sim_run",client,**request),["PASS","PASS"])
            assert fresh["specId"]==orig["specId"] and all(m["candidateId"]==child["candidateId"] for m in fresh["members"])
        rejected=invoke(client+"-mixed","sim_run",client,blueprint=child["candidateId"],specId=orig["specId"],specFromRun=orig["runId"],offline=True)
        assert "SELECTOR_CONFLICT" in str(rejected), str(rejected)[:185]
def compare():
    child,before,new=read("replacement"),read("original"),read("new")
    args=dict(blueprint=child["candidateId"],specId=before["specId"])
    pairs=[read(f"{key}-{method}") for key in a.routes for method in ("specId","specFromRun")]
    batches=[before,new,*pairs]
    ids=[i for r in batches for i in [r["runId"],*[m["runId"] for m in r["members"]]]]
    assert len(set(ids))==len(ids)
    first=pairs[0]
    reports=[first["members"][0]["runId"],before["members"][1]["runId"],new["members"][0]["runId"]]
    reviews=[invoke("missing-"+client,"acceptance_review",client,**args,reports=reports) for client in a.routes]
    for r in reviews:
        assert r==reviews[0]
        assert r["status"]=="INCONCLUSIVE" and r["summary"]=="原验收未完成" and not r["complete"]
        assert r["originalRuns"]==1 and r["freshRuns"]==0 and len(r["unexecuted"])==1
        assert r["unexecuted"][0]["member"]==1 and r["previousCandidates"][0]["status"]=="PASS"
        assert r["supplemental"][0]["status"]=="FAIL" and not any(row["violations"] for row in r["supplemental"][0]["compared"])
    whole=invoke("whole","acceptance_review",**args,reports=[first["runId"],new["members"][0]["runId"],first["members"][1]["runId"]])
    assert whole["status"]=="PASS" and whole["complete"] and whole["originalRuns"]==2 and whole["excluded"][0]["reason"]=="DUPLICATE_RUN"
    direct=invoke("contradiction","acceptance_review",specId=new["specId"],blueprint=child["candidateId"],reports=[first["members"][0]["runId"]])
    assert direct["status"]=="FAIL" and not direct["complete"] and direct["members"][0]["directCounterexamples"]
    splice=invoke("spliced","acceptance_review",**args,reports=[first["members"][0]["runId"],pairs[1]["members"][1]["runId"]])
    assert "MULTIPLE_ATTEMPTS" in str(splice),str(splice)[:250]
    save("verification",{"status":"PASS","callers":a.routes,"originalSpec":before["specId"],"newSpec":new["specId"],
          "originalCandidate":before["members"][0]["candidateId"],"replacement":child["candidateId"],
          "distinctMemberRuns":len(ids)-len(batches),"groups":[dict(runId=r["runId"],specId=r["specId"],result=[member["status"] for member in r["members"]]) for r in batches],
          "originalMissing":reviews[0]["unexecuted"],"directCounterexample":direct["members"][0]["directCounterexamples"],
          "duplicateIgnored":True,"mixedSelectorsRejected":True,"splicingRejected":True})
x.mkdir(parents=True,exist_ok=True)
for sub in ("java","sdk","mcp","cli"):(x/sub).mkdir(exist_ok=True)
cp=str(kit/"tools/lib/*")
subprocess.run(["javac","-encoding","UTF-8","-cp",cp,"-d",x/"java",here/"CallPublic.java"],check=True)
java=["java","-Dfile.encoding=UTF-8","-cp",os.pathsep.join([cp,str(x/"java")]),"CallPublic"]
with ExitStack() as opened:
    external={k:opened.enter_context(Client([tool],cwd=x/k,mcp=k=="mcp",journal=x/(k+".jsonl"))) for k in ("sdk","mcp")}
    for name,fn in [("base",initial),("changed",revise),("renew",renew),("compare",compare)]:
        if a.step in (name,"all"):fn()
