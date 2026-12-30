"""Reopen each recorded member using a new stdio connection and a local distribution."""
from pathlib import Path
import os,sys,json,time
from time import perf_counter_ns as ns
kit=Path(sys.argv[1]).resolve()
bench=Path(sys.argv[2]).resolve()
tag=sys.argv[3]
sys.path.insert(0,str(kit/'sdk/python'))
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'))
from rsl import Client
def client(home,cwd):
 os.environ.update(RSL_STATE_HOME=str(home/'state'),RSL_JOBS=str(home/'jobs'))
 return Client([str(kit/'rsl.bat')],cwd=cwd,mcp=True)
def log(*args):print(*args,flush=True)
def read(f):return json.loads(Path(f).read_bytes())
def write(f,v):
 f.write_text(json.dumps(v,ensure_ascii=False,indent=2)+'\n','utf8')
 return v
def ms(start,end=None):return round(((end or ns())-start)/1e6,4)
class Wire:
 def __init__(self,pipe):
  self.pipe=pipe
  self.n=0
  self.lines=0
 def readline(self):
  b=self.pipe.buffer.readline()
  self.n+=len(b);self.lines+=1
  return b.decode('utf-8')
 def close(self):self.pipe.close()
 def __getattr__(self,key):return getattr(self.pipe,key)
class Pipe:
 def __init__(self,pipe):self.pipe=pipe;self.n=0
 def write(self,s):
  self.n+=len(s.replace('\n',os.linesep).encode('utf8'))
  return self.pipe.write(s)
 def __getattr__(self,key):return getattr(self.pipe,key)
def meters(c):
 p=c._process
 p.stdout=Wire(p.stdout)
 p.stdin=Pipe(p.stdin)
 return lambda:(p.stdin.n,p.stdout.n,p.stdout.lines)
def reading(m,f):
 a=m();t=ns();r=f();end=ns();b=m()
 return r,dict(elapsedMs=ms(t,end),inB=b[0]-a[0],outB=b[1]-a[1],responses=b[2]-a[2])


groups=[json.loads(x)for x in (bench/(tag+'.jsonl')).read_text('utf8').splitlines() if x]
records=[]
only=set(sys.argv[4:])
dest=bench/(tag+'-replay-'+kit.name+('-'+'-'.join(sorted(only))if only else '')+'.json')
for row in groups:
 if only and row['work']not in only:continue
 report=bench/row['report']
 original=read(report)
 p=report.parents[3]
 home=p.parent
 assert p.name=='project'
 record=dict(runId=row['runId'],name=row['name'],label=row['label'],work=row['work'],ok=False)
 def files():
  return [(f.relative_to(report.parent).as_posix(),f.stat().st_size,f.stat().st_mtime_ns)for f in sorted(report.parent.rglob('*'))if f.is_file()]
 before=files()
 try:
  with client(home,cwd=home)as c:
   meter=meters(c)
   again,record['rejudge']=reading(meter,lambda:c.sim_run(report=row['runId'],project=str(p)))
   record['status']=again.get('status')
   record['unequal']=[k for k in ('diagnostics','checks','metrics','assertions','status','complete','uncovered','unexecuted','measurementOnly','history','advancedGt','reservedGt','semanticRevision','profileId','specId','planId','candidateId','candidateRevision','specRevision','runId','test','member','role','sampleCoverage','transport','farmSamples','timeWindows','observedEdges','obligations')if again.get(k)!=original.get(k)]
   if record['unequal']:log('delta',record['unequal'],str(again.get('message',''))[:195])
   record['untouched']=files()==before
   record['ok']=not record['unequal']and record['untouched']
 except Exception as e:
  record['error']=str(e)[:241]
 records=[x for x in records if x['runId']!=row['runId']]
 records.append(record)
 write(dest,records)
 log(record['name'],row['round'],record['ok'],record.get('status'),record.get('error',''))
if any(not r['ok']for r in records):raise SystemExit(1)
