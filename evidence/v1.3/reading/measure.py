"""Measure the full bytes exchanged over stdio. Run with the kit and a fresh directory."""
from pathlib import Path
from time import perf_counter_ns as ns
import os,sys,shutil,time,json
kit,scope=[Path(p).resolve()for p in sys.argv[1:]]
scope.mkdir(parents=True,exist_ok=False)
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'))
def log(*args):print(*args,flush=True)
def read(f):return json.loads(Path(f).read_bytes())
def write(f,v):
 f.write_text(json.dumps(v,ensure_ascii=False,indent=2)+'\n','utf8')
 return v
def client(path,cwd):
 os.environ.update(RSL_STATE_HOME=str(path/'state'),RSL_JOBS=str(path/'jobs'))
 return Client([str(kit/'rsl.bat')],cwd=cwd,mcp=True)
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

def local(who):
 home=scope/who
 project=home/'project'
 shutil.copytree(kit/'examples/twin',project,ignore=shutil.ignore_patterns('out'))
 if who=='long':
  src=project/'src/twin.rsl'
  text=src.read_text('utf-8-sig')
  edge='expect firstRise(dut.outB, phase = pre) == expectedDelay()'
  assert text.count(edge)==1
  src.write_text(text.replace(edge,edge+'\n        wait 4096gt'),'utf8',newline='\n')
 with client(home,cwd=home)as c:
  b=c.design_compile(project=str(project),test='Timing')
  assert b['status']=='STATIC_OK'
  jid=b['rootJobId']
  c.sim_run(b['blueprint'],project=str(project),spec_id=b['specId'],root_job_id=jid,offline=True)
  while not c.job_status(jid,project=str(project))['done']:time.sleep(.2)
  job=c.job_result(jid,project=str(project))
  assert job['status']=='SUCCEEDED'
  r=job['result']
  assert r['status']=='FAIL'and r['advancedGt']==(4120 if who=='long'else 24)
  return home,project,dict(jobId=jid,attempt=job['attempt'],runId=r['runId'],status=r['status'],advancedGt=r['advancedGt'])
def keep(who,key,v):return write(scope/who/(key+'.json'),v)
def near(who,p):
 assert (p['time']['expectedGt'],p['time']['observedGt'],p['time']['evaluatedGt'])==(8,10,12)
 return p['evidenceRef'],8,10,5
def check(who):
 home,project,obj=local(who)
 log(who,'query',obj['runId'])
 kw={'project':str(project)}
 diagnostic={'report':obj['runId'],**kw}
 costs={};rows={}
 if who in ['short','long']:
  # Use a separate MCP process for the same question via the legacy interface.
  with client(home,cwd=home) as legacy:
   meter=meters(legacy)
   for prefix in ('cold','warm'):
    old,jobCost=reading(meter,lambda:legacy.job_result(obj['jobId'],**kw))
    assert old['result']['runId']==obj['runId']
    assert old['result']['diagnostics'][0]['observedGt']==10
    wave,traceCost=reading(meter,lambda:legacy.trace_read(**diagnostic,view='waveform',port='outB',start=8,end=10,limit=5))
    assert wave['runId']==obj['runId']and len(wave['samples'])>=5, str(wave['samples'])[:555]
    keep(who,prefix+'-legacy',wave['samples'])
    costs[prefix+'LegacyJob']=jobCost
    costs[prefix+'LegacyWave']=traceCost
    costs[prefix+'LegacyTotal']={k:round(sum(q[k]for q in (jobCost,traceCost)),5) for k in ('inB','outB','elapsedMs','responses')}
    assert jobCost['responses']==traceCost['responses']==1
 with client(home,cwd=home)as c:
  meter=meters(c)
  def watch(key,f):
   value,info=reading(meter,f)
   assert info['responses']==1
   costs[key]=info
   if 'access'in value:info['access']=value['access']
   return value
  def walk(prefix):
   summary=watch(prefix+'Summary',lambda:c.job_result(obj['jobId'],**kw,view='summary',attempt=obj['attempt'],limit=1))
   f=summary['firstProblem']
   assert f['runId']==obj['runId'] and summary['verdict']=='FAIL'
   explanation=watch(prefix+'Explanation',lambda:c.design_diagnose(**kw,report=f['report'],role=f['role'],view='explain',problem_ref=f['problemRef'],limit=1))
   p=explanation['problems'][0]
   ref,start,end,limit=near(who,p)
   page=watch(prefix+'Evidence',lambda:c.trace_read(**kw,report=f['report'],view='evidence',evidence_ref=ref,start=start,end=end,limit=limit))
   assert page['records']
   for k,v in [('focus',explanation),('summary',summary),('page',page)]:keep(who,prefix+'-'+k,v)
   return p,page
  cold,first=walk('cold');hot,second=walk('warm')
  assert first['records']==second['records']and cold==hot
  assert costs['warmEvidence']['access']['fullDecodes']==0 and costs['warmExplanation']['access']['fullDecodes']==0
  rows=first['records']
  if who in ['long','short','jetty','event']:
   assert costs['warmEvidence']['access']['source']=='INDEX'
  if who in ['short','long']:
   assert [(r['gt'],r['phase'],r['values'])for r in rows]==[(g,p,dict(outB=v))for g,p,v in [(8,'pre',0),(8,'post',0),(9,'pre',0),(9,'post',0),(10,'pre',15)]]
   raw=read(project/'out/runs'/obj['runId']/'observations.json')['trials'][0]
   for label in ('cold','warm'):
    old=read(scope/who/(label+'-legacy.json'))
    assert [(r['gt'],r['phase'],r['values'])for r in old]==[(r['gt'],r['phase'],r['values'])for r in rows]
   for r in rows:
    row=raw['samples'][r['sourceIndex']]
    assert (row['gt'],row['phase'],row['values']['outB'])==(r['gt'],r['phase'],r['values']['outB'])
   full=watch('fullJob',lambda:c.job_result(obj['jobId'],**kw))
   assert full['result']['runId']==obj['runId']
   assert full['result']['diagnostics'][0]['observedGt']==10
   legacy=watch('fullDiagnosis',lambda:c.design_diagnose(**diagnostic))
   allwaves=watch('fullTrace',lambda:c.trace_read(**diagnostic,view='waveform',port='outB',limit=len(raw['samples'])))
   assert len(allwaves['samples'])>=len([x for x in raw['samples']if x['gt']>=0]),(len(allwaves['samples']),len(raw['samples']))
   keep(who,'fullTraceHead',{k:v for k,v in allwaves.items() if k not in ('samples','waveforms','history','trace')})
   for prefix in ['cold','warm']:
    assert costs[prefix+'Summary']['outB']<costs['fullJob']['outB']
    assert costs[prefix+'Evidence']['outB']<costs['fullTrace']['outB']
  for label in ('cold','warm'):
   costs[label+'ThreeViews']={k:round(sum(costs[label+suffix][k]for suffix in ('Summary','Explanation','Evidence')),5)for k in ('inB','outB','elapsedMs','responses')}
  record=dict(**obj,reading=costs,problem=cold['code'],time=cold.get('time'),recordKind=first['recordKind'],records=len(rows),coverage=first.get('coverage'),limit=first['limit'])
  keep(who,'wire',record)
  log(who,'ok',len(rows),[(k,costs[k]['outB'])for k in ('coldSummary','coldExplanation','coldEvidence','warmThreeViews','fullJob','fullTrace')if k in costs])
  return record

result={k:check(k)for k in ('short','long')}
assert read(scope/'short/cold-page.json')['records']==read(scope/'long/cold-page.json')['records']
write(scope/'wire.json',result)
