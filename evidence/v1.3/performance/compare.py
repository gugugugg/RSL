"""Check original artifacts of each pair before interpreting wall times.
List positions are significant. Native clock fields use each trial's own T0.
"""
from pathlib import Path
import sys,json,gzip,zipfile,time,re,collections,traceback,statistics
def read(f):return json.loads(Path(f).read_bytes())
def dump(f,r):
 f.parent.mkdir(parents=True,exist_ok=True)
 f.write_text(json.dumps(r,ensure_ascii=False,indent=2)+'\n','utf8')
def lines(f):return [json.loads(line)for line in f.read_text('utf8').splitlines() if line]
def groups(rows):
 table={}
 for r in rows:
  work=r['work'];name=r['name'];stage,key,num,side=name.split('-')
  assert key==work
  item=table.setdefault((work,int(num),r['round']),{})
  assert side.endswith(r['label'])
  slot=('A' if side=='1A' else 'B')if stage=='noise'else r['label']
  assert slot not in item
  item[slot]=r
 return table
def tally(o):
 trials=o['trials']
 def n(key):return sum(len(t.get(key,[]))for t in trials)
 def hist(key):return sum(len(t.get('history',{}).get(key,[]))for t in trials)
 return dict(trials=len(trials),events=n('events'),moves=hist('events'),facts=hist('facts'),gaps=hist('gaps'),historySamples=hist('samples'),boundaries=n('samples'),spatial=len(o.get('spatialSamples',[])),evaluations=n('evaluations'),advancedGt=o['advancedGt'])
clock={'nativeTime','requestedNativeTime','nativeGt','startNativeTime','effectiveNativeTime','endNativeTime','nativeT0'}
identity={'runId','rootJobId','candidateId','planId','allocation'}
class Check:
 def __init__(self,root,a,b):
  self.root=root;self.a=a;self.b=b
  self.da=(root/a['report']).parent;self.db=(root/b['report']).parent
  self.ra=read(self.da/'report.json');self.rb=read(self.db/'report.json')
  self.keys={k:(self.ra.get(k),self.rb.get(k))for k in identity}
  self.stochastic=a['work']in('green','tower')
  self.errors={};self.counts=collections.Counter();self.compared=[]
  self.stats=dict(work=a['work'],a=a['runId'],b=b['runId'],round=a['round'],mode='stochastic'if self.stochastic else'exact')
  self.saved=[]
 def bad(self,path,x,y):
  if len(self.errors)>45:return
  self.errors.setdefault(path, [str(x)[:101],str(y)[:101]])
 def compare(self,x,y,path,t=None):
  if x==y:return
  if isinstance(x,dict)and isinstance(y,dict):
   tr=x.get('trial',x.get('id'))
   if isinstance(tr,str)and tr in self.bases:t=tr
   for k in x.keys()|y.keys():
    tag=path+'/'+k
    if k not in x or k not in y:
     if k in {'receipt','allocations','trialIndex','attempt','semanticRevision'} and k in y and (k=='semanticRevision' and y[k]==self.rb['semanticRevision'] or k=='attempt' and y[k]==self.b['attempt'] or k=='trialIndex' and y[k]==0 or k=='allocations' and y[k]==self.ticketList or k=='receipt' and y[k]==self.reservation):
      self.counts[k]+=1;continue
     self.bad(tag,'present'if k in x else 'absent','present'if k in y else 'absent')
     continue
    l,r=x[k],y[k]
    if l==r:continue
    if k in identity and (l,r)==self.keys[k]:
     self.counts[k]+=1;continue
    if k=='uuid' and isinstance(l,str) and self.entities.get(l)==r:
     self.counts['injectedEntityId']+=1;continue
    if k=='path' and path=='observations/isolation/receipts/*':
     index=x.get('index')
     if l==f"trials/{index}/{self.ra['runId']}" and r==f"trials/{index}/{self.rb['runId']}":
      self.counts['runPath']+=1;continue
    if k in clock and t in self.bases and isinstance(l,int)and isinstance(r,int):
     aa,bb=self.bases[t]
     if l-aa==r-bb:self.counts['relativeTime']+=1;continue
    if path.endswith('/execution')and k in {'peakSampledHeapBytes','levelTicks','serverEndTicks','elapsedMs','observedTicksPerSecond'}:
     self.counts['measuredProcessFields']+=1;continue
    if k=='compilerBuild' and (l,r)==('v1.2-stage8','v1.3'):
     self.counts['compilerBuild']+=1;continue
    if k=='wallMillis' and isinstance(l,(int,float))and isinstance(r,(int,float)):
     self.counts[k]+=1;continue
    self.compare(l,r,tag,t)
  elif isinstance(x,list)and isinstance(y,list):
   if len(x)!=len(y):self.bad(path+'/#',len(x),len(y))
   for l,r in zip(x,y):
    if l!=r:self.compare(l,r,path+'/*',t)
  else:self.bad(path,x,y)
 def check(self):
  a,b,ra,rb=self.a,self.b,self.ra,self.rb
  self.bases={};self.entities={}
  for info,report in ((a,ra),(b,rb)):
   for k in ('profileId','specId','planId','reservedGt','advancedGt','semanticRevision','test','runId'):
    assert info[k]==report[k],(k,info.get(k),report.get(k))
   assert info['verdict']==report['status']
   assert report['semanticRevision']=='rsl-1.0-draft.2'
  aa,bb=[read(d/'reservation.json')for d in (self.da,self.db)]
  legacy=b['label']=='A'
  self.reservation=bb;self.ticketList=[] if legacy else bb['allocations']
  tickets=self.ticketList
  if legacy:
   assert aa['reservedGt']==ra['reservedGt'] and bb['reservedGt']==rb['reservedGt']
  else:
   assert len(set(q['allocation']for q in tickets))==len(tickets)and sum(q['reservedGt']for q in tickets)==rb['reservedGt']
  self.keys['allocation']=aa['allocation'],bb['allocation']
  for k in ('runId','specId','candidateId','rootJobId','planId','specRevision','role','member'):
   assert aa[k]==ra[k]and bb[k]==rb[k],k
  self.compare(aa,bb,'reservation')
  for n in ('profile.json','profile-check.json','scenario.json','acceptance.json'):
   if (self.da/n).read_bytes()!=(self.db/n).read_bytes():self.compare(read(self.da/n),read(self.db/n),n)
   self.compared.append(n)
  with zipfile.ZipFile(self.da/'candidate.rsbp')as x,zipfile.ZipFile(self.db/'candidate.rsbp')as y:
   assert sorted(x.namelist())==sorted(y.namelist())
   for k in x.namelist():
    left=x.read(k);right=y.read(k)
    if left==right:continue
    if k.endswith('.json'):self.compare(json.loads(left),json.loads(right),'candidate/'+k)
    else:self.bad('candidate/'+k,'different binary','different binary')
  self.compared.append("candidate.rsbp")
  x,y=[read(d/'tick-usage.json')for d in (self.da,self.db)]
  for data,report in [(x,ra),(y,rb)]:
   assert sum(p['advancedGt']for p in data['tickUsage'])==data['advancedGt']==report['advancedGt']
   for p in data['tickUsage']:
    assert p['setupGt']+p['timelineGt']+p['teardownGt']==p['advancedGt']
    assert p['endNativeTime']-p['startNativeTime']==p['advancedGt']
  if not legacy:assert len(tickets)==len(y['tickUsage'])
  for i,kk in enumerate(tickets):assert kk['trial']==y['tickUsage'][i]['trial'] and kk['trialIndex']==i
  self.bases={t['trial']:(t['nativeT0'],u['nativeT0'])for t,u in zip(x['tickUsage'],y['tickUsage'])}
  base=next(iter(self.bases)) if len(self.bases)==1 else None
  if not legacy:
   timing=read(self.db/'timing.json')
   assert timing['sealed']and timing['advancedGt']==rb['advancedGt']and len(timing['trials'])==len(tickets)
   for trial in timing['trials']:
    q=trial['offsetNs']
    assert all(q[k]<=q[l]for k,l in zip(list(q),list(q)[1:])) and q['processExited']>=q['processStarted']
    assert trial['runner']=='java'and trial['exitCode']==0
  if not self.stochastic:
   for k in ('simulationTicks','reservedGt','advancedGt','checks','diagnostics','metrics','assertions','verdict','test','uncovered','complete'):
    self.compare(a[k],b[k],k)
   self.compare(x,y,'ticks',base)
   for n in ('site.json','installation.json','report.json'):
    self.compare(read(self.da/n),read(self.db/n),n,base)
    self.compared.append(n)
  self.stats['aCounts'],self.stats['bCounts']=self.checkobs(base)
  self.stats.update(compared=self.compared,differences=self.errors,metadata=self.counts,tickets=1 if legacy else len(tickets),verified=not self.errors)
  return self.stats
 def checkobs(self,base):
  l,r=[read(d/'observations.json')for d in (self.da,self.db)]
  for o,report in ((l,self.ra),(r,self.rb)):
   for k in ('candidateId','designId','planId','runId','specId','profileId','advancedGt'):assert o[k]==report[k],k
   assert len(o['trials'])==len(o['tickUsage'])
  if not self.stochastic:
   for a,b in zip(l.get('injections',[]),r.get('injections',[])):
    if a.get('kind')=='entity'and a.get('uuid')and b.get('uuid'):
     assert all(a.get(field)==b.get(field)for field in ('trial','gt','id','kind','part','alias','world','point','pos','count'))
     assert self.entities.setdefault(a['uuid'],b['uuid'])==b['uuid']
   assert len(self.entities)==len(set(self.entities.values()))
   self.compare(l,r,'observations',base)
   self.compared.append('observations.json')
  return tally(l),tally(r)
def check_all(root,series,only=()):
 rows=lines(root/(series+'.jsonl'))
 pairs=groups(rows)
 counts=read(root/'plan.json')['measure']
 expected={(work,i,n) for work,ct in counts.items() if not only or work in only
          for i in range(1,ct[0 if series=='noise'else 1]+1) for n in ([1,2]if work=='edit'else[1])}
 found={k for k in pairs if not only or k[0] in only}
 assert expected and expected==found, (expected-found,found-expected)
 seen=set()
 result=[]
 for (work,num,n),info in pairs.items():
  if only and work not in only:continue
  assert set(info)=={'A','B'}
  for obj in info.values():
   run=obj['runId'];assert run not in seen;seen.add(run)
  try:
   entry=Check(root,info['A'],info['B']).check()
   entry['pair']=num
   print(work,num,n,entry['verified'],len(entry['differences']),str(entry['differences'])[:192],flush=True)
   result.append(entry)
  except Exception as e:
   print(work,num,n,type(e).__name__,e,flush=True)
   traceback.print_exc(limit=2)
   result.append(dict(work=work,pair=num,round=n,verified=False,error=str(e)))
  dump(root/(series+'-check'+('-'+'-'.join(only)if only else '')+'.json'),result)
 if not all(x['verified']for x in result):raise SystemExit(2)
if __name__=='__main__':check_all(Path(sys.argv[1]),sys.argv[2],sys.argv[3:])
