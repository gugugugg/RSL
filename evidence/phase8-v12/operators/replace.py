"""An explicit replacement for a non-default instance with two mandatory tests and one unrelated check."""
import argparse,json,os,shutil,subprocess
from pathlib import Path
ap=argparse.ArgumentParser()
ap.add_argument("kit",type=Path)
ap.add_argument("output",type=Path)
ap.add_argument("--again",action="store_true")
ap.add_argument("--prepare",action="store_true")
a=ap.parse_args()
kit,x=a.kit.resolve(),a.output.resolve()
x.mkdir(exist_ok=True,parents=True)
pr=x/"pr"
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/"library"))
def save(label,data):
    f=x/(label+".json")
    f.write_text(json.dumps(data,ensure_ascii=False,indent=2)+"\n","utf8")
    return f
def read(label):
    return json.loads((x/(label+".json")).read_text("utf-8-sig"))
def call(label,op,**args):
    request=save(label+".request",dict(project=str(pr),**args))
    p=subprocess.run([kit/"rsl.bat","api",op,"@"+str(request),"--json"],cwd=x,capture_output=True)
    try:r=json.loads(p.stdout.decode("utf-8-sig"))
    except Exception:print(p.stderr[-530:]);raise
    save(label,r)
    print(label,r.get("status"),r.get("stopReason",""),r.get("message","")[:180],r.get("runId",""),flush=True)
    return r
if not pr.exists():
    shutil.copytree(kit/"examples/implementation",pr,ignore=shutil.ignore_patterns("out",".rsl"))
    f=pr/"src/pair.rsl"
    source=f.read_text("utf8")
    for k,v in [("Fast","Compact"),("Slow","Cascaded"),("Pair","TicketGate"),("DelayLine","Relay"),
            ("Timing","Arrival"),("Isolation","NoLeak"),(" as b using"," as rightGate using"),("expose b.","expose rightGate."),
            ("(0, 0, 3)","(0, 0, -6)"),("Pos(0, 128, 0)","Pos(-43, 93, 19)")]:
        source=source.replace(k,v)
    extra=source[source.index("testbench Arrival"):source.index("testbench NoLeak")]
    extra=extra.replace("testbench Arrival","testbench LaterVariant").replace("== 8gt","== 12gt")
    f.write_text(source+"\n"+extra,"utf8")
    f=pr/"rsl.toml"
    f.write_text(f.read_text("utf8").replace(".Pair",".TicketGate").replace("b.Fast,b.Slow","rightGate.Compact,rightGate.Cascaded"),"utf8")
if not (x/"compiled.json").exists():
    compiled=call("compiled","design_compile",test="Arrival")
    assert compiled["status"]=="STATIC_OK"
else:compiled=read("compiled")
if a.prepare:raise SystemExit(0)
initial=(pr/"src/pair.rsl").read_bytes()
if a.again:original=read("original")
else:original=call("original","sim_run",group={"all":["NoLeak","Arrival"]},blueprint=compiled["candidateId"],offline=True)
assert [v["status"] for v in original["members"]]==["PASS","FAIL"]
common=dict(blueprint=compiled["candidateId"],report=original["members"][1]["runId"],baseRevision=compiled["revision"],
            specId=original["specId"],instance="rightGate",actor="shipwright",implementations=["Compact"])
wrong=call("other","design_impl_repair",**{**common,"instance":"a"})
assert "NOT_AUTHORIZED" in str(wrong)
accepted=call("replacement","design_impl_repair",**common)
assert accepted["status"]=="PASS" and accepted["member"]==1 and accepted["role"]=="dut"
assert accepted["specId"]==original["specId"] and len(accepted["baseline"])==2
assert accepted["sourceChange"]["instance"]=="rightGate" and accepted["sourceChange"]["after"]=="Compact"
runs=accepted["runs"]
assert [m["status"] for m in runs]==["PASS","FAIL","PASS","PASS"]
assert len({m["runId"] for m in runs+original["members"]})==6
assert len({m["groupRunId"] for m in runs+original["members"]})==3
assert all(m["specId"]==original["specId"] for m in runs)
assert all(m["candidateId"]==accepted["candidateId"] for m in runs[-2:])
assert runs[1]["observedEdges"]["default/outB/firstRise"]==10 and runs[-1]["observedEdges"]["default/outB/firstRise"]==8
assert initial==(pr/"src/pair.rsl").read_bytes()
review=call("verified","acceptance_review",blueprint=accepted["blueprint"],specId=original["specId"],reports=[original["runId"],accepted["runId"]])
assert review["status"]=="PASS" and review["complete"]
save("verification",dict(status="PASS",original=original["runId"],replacement=accepted["runId"],sourceChange=accepted["sourceChange"],
                       scope=accepted["authorization"],sameSpec=original["specId"],runs=[m["runId"] for m in runs],
                       currentTests=3,originalTests=2,sourcePreserved=True))
