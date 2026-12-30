"""Re-run an entire series on Windows. Use fresh directories and the same engine."""
from pathlib import Path
import argparse,os,sys,shutil,json,time,datetime,zipfile
base=Path(__file__).resolve().parent
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('old',type=Path)
parser.add_argument('new',type=Path)
parser.add_argument('engine',type=Path)
parser.add_argument('output',type=Path)
parser.add_argument('series',choices=['noise','confirm','revision'])
config=parser.parse_args()
kit=config.new.resolve()
stage8=config.old.resolve()
bench=config.output.resolve()
bench.mkdir(exist_ok=True,parents=True)
seeds=base/'seeds'
planfile=base/'plan.json'
if not (bench/'plan.json').exists():shutil.copyfile(planfile,bench/'plan.json')
assert planfile.read_bytes()==(bench/'plan.json').read_bytes()
for package in [kit,stage8]:
 assert (package/'rsl.bat').is_file()
os.environ['RSL_ENGINE_HOME']=str(config.engine.resolve())
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client
def log(*x):print(*x,flush=True)
def read(f):return json.loads(Path(f).read_bytes())
def write(f,x):
 f.parent.mkdir(exist_ok=True,parents=True)
 f.write_text(json.dumps(x,ensure_ascii=False,indent=2)+'\n','utf8')
suits={'dense':('sorter/auto/a08','Backlog'),'furnace':('smelter/d07','Melt'),'green':('cane/d04','NormalSeason'),'tower':('tower/t02','Harvest'),'edit':(None,'Timing'),'door':(None,'RoundTrip'),'silent':(None,'Settle'),'fresh':(None,'Rust')}
import psutil,threading,datetime,traceback
from time import perf_counter_ns as ns
def utc():return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds')
def ms(start,end=None):return round(((end or ns())-start)/1e6,4)
def append(obj,file):
 file.parent.mkdir(parents=True,exist_ok=True)
 with file.open('a',encoding='utf8')as fh:fh.write(json.dumps(obj,ensure_ascii=False)+'\n')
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
class Peak:
 def __init__(self,pid):
  self.r=psutil.Process(pid);self.peaks={};self.stop=threading.Event()
  self.t=threading.Thread(target=self.poll,daemon=True);self.t.start()
 def poll(self):
  while not self.stop.is_set():
   try:
    for p in self.r.children(recursive=True):
     try:
      if p.name().lower() not in ('java','java.exe','javaw.exe'):continue
      initial=p.pid not in self.peaks
      info=p.memory_info()
      row=self.peaks.setdefault(p.pid,dict(pid=p.pid,peak=0,client=(p.ppid()==self.r.pid)))
      row['peak']=max(row['peak'],getattr(info,'peak_wset',info.rss))
      if initial:row['activeCpuHeap']=[x for x in p.cmdline() if x.startswith(('-Xmx','-XX:ActiveProcessorCount','-XX:TieredStopAtLevel','-XX:+UseParallelGC','-XX:CICompilerCount','-XX:CompileThresholdScaling'))]
     except (psutil.Error,PermissionError):pass
   except psutil.Error:break
   self.stop.wait(.8)
 def finish(self):
  self.stop.set();self.t.join()
  return list(self.peaks.values())
def seed(key,home):
 p=home/'project'
 shutil.copytree(seeds/key,p)
 shutil.copytree(stage8/'examples/twin/profiles',p/'profiles')
 return p
def lab(stageName,work,variant,package,home,output):
 os.environ.update(RSL_HOME=str(package),RSL_LIBRARY=str(package/'library'),RSL_STATE_HOME=str(home/'state'),RSL_JOBS=str(home/'jobs'))
 for k in ('RSL_DIRECT_ENGINE','RSL_ENGINE_TIER1'):os.environ.pop(k,None)
 test=suits[work][1]
 p=seed(work,home)
 if variant=='3':
  migrated=home/'migrated'
  revision='rsl-1.0-draft.3'
  with Client([str(package/'rsl.bat')],cwd=home,mcp=True)as c:
   preview=c.lock_preview(project=str(p),semantic_revision=revision)
   assert preview['revisionChanged'] and not migrated.exists()
   ok=c.lock_update(project=str(p),semantic_revision=revision,out=str(migrated))
   assert ok['migration']['requiresNewSpec'] and ok['semanticRevision']==revision
  for f in (p/'src').rglob('*.rsl'):
   assert f.read_bytes()==(migrated/f.relative_to(p)).read_bytes()
  p=migrated
 kw={'project':str(p)}
 cpustart=psutil.cpu_times()
 clock=ns()
 with Client([str(package/'rsl.bat')],cwd=home,mcp=True)as c:
  startup=ms(clock);meter=meters(c)
  rounds=[3,4] if work=='edit' else [None]
  totals=[];root=None
  for i,tail in enumerate(rounds):
   entry={'started':utc(),'name':stageName,'work':work,'label':variant,'round':i+1,'tool':package.name,'startupMs':startup if not i else None}
   peak=Peak(c.pid)
   t=ns()
   if tail:
    source=p/'src/twin.rsl'
    old=source.read_text('utf-8-sig')
    token='Lane(tail = '+str(tail-1)+'rt)'
    assert old.count(token)==1
    source.write_text(old.replace(token,'Lane(tail = '+str(tail)+'rt)'),'utf8')
   b,record=reading(meter,lambda:c.design_compile(**kw,test=test,root_job_id=root))
   entry['compile']=record
   if b.get('status')!='STATIC_OK':raise ValueError(str(b)[:314])
   root=b['rootJobId']
   bef=ns();wall=time.time_ns()
   job,entry['submit']=reading(meter,lambda:c.sim_run(b['blueprint'],**kw,spec_id=b['specId'],root_job_id=root,offline=True))
   entry['jobId']=job['jobId']
   calls=0
   while True:
    st=c.job_status(job['jobId'],**kw);calls+=1
    if st['done']:break
    time.sleep(.12)
   ended=ns()
   j,entry['jobRead']=reading(meter,lambda:c.job_result(job['jobId'],**kw))
   r=j.get('result',{})
   if not isinstance(r,dict) or 'report' not in r:
    write(home/('job'+str(i)+'.json'),j)
    raise ValueError(str(j.get('error',j.get('result',j.get('status'))))[:411])
   verdict=r.get('status')
   where=Path(r['report'])
   found=next((d for d in r.get('diagnostics',[]) if d.get('code')=='TIMING_LATE'),{})
   if tail:assert (found.get('expectedGt'),found.get('observedGt'),found.get('evaluatedGt'))==(8,(tail+2)*2,12),str(found)
   got=ns()
   entry.update(finished=utc(),editToFactsMs=ms(t,got),submitToDoneMs=ms(bef,ended),sessionToFactsMs=ms(clock,got),statusReads=calls,
                submitToSealMs=round((where.stat().st_mtime_ns-wall)/1e6,4),fromStartToSealMs=round(ms(clock,bef)+(where.stat().st_mtime_ns-wall)/1e6,4),
                peaks=peak.finish(),observed=found.get('observedGt'),expected=found.get('expectedGt'),verdict=verdict,attempt=j['attempt'])
   assert abs(ms(bef)-((time.time_ns()-wall)/1e6))<100,'host clock changed'
   assert 0<entry['submitToSealMs']<=entry['submitToDoneMs']+150,'invalid seal time'
   entry['simulationTicks']=j['budget']['counts']['SIMULATION']
   entry['report']=str(where.relative_to(bench))
   for k in ('runId','test','specId','profileId','semanticRevision','planId','advancedGt','reservedGt','assertions','complete','measurementOnly','unexecuted','uncovered'):
    if k in r:entry[k]=r[k]
   for k in ('checks','diagnostics','metrics'):
    entry[k]=len(r.get(k,[]))
   for f in ('report.json','observations.json','history.rsev','evidence.rsi'):
    if (where.parent/f).is_file():entry[f]=(where.parent/f).stat().st_size
   for f in ('timing','execution','native-timing'):
    fpath=where.parent/(f+'.json')
    if fpath.exists():entry[f]=read(fpath)
   if variant!='A':
    a,entry['summary']=reading(meter,lambda:c.job_result(job['jobId'],**kw,view='summary'))
    problem=a.get('firstProblem') or {}
    d,entry['explanation']=reading(meter,lambda:c.design_diagnose(**kw,report=r['runId'],view='explain',problem_ref=problem.get('problemRef'),limit=1))
    entry['access']=d['access']
    if r.get('diagnostics')and tail:
     assert d['problems'][0]['time']['observedGt']==found['observedGt']
   if variant in ('2','3'):
    assert r['semanticRevision']=='rsl-1.0-draft.'+variant
    old_files={f.name:(f.stat().st_size,f.stat().st_mtime_ns)for f in where.parent.iterdir() if f.is_file()}
    rejudged,entry['replay']=reading(meter,lambda:c.sim_run(report=r['runId'],**kw))
    for key in ('runId','specId','status','checks','diagnostics','metrics','advancedGt','complete','semanticRevision'):
     assert rejudged.get(key)==r.get(key),key
    assert old_files=={f.name:(f.stat().st_size,f.stat().st_mtime_ns)for f in where.parent.iterdir() if f.is_file()}
    entry['rejudged']=True
    o=read(where.with_name('observations.json'))
    assert len(o['trials'])==1
    h=o['trials'][0]['history']
    entry['observedCounts']={k:len(h.get(k,[]))for k in ('containerInstances','operations','events','facts','gaps','holders')}
    entry['observedCounts'].update(format=h['format'],boundaries=len(o['trials'][0]['samples']),spatial=len(o['spatialSamples']),players=len(o.get('playerParticipation',[])),nativeEvents=len(o['trials'][0]['events']))
    del o,h
   write(home/('result'+str(i)+'.json'),entry)
   append(entry,output)
   totals.append(entry)
   log(stageName,work,i+1,entry['verdict'],entry['advancedGt'],entry['submitToSealMs'],entry['editToFactsMs'],entry['runId'])
  return totals
if __name__=='__main__':
 mode=config.series
 plan=read(bench/'plan.json')
 selected=list(plan['measure'])
 if mode=='revision':
  pairs=[('furnace',1,'23'),('dense',1,'32'),('tower',1,'23')]
 elif mode in ('noise','confirm'):
  pairs=[]
  for k in selected:
   n=plan['measure'][k][int(mode!='noise')]
   for i in range(n):
    pairs.append((k,i+1,'AA' if mode=='noise' else ('BA' if i%2 else 'AB')))
 else:raise ValueError(mode)
 for key,num,order in pairs:
  for idx,version in enumerate(order):
   name=f'{mode}-{key}-{num:02d}-{idx+1}{version}'
   home=bench/'samples'/name
   result=bench/(mode+'.jsonl')
   if home.is_dir():
    if (home/'complete.json').exists():continue
    raise RuntimeError('incomplete '+str(home))
   f=(bench/'stop-after-current')
   if f.exists():log('intentional hold');break
   pkg=stage8 if version=='A' else kit
   log(utc(),'start',name)
   try:
    records=lab(name,key,version,pkg,home,result)
    write(home/'complete.json',{'runs':[r['runId'] for r in records]})
   except BaseException as e:
    append(dict(id=name,time=utc(),error=str(e)[:439]),bench/'failures.jsonl')
    raise
  if (bench/'stop-after-current').exists():break

 if mode=='revision':
  for work,_,order in pairs:
   results={k:read(bench/'samples'/f'revision-{work}-01-{i}{k}'/'result0.json') for i,k in enumerate(order,1)}
   left,right=results['2'],results['3']
   assert left['profileId']==right['profileId'] and left['specId']!=right['specId']
   assert left['advancedGt']==right['advancedGt'] and left['rejudged'] and right['rejudged']
   def blocks(r):
    with zipfile.ZipFile((bench/r['report']).with_name('candidate.rsbp')) as z:
     return {n:z.read(n) for n in z.namelist() if n.startswith(('blocks/','origins/','ports/','entities/','block_entities/'))and not n.endswith('/')}
   assert blocks(left)==blocks(right)
   log('revision',work,left['observations.json'],right['observations.json'],left['verdict'],right['verdict'])
