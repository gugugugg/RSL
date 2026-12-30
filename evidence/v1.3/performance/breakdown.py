"""Summarize recorded process boundaries, transfer sizes and original business metrics.
Use the directory with the actual reports and the matching output from compare.py.
"""
from pathlib import Path
from statistics import median
import json,sys
def read(f):return json.loads(f.read_bytes())
def sample(v):return round(v,4)
def details(row,counts):
 path=root/row['report']
 report=read(path)
 work=row['work']
 ticks=read(path.with_name('tick-usage.json'))['tickUsage']
 assert len(ticks)==counts['trials'] and sum(t['advancedGt']for t in ticks)==row['advancedGt']==counts['advancedGt']
 for k in ['observations.json','report.json','history.rsev','evidence.rsi']:
  if k in row:assert path.with_name(k).stat().st_size==row[k]
 peaks=row['peaks']
 game=[x for x in peaks if not x['client'] and '-Xmx2500m'in x.get('activeCpuHeap',()) and '-XX:ActiveProcessorCount=6'in x.get('activeCpuHeap',())]
 assert len(game)==len(ticks),(row['runId'],len(game),len(ticks))
 first=dict(runId=row['runId'],round=row['round'],name=row['name'],work=work,label=row['label'],verdict=row['verdict'],
     initial=row['startupMs'] is not None,volumes=counts,
     reportedAmounts=[m['value']for m in report.get('metrics',[]) if 'value'in m])
 m=first['values']={}
 # Short-lived JVMs can terminate between the memory and argument queries.
 # Keep the sample unclassified. A missing game would still fail the count check above.
 unknown=[x for x in peaks if not x['client'] and 'activeCpuHeap' not in x]
 if unknown:first['unclassified']=unknown
 for k in ['advancedGt','reservedGt','submitToSealMs','submitToDoneMs','fromStartToSealMs','editToFactsMs','startupMs']:
  if row.get(k)is not None:m[k]=row[k]
 for k in ['observations.json','report.json','history.rsev','evidence.rsi']:
  if k in row:m[k+'Bytes']=row[k]
 for k in ['compile','submit','jobRead','summary','explanation']:
  if k in row:
   m[k+'Ms']=row[k]['elapsedMs']
   m[k+'Bytes']=row[k]['outB']
 for k in ('historySamples','gaps','moves','events','facts','boundaries','spatial','trials'):m[k]=counts[k]
 for k in ('setupGt','timelineGt','teardownGt'):m[k]=sum(t[k]for t in ticks)
 for group,name in (([x for x in peaks if x['client']],'coordinator'),(game,'game'),([x for x in peaks if not x['client'] and x not in game and x not in unknown],'otherJava'),(unknown,'unclassified')):
  sizes=[x['peak']for x in group]
  if sizes:m[name+'PeakBytes']=max(sizes)
 ex=row['execution']
 for key in ('serverEndTicks','levelTicks','elapsedMs'):
  if key in ex:m['execution_'+key]=ex[key]
 if row['label']=='B':
  tt=row['timing'];trials=tt['trials']
  assert len(trials)==len(ticks)
  m['decodeCount']=sum(a['fullDecodes'] for a in trials)
  m['reuseCount']=sum(a['preparedReuse'] for a in trials)
  m['memberMs']=tt['elapsedMs']
  m['gameProcessesMs']=0
  m['observationReadMs']=0
  m['dependencyMs']=0
  m['worldCopyMs']=0
  for trial in trials:
   u=trial['offsetNs']
   m['gameProcessesMs']+=(u['processExited']-u['processStarted'])/1e6
   m['observationReadMs']+=(u['observationsRead']-u['readStart'])/1e6
   m['dependencyMs']+=(u['dependenciesReady']-u['prepareStart'])/1e6
   m['worldCopyMs']+=(u['worldPrepared']-u['dependenciesReady'])/1e6
  for k in ('processReadBytes','processWriteBytes','processPeakResidentBytes'):
   got=[a['native'][k]for a in trials if k in a.get('native',{})]
   if len(got)==len(trials):m[k]=(max if 'Peak'in k else sum)(got)
  z=tt['offsetNs']
  for before,after,name in [('identityVerified','judged','judgeMs'),('compressionStart','compressed','compressionMs'),('compressed','indexed','indexMs')]:
   m[name]=(z[after]-z[before])/1e6
  m['fullDecodesAtRead']=row['access']['fullDecodes']
 for k,v in m.items():
  assert v>=0,(row['runId'],k,v)
  if isinstance(v,float):m[k]=sample(v)
 return first

root=Path(sys.argv[1]);series=sys.argv[2]
rows=[json.loads(l) for l in (root/(series+'.jsonl')).read_text('utf8').splitlines()if l]
stats=read(root/(series+'-check.json'))
byId={s[side]:s[side+'Counts']for s in stats if s['verified']for side in ('a','b')}
assert len(byId)==len(rows)
data=[details(r,byId[r['runId']])for r in rows]
groups={}
for r in data:groups.setdefault(r['work']+'-'+r['label'],[]).append(r)
def totals(group):
 out={'count':len(group),'fields':{}}
 for k in sorted({k for r in group for k in r['values']}):
  items=[r['values'][k]for r in group if k in r['values']]
  out['fields'][k]=dict(n=len(items),min=min(items),median=sample(median(items)),max=max(items))
 return out
table={k:totals(g)for k,g in groups.items()}
for k,g in table.items():
 f=g['fields'];print(k,g['count'],f['advancedGt']['median'],f['submitToSealMs']['median'],f['events']['median'],f['gamePeakBytes']['median'])
(root/(series+'-breakdown.json')).write_text(json.dumps(dict(summary=table,rows=data),indent=2,ensure_ascii=False)+'\n','utf8')
